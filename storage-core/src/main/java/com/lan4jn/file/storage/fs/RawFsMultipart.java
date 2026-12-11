package com.lan4jn.file.storage.fs;

import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RawFsMultipart {
    private static final Logger log = LogManager.getLogger(RawFsMultipart.class);
    private static final Pattern PART_FILE = Pattern.compile("part-([0-9]{6,10})\\.tmp");
    private final RawFsStorageProvider provider;
    private final RawFsPaths paths;

    RawFsMultipart(RawFsStorageProvider provider) {
        this.provider = provider;
        paths = provider.paths;
    }

    String create(String zone, String key, long totalSize, long partSize) {
        return provider.locked("创建分片上传", () -> {
            provider.checkFileTarget(zone, key);
            Meta meta = new Meta(zone, key, totalSize, partSize);
            if (!meta.valid()) {
                throw new StorageException("无效的分片上传大小");
            }
            provider.checkFreeSpace();
            paths.ensureDirectories(provider.uploads);
            String id = RawFsStorageProvider.newId();
            Path temporary = provider.uploads.resolve(".create-" + id);
            Files.createDirectory(temporary);
            try {
                RawFsIo.writeJson(temporary.resolve("meta.json"), meta);
                RawFsIo.move(temporary, provider.uploads.resolve(id), false);
                return id;
            } finally {
                provider.deleteQuietly(temporary);
            }
        });
    }

    String upload(String zone, String key, String id, int number, InputStream input, long length) {
        PartWrite write = provider.locked("预留分片路径", () -> {
            Session session = session(zone, key, id);
            if (input == null || length != session.meta().expectedSize(number)) {
                throw new StorageException("无效的分片数据流或大小");
            }
            provider.checkFreeSpace();
            Path staged = partPath(session.directory(), number, ".writing");
            Path published = partPath(session.directory(), number, ".tmp");
            if (provider.isWriting(staged)) {
                throw new StorageException("分片正在写入或合并");
            }
            paths.attributes(published);
            BasicFileAttributes abandoned = paths.attributes(staged);
            if (abandoned != null) {
                if (!abandoned.isRegularFile()) {
                    throw new StorageException("无效的分片临时文件");
                }
                Files.delete(staged);
            }
            FileChannel channel = RawFsIo.newFile(staged);
            provider.beginWriting(staged);
            return new PartWrite(staged, published, channel);
        });
        try {
            String etag = RawFsStorageProvider.io("写入分片", () -> {
                try (FileChannel output = write.channel()) {
                    String digest = RawFsIo.copyExactly(input, output, length);
                    output.force(true);
                    return digest;
                }
            });
            return provider.locked("发布分片", () -> {
                session(zone, key, id);
                BasicFileAttributes existing = paths.attributes(write.published());
                if (existing != null) {
                    if (!existing.isRegularFile() || existing.size() != length
                            || !etag.equals(RawFsIo.digest(write.published(), length))) {
                        throw new StorageException("已发布的分片不能替换");
                    }
                } else {
                    BasicFileAttributes staged = paths.attributes(write.staged());
                    if (staged == null || !staged.isRegularFile() || staged.size() != length) {
                        throw new StorageException("无效的待发布分片");
                    }
                    RawFsIo.move(write.staged(), write.published(), false);
                }
                return etag;
            });
        } finally {
            provider.locked("清理分片暂存", () -> {
                provider.deleteQuietly(write.staged());
                provider.endWriting(write.staged());
                return null;
            });
        }
    }

    List<StorageMultipartPart> list(String zone, String key, String id) {
        return provider.locked("列举已发布分片", () -> savedParts(session(zone, key, id)));
    }

    String complete(String zone, String key, String id, List<StorageMultipartPart> requested) {
        Session session = provider.locked("预留分片合并", () -> {
            Session upload = session(zone, key, id);
            if (provider.isWriting(upload.directory())) {
                throw new StorageException("分片正在写入或合并");
            }
            provider.checkFileTarget(zone, key);
            provider.beginWriting(upload.directory());
            return upload;
        });
        try {
            List<StorageMultipartPart> parts = RawFsStorageProvider.io("验证分片", () -> savedParts(session));
            validateManifest(session.meta(), parts, requested);
            // We have already verified each digest. Return an opaque composite ETag without rereading the result.
            MessageDigest digest = RawFsIo.sha256();
            for (StorageMultipartPart part : parts) {
                digest.update(HexFormat.of().parseHex(part.etag()));
            }
            String etag = HexFormat.of().formatHex(digest.digest()) + "-" + parts.size();
            return provider.stage(staged -> {
                try (FileChannel output = RawFsIo.newFile(staged)) {
                    for (StorageMultipartPart part : parts) {
                        Path path = partPath(session.directory(), part.partNumber(), ".tmp");
                        BasicFileAttributes attrs = paths.attributes(path);
                        if (attrs == null || !attrs.isRegularFile() || attrs.size() != part.size()) {
                            throw new StorageException("已发布的分片已改变");
                        }
                        try (FileChannel source = RawFsIo.readFile(path)) {
                            RawFsIo.transfer(source, output, part.size());
                        }
                    }
                    output.force(true);
                }
                provider.publishFile(staged, zone, key);
                provider.locked("清理已完成的分片上传", () -> {
                    // The target is already published; cleanup failure must not turn success into failure.
                    try {
                        retire(session.directory());
                    } catch (IOException | StorageException e) {
                        logCleanup(session.directory(), e);
                    }
                    return null;
                });
                return etag;
            });
        } finally {
            provider.locked("结束分片合并", () -> {
                provider.endWriting(session.directory());
                return null;
            });
        }
    }

    private static void logCleanup(Path path, Exception e) {
        log.warn("无法清理已发布的分片上传 {}", path, e);
    }

    void abort(String zone, String key, String id) {
        provider.locked("取消分片上传", () -> {
            Session session = session(zone, key, id);
            if (provider.isWriting(session.directory())) {
                throw new StorageException("分片正在写入或合并");
            }
            retire(session.directory());
            return null;
        });
    }

    private void retire(Path path) throws IOException {
        provider.ownedUsage(path);
        Path retired = provider.uploads.resolve(".retired-" + RawFsStorageProvider.newId());
        RawFsIo.move(path, retired, false);
        provider.deleteQuietly(retired);
    }

    private Session session(String zone, String key, String id) throws IOException {
        Path target = provider.target(zone, key);
        paths.attributes(target);
        RawFsPaths.requireId(id);
        Path directory = provider.uploads.resolve(id);
        Path metadata = directory.resolve("meta.json");
        BasicFileAttributes attributes = paths.attributes(metadata);
        if (attributes == null) {
            throw missing(id);
        }
        if (!attributes.isRegularFile()) {
            throw new StorageException("分片上传元数据不是文件");
        }
        Meta meta = RawFsIo.readJson(metadata, Meta.class);
        if (meta == null || !meta.valid()) {
            throw new StorageException("分片上传元数据无效");
        }
        if (!zone.equals(meta.zone()) || !key.equals(meta.key())) {
            throw missing(id);
        }
        return new Session(directory, meta);
    }

    private List<StorageMultipartPart> savedParts(Session session) throws IOException {
        List<StorageMultipartPart> parts = new ArrayList<>();
        for (Path path : paths.children(session.directory())) {
            Matcher matcher = PART_FILE.matcher(path.getFileName().toString());
            if (!matcher.matches()) {
                continue;
            }
            int number;
            try {
                number = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException e) {
                throw new StorageException("分片编号无效", e);
            }
            long length = session.meta().expectedSize(number);
            BasicFileAttributes attributes = paths.attributes(path);
            if (attributes == null || !attributes.isRegularFile() || attributes.size() != length
                    || !path.equals(partPath(session.directory(), number, ".tmp"))) {
                throw new StorageException("已发布的分片无效");
            }
            parts.add(new StorageMultipartPart(number, RawFsIo.digest(path, length), length));
        }
        parts.sort(Comparator.comparingInt(StorageMultipartPart::partNumber));
        return List.copyOf(parts);
    }

    private static void validateManifest(Meta meta, List<StorageMultipartPart> saved, List<StorageMultipartPart> requested) {
        if (requested == null || saved.size() != meta.partCount() || saved.size() != requested.size()
                || requested.stream().anyMatch(Objects::isNull)) {
            throw new StorageException("分片上传并未完成");
        }
        List<StorageMultipartPart> sorted = requested.stream()
                .sorted(Comparator.comparingInt(StorageMultipartPart::partNumber)).toList();
        for (int i = 0; i < saved.size(); i++) {
            if (saved.get(i).partNumber() != i + 1 || !saved.get(i).equals(sorted.get(i))) {
                throw new StorageException("分片清单与已发布分片不一致");
            }
        }
    }

    private static Path partPath(Path directory, int number, String extension) {
        return directory.resolve(String.format(Locale.ROOT, "part-%06d%s", number, extension));
    }

    private static StorageMultipartUploadNotFoundException missing(String id) {
        return new StorageMultipartUploadNotFoundException("分片上传不存在: " + id);
    }

    private record PartWrite(Path staged, Path published, FileChannel channel) {
    }

    private record Session(Path directory, Meta meta) {
    }

    private record Meta(String zone, String key, long totalSize, long partSize) {
        boolean valid() {
            return RawFsPaths.validZone(zone) && key != null && !RawFsStorageProvider.folderKey(key)
                    && totalSize > 0 && partSize > 0 && partCount() <= Integer.MAX_VALUE;
        }

        long partCount() {
            return (totalSize - 1) / partSize + 1;
        }

        long expectedSize(int number) {
            if (number < 1 || number > partCount()) {
                throw new StorageException("分片编号超出有效范围: " + number);
            }
            return Math.min(partSize, totalSize - (number - 1L) * partSize);
        }
    }
}
