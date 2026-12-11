package com.lan4jn.file.storage.fs;

import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;

final class RawFsTrash {
    private static final Logger log = LogManager.getLogger(RawFsTrash.class);
    private final RawFsStorageProvider provider;
    private final RawFsPaths paths;
    private final Path trash;
    private final int retentionDays;
    private final Clock clock;
    private final Supplier<String> deletionActor;

    RawFsTrash(RawFsStorageProvider provider, Path trash, int retentionDays, Clock clock,
               Supplier<String> deletionActor) {
        this.provider = provider;
        paths = provider.paths;
        this.trash = trash;
        this.retentionDays = retentionDays;
        this.clock = clock;
        this.deletionActor = deletionActor;
    }

    int retentionDays() {
        return retentionDays;
    }

    void delete(String zone, String key) {
        provider.locked("移动对象到回收站", () -> {
            Path source = provider.target(zone, key);
            BasicFileAttributes attributes = paths.attributes(source);
            if (attributes != null && (!RawFsStorageProvider.folderKey(key) || attributes.isDirectory())) {
                trashTarget(zone, key, source, attributes, deletionActor.get());
            }
            return null;
        });
    }

    List<TrashEntry> list(String zone) {
        return provider.locked("列举回收站", () -> {
            if (zone != null) {
                paths.attributes(paths.zone(zone));
            }
            return entries(zone).stream().map(item -> item.meta().asEntry()).toList();
        });
    }

    TrashRestoreResult restore(String id, TrashRestoreStrategy strategy, String actor) {
        RawFsPaths.requireId(id);
        TrashRestoreStrategy effectiveStrategy = strategy == null ? TrashRestoreStrategy.ASK : strategy;
        return provider.locked("恢复回收站项目", () -> {
            Item item = readItem(id);
            if (item == null) {
                throw new StorageObjectNotFoundException("回收站项目不存在: " + id);
            }
            Meta meta = item.meta();
            String key = meta.originalKey();
            Path target = provider.target(meta.zoneName(), key);
            BasicFileAttributes conflict = paths.attributes(target);
            if (conflict != null && effectiveStrategy == TrashRestoreStrategy.ASK) {
                return new TrashRestoreResult(false, key);
            }
            if (conflict != null && effectiveStrategy == TrashRestoreStrategy.RENAME) {
                key = nextKey(meta);
                target = provider.target(meta.zoneName(), key);
            }
            provider.ownedUsage(item.payload());
            provider.ensureParent(target);
            conflict = paths.attributes(target);
            Item overwritten = null;
            if (conflict != null) {
                if (effectiveStrategy != TrashRestoreStrategy.OVERWRITE) {
                    throw new StorageException("恢复目标已存在: " + key);
                }
                // Two atomic renames are not one transaction. After a crash both originals can remain in trash.
                overwritten = trashTarget(meta.zoneName(), key, target, conflict, actor);
            }
            try {
                if (paths.attributes(target) != null || paths.attributes(item.payload()) == null) {
                    throw new StorageException("回收站项目或恢复目标已改变: " + key);
                }
                RawFsIo.move(item.payload(), target, false);
            } catch (IOException | RuntimeException failure) {
                if (overwritten != null) {
                    compensate(overwritten, target, failure);
                }
                throw failure;
            }
            provider.deleteQuietly(item.directory());
            return new TrashRestoreResult(true, key);
        });
    }

    private void compensate(Item overwritten, Path target, Exception failure) {
        try {
            if (paths.attributes(target) != null || paths.attributes(overwritten.payload()) == null) {
                throw new StorageException("恢复失败后无法重新发布被替换的对象");
            }
            RawFsIo.move(overwritten.payload(), target, false);
            provider.deleteQuietly(overwritten.directory());
        } catch (IOException | RuntimeException compensationFailure) {
            failure.addSuppressed(compensationFailure);
            log.warn("恢复失败，替换内容仍存于回收站项目 {}", overwritten.meta().id(), compensationFailure);
        }
    }

    boolean purge(String id) {
        RawFsPaths.requireId(id);
        return provider.locked("永久删除回收站项目", () -> {
            Item item = readItem(id);
            if (item == null) {
                return false;
            }
            purge(item);
            return true;
        });
    }

    long empty(String zone) {
        return provider.locked("清空存储区回收站", () -> {
            paths.attributes(paths.zone(zone));
            long count = 0;
            for (Item item : entries(zone)) {
                purge(item);
                count++;
            }
            return count;
        });
    }

    void collect(Instant now) throws IOException {
        for (Path directory : paths.children(trash)) {
            String id = directory.getFileName().toString();
            if (!RawFsPaths.validId(id)) {
                continue;
            }
            try {
                Item item = readItem(id);
                if (item != null && !now.isBefore(Instant.ofEpochMilli(item.meta().expireAt()))) {
                    purge(item);
                } else if (item == null) {
                    Path metadata = directory.resolve("meta.json");
                    if (paths.children(directory).equals(List.of(metadata))) {
                        Meta meta = readMeta(metadata, id);
                        if (!now.isBefore(Instant.ofEpochMilli(meta.expireAt()))) {
                            provider.deleteTree(directory);
                        }
                    }
                }
            } catch (IOException | StorageException e) {
                log.warn("无法清除到期回收站项目 {}", id, e);
            }
        }
    }

    private void purge(Item item) throws IOException {
        provider.deleteTree(item.directory());
    }

    private Item trashTarget(String zone, String key, Path source, BasicFileAttributes attributes, String actor)
            throws IOException {
        boolean folder = attributes.isDirectory();
        Instant now = clock.instant();
        Path directory = trash.resolve(RawFsStorageProvider.newId());
        String id = directory.getFileName().toString();
        String originalKey = canonicalKey(key, folder);
        provider.checkFreeSpace();
        long size = provider.ownedUsage(source).bytes();
        Meta meta = new Meta(id, zone, originalKey, folder, size, actor, now.toEpochMilli(),
                now.plus(retentionDays, ChronoUnit.DAYS).toEpochMilli());
        Item item = new Item(directory, meta);
        paths.ensureDirectories(trash);
        Files.createDirectory(directory);
        boolean moved = false;
        try {
            // Publish metadata first. A directory without a payload is never listed as a trash item.
            RawFsIo.writeJson(directory.resolve("meta.json"), meta);
            if (paths.attributes(source) == null || paths.attributes(item.payload()) != null) {
                throw new StorageException("对象或回收站目标已改变: " + originalKey);
            }
            RawFsIo.move(source, item.payload(), false);
            moved = true;
            return item;
        } finally {
            if (!moved) {
                provider.deleteQuietly(directory);
            }
        }
    }

    private List<Item> entries(String zone) throws IOException {
        List<Item> entries = new ArrayList<>();
        for (Path path : paths.children(trash)) {
            String id = path.getFileName().toString();
            if (!RawFsPaths.validId(id)) {
                continue;
            }
            try {
                Item item = readItem(id);
                if (item != null && (zone == null || zone.equals(item.meta().zoneName()))) {
                    entries.add(item);
                }
            } catch (IOException | StorageException e) {
                log.warn("跳过无效的回收站项目 {}", id, e);
            }
        }
        entries.sort(Comparator.comparingLong((Item item) -> item.meta().deletedAt()).reversed()
                .thenComparing(item -> item.meta().id()));
        return entries;
    }

    private Item readItem(String id) throws IOException {
        Path directory = trash.resolve(id);
        Path payload = directory.resolve("payload");
        Path metadata = directory.resolve("meta.json");
        BasicFileAttributes data = paths.attributes(payload);
        if (data == null) {
            return null;
        }
        Meta meta = readMeta(metadata, id);
        if (meta.folder() != data.isDirectory()) {
            throw new StorageException("回收站元数据与载荷不一致: " + id);
        }
        return new Item(directory, meta);
    }

    private Meta readMeta(Path metadata, String id) throws IOException {
        BasicFileAttributes attributes = paths.attributes(metadata);
        if (attributes == null || !attributes.isRegularFile()) {
            throw new StorageException("无效的回收站元数据: " + id);
        }
        Meta meta = RawFsIo.readJson(metadata, Meta.class);
        if (meta == null || !id.equals(meta.id()) || !RawFsPaths.validZone(meta.zoneName()) || meta.size() < 0
                || meta.expireAt() < meta.deletedAt()
                || meta.folder() != RawFsStorageProvider.folderKey(meta.originalKey())) {
            throw new StorageException("无效的回收站项目: " + id);
        }
        paths.key(paths.zone(meta.zoneName()), meta.originalKey());
        return meta;
    }

    private String nextKey(Meta meta) throws IOException {
        String original = canonicalKey(meta.originalKey(), false);
        int separator = original.lastIndexOf('/') + 1;
        String parent = original.substring(0, separator);
        String leaf = original.substring(separator);
        int dot = meta.folder() ? -1 : leaf.lastIndexOf('.');
        String ending = meta.folder() ? "/" : dot > 0 ? leaf.substring(dot) : "";
        String stem = dot > 0 ? leaf.substring(0, dot) : leaf;
        for (long suffix = 2; suffix < Long.MAX_VALUE; suffix++) {
            String key = parent + stem + "_restored_" + suffix + ending;
            if (paths.attributes(provider.target(meta.zoneName(), key)) == null) {
                return key;
            }
        }
        throw new StorageException("没有可用的恢复路径: " + meta.originalKey());
    }

    private static String canonicalKey(String key, boolean directory) {
        String base = RawFsStorageProvider.folderKey(key) ? key.substring(0, key.length() - 1) : key;
        return directory ? base + "/" : base;
    }

    private record Item(Path directory, Meta meta) {
        Path payload() {
            return directory.resolve("payload");
        }
    }

    private record Meta(String id, String zoneName, String originalKey, boolean folder, long size,
                        String deletedBy, long deletedAt, long expireAt) {
        TrashEntry asEntry() {
            return new TrashEntry(id, zoneName, originalKey, folder, size, size, deletedBy, deletedAt, expireAt);
        }
    }
}
