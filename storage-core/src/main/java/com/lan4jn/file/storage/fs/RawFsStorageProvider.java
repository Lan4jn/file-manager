package com.lan4jn.file.storage.fs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.StorageRequestException;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Stores objects as ordinary files in ordinary zone directories.
 * Use one writer process per root and keep the root, staging and trash on the same filesystem.
 * Other local processes must coordinate namespace edits with it: portable Java NIO does not give
 * an atomic parent-directory handle for every operation on every filesystem.
 */
public final class RawFsStorageProvider implements TrashCapableProvider {
    private static final Logger log = LogManager.getLogger(RawFsStorageProvider.class);
    private static final Duration STAGING_RETENTION = Duration.ofHours(24);
    private static final String BINARY_CONTENT_TYPE = "application/octet-stream";
    // A shared in-process guard also covers different provider instances over the same root.
    private static final State[] STATES = IntStream.range(0, 64).mapToObj(ignored -> new State()).toArray(State[]::new);
    static final ObjectMapper JSON = new ObjectMapper();

    private final Path rootDir;
    private final boolean readOnly;
    private final long minFreeSpaceBytes;
    private final Clock clock;
    private final State state;
    final Path staging;
    final Path uploads;
    final RawFsPaths paths;
    private final Path temp;
    private final RawFsMultipart multipart;
    private final RawFsTrash trash;

    public RawFsStorageProvider(Path rootDir, boolean readOnly, long minFreeSpaceBytes, int trashRetentionDays) {
        this(rootDir, readOnly, minFreeSpaceBytes, trashRetentionDays, Clock.systemDefaultZone());
    }

    public RawFsStorageProvider(Path rootDir, boolean readOnly, long minFreeSpaceBytes, int trashRetentionDays,
                                Clock clock) {
        this(rootDir, readOnly, minFreeSpaceBytes, trashRetentionDays, clock, () -> null);
    }

    /** Supplies the optional audit username at the time an object is deleted. */
    public RawFsStorageProvider(Path rootDir, boolean readOnly, long minFreeSpaceBytes, int trashRetentionDays,
                                Supplier<String> deletionActor) {
        this(rootDir, readOnly, minFreeSpaceBytes, trashRetentionDays, Clock.systemDefaultZone(), deletionActor);
    }

    public RawFsStorageProvider(Path rootDir, boolean readOnly, long minFreeSpaceBytes, int trashRetentionDays,
                                Clock clock, Supplier<String> deletionActor) {
        if (minFreeSpaceBytes < 0 || trashRetentionDays < 0) {
            throw new StorageException("原始目录存储配置无效");
        }
        this.readOnly = readOnly;
        this.minFreeSpaceBytes = minFreeSpaceBytes;
        this.clock = Objects.requireNonNull(clock);
        this.rootDir = Objects.requireNonNull(rootDir).toAbsolutePath().normalize();
        paths = new RawFsPaths(this.rootDir);
        staging = this.rootDir.resolve(".staging");
        temp = staging.resolve("tmp");
        uploads = staging.resolve("uploads");
        multipart = new RawFsMultipart(this);
        trash = new RawFsTrash(this, this.rootDir.resolve(".trash"), trashRetentionDays, clock,
                Objects.requireNonNull(deletionActor));
        state = STATES[Math.floorMod(this.rootDir.hashCode(), STATES.length)];
        locked("初始化根目录", () -> {
            paths.initializeRoot(readOnly);
            return null;
        });
    }

    @Override
    public String providerType() {
        return "fs";
    }

    @Override
    public boolean supportsAtomicNamespaceOps() {
        return !readOnly;
    }

    @Override
    public boolean supportsTrash() {
        return !readOnly;
    }

    @Override
    public boolean supportsPresignedUrl() {
        return false;
    }

    @Override
    public List<StorageBucketInfo> listBuckets() {
        return locked("列举存储区", () -> {
            List<StorageBucketInfo> buckets = new ArrayList<>();
            for (Path child : paths.children(rootDir)) {
                String name = child.getFileName().toString();
                if (RawFsPaths.validZone(name)) {
                    BasicFileAttributes attributes = scannable(child);
                    if (attributes != null && attributes.isDirectory()) {
                        buckets.add(new StorageBucketInfo(name, stamp(attributes.creationTime().toInstant())));
                    }
                }
            }
            buckets.sort(Comparator.comparing(StorageBucketInfo::name));
            return List.copyOf(buckets);
        });
    }

    @Override
    public boolean bucketExists(String bucket) {
        return locked("检查存储区", () -> {
            BasicFileAttributes attributes = paths.attributes(paths.zone(bucket));
            return attributes != null && attributes.isDirectory();
        });
    }

    @Override
    public void createBucket(String bucket) {
        requireWritable();
        locked("创建存储区", () -> {
            Path zone = paths.zone(bucket);
            if (paths.attributes(zone) == null) {
                checkFreeSpace();
            }
            paths.ensureDirectories(zone);
            return null;
        });
    }

    @Override
    public void deleteBucket(String bucket) {
        requireWritable();
        locked("删除存储区", () -> {
            Files.delete(requiredZone(bucket));
            return null;
        });
    }

    @Override
    public void putObject(String bucket, String objectName, InputStream stream, long size, String contentType) {
        putObjectWithDigest(bucket, objectName, stream, size);
    }

    /** Returns the SHA-256 of the bytes that were atomically published, without reopening the target. */
    public String putObjectWithDigest(String bucket, String objectName, InputStream stream, long size) {
        return putObjectWithDigest(bucket, objectName, stream, size, true);
    }

    /** Publishes a file only if its destination does not exist at commit time. */
    public String putNewObjectWithDigest(String bucket, String objectName, InputStream stream, long size) {
        return putObjectWithDigest(bucket, objectName, stream, size, false);
    }

    private String putObjectWithDigest(String bucket, String objectName, InputStream stream, long size, boolean replace) {
        requireWritable();
        if (stream == null || size < 0 || (folderKey(objectName) && (size != 0 || !replace))) {
            throw new StorageException("无效的对象数据流或大小");
        }
        if (folderKey(objectName)) {
            locked("检查目录对象", () -> {
                paths.attributes(target(bucket, objectName));
                return null;
            });
            return io("创建目录对象", () -> {
                String digest = RawFsIo.copyExactly(stream, null, 0);
                return locked("发布目录对象", () -> {
                    Path directory = target(bucket, objectName);
                    if (paths.attributes(directory) == null) {
                        checkFreeSpace();
                    }
                    paths.ensureDirectories(directory);
                    return digest;
                });
            });
        }
        locked("检查上传路径", () -> {
            checkFileTarget(bucket, objectName, replace);
            return null;
        });
        return stage(staged -> {
            String digest;
            try (FileChannel output = RawFsIo.newFile(staged)) {
                digest = RawFsIo.copyExactly(stream, output, size);
                output.force(true);
            }
            publishFile(staged, bucket, objectName, replace);
            return digest;
        });
    }

    /** Captures metadata and opens the corresponding object within the same namespace lock. */
    public OpenObject openObject(String bucket, String objectName) {
        return locked("打开对象", () -> {
            Path path = target(bucket, objectName);
            StorageObjectStat stat = stat(path, objectName);
            InputStream body = stat.contentType() == null ? InputStream.nullInputStream()
                    : RawFsIo.openRange(path, 0, stat.size());
            return new OpenObject(stat, body);
        });
    }

    public record OpenObject(StorageObjectStat stat, InputStream body) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            body.close();
        }
    }

    @Override
    public InputStream getObject(String bucket, String objectName, Long offset, Long length) {
        return locked("读取对象", () -> {
            Path path = target(bucket, objectName);
            BasicFileAttributes attributes = requireObject(path, objectName);
            long size = attributes.isDirectory() ? 0 : attributes.size();
            long start = offset == null ? 0 : offset;
            if (start < 0 || start > size || (length != null && (length < 0 || length > size - start))) {
                throw new StorageRequestException("无效的对象字节范围");
            }
            long count = length == null ? size - start : length;
            return attributes.isDirectory() ? InputStream.nullInputStream() : RawFsIo.openRange(path, start, count);
        });
    }

    @Override
    public StorageObjectStat statObject(String bucket, String objectName) {
        return locked("查看对象属性", () -> stat(target(bucket, objectName), objectName));
    }

    private StorageObjectStat stat(Path path, String objectName) throws IOException {
        BasicFileAttributes attributes = requireObject(path, objectName);
        String contentType = attributes.isDirectory() ? null : Files.probeContentType(path);
        return new StorageObjectStat(objectName, attributes.isDirectory() ? 0 : attributes.size(),
                !attributes.isDirectory() && contentType == null ? BINARY_CONTENT_TYPE : contentType,
                null, stamp(attributes.lastModifiedTime().toInstant()), null);
    }

    @Override
    public boolean objectExists(String bucket, String objectName) {
        return locked("检查对象", () -> {
            Path zone = paths.zone(bucket);
            Path path = paths.key(zone, objectName);
            BasicFileAttributes attributes = paths.attributes(path);
            return attributes != null && (!folderKey(objectName) || attributes.isDirectory());
        });
    }

    @Override
    public List<StorageObjectSummary> listObjects(String bucket, String prefix, boolean recursive) {
        return locked("列举对象", () -> {
            Path zone = requiredZone(bucket);
            String requested = prefix == null ? "" : prefix;
            Path anchor = zone;
            List<StorageObjectSummary> objects = new ArrayList<>();
            if (!requested.isEmpty()) {
                Path candidate = paths.key(zone, requested);
                // Check an exact path even for partial-prefix searches so it cannot name a link.
                BasicFileAttributes attributes = paths.attributes(candidate);
                if (folderKey(requested)) {
                    if (attributes == null || !attributes.isDirectory()) {
                        return List.of();
                    }
                    objects.add(summary(requested, attributes));
                    anchor = candidate;
                } else {
                    anchor = candidate.getParent();
                }
            }
            scanObjects(zone, anchor, requested, recursive, false, objects);
            objects.sort(Comparator.comparing(StorageObjectSummary::objectName));
            return List.copyOf(objects);
        });
    }

    private void scanObjects(Path zone, Path directory, String prefix, boolean recursive, boolean strict,
                             List<StorageObjectSummary> objects) throws IOException {
        for (Path child : paths.children(directory)) {
            if (!RawFsPaths.validComponent(child.getFileName().toString())) {
                if (strict) {
                    throw new StorageException("源目录含有无法安全复制的名称，未删除: " + prefix);
                }
                continue;
            }
            BasicFileAttributes attributes = strict ? paths.attributes(child) : scannable(child);
            if (attributes == null) {
                if (strict) {
                    throw new StorageException("源目录在移动时发生变化，未删除: " + prefix);
                }
                continue;
            }
            String key = zone.relativize(child).toString().replace('\\', '/') + (attributes.isDirectory() ? "/" : "");
            if (key.startsWith(prefix)) {
                objects.add(summary(key, attributes));
                if (recursive && attributes.isDirectory()) {
                    scanObjects(zone, child, prefix, true, strict, objects);
                }
            }
        }
    }

    private StorageObjectSummary summary(String key, BasicFileAttributes attributes) {
        return new StorageObjectSummary(key, attributes.isDirectory() ? 0 : attributes.size(), attributes.isDirectory(),
                stamp(attributes.lastModifiedTime().toInstant()), null);
    }

    private BasicFileAttributes scannable(Path path) throws IOException {
        try {
            return paths.attributes(path);
        } catch (RawFsPaths.UnsafePathException ignored) {
            return null;
        }
    }

    @Override
    public void copyObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        requireWritable();
        locked("复制对象", () -> {
            NamespaceOp op = namespaceOp(sourceBucket, sourceObjectName, destBucket, destObjectName);
            requireFreeTarget(op);
            stage(staged -> {
                copyTree(op.source(), staged);
                paths.ensureDirectories(op.target().getParent());
                requireFreeTarget(op);
                RawFsIo.move(staged, op.target(), false);
                return null;
            });
            return null;
        });
    }

    @Override
    public void renameObject(String bucket, String sourceObjectName, String targetObjectName) {
        moveObject(bucket, sourceObjectName, bucket, targetObjectName);
    }

    @Override
    public void moveObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        requireWritable();
        locked("移动对象", () -> {
            NamespaceOp op = namespaceOp(sourceBucket, sourceObjectName, destBucket, destObjectName);
            if (!op.source().equals(op.target())) {
                requireFreeTarget(op);
                ensureParent(op.target());
                requireFreeTarget(op);
                paths.attributes(op.source());
                RawFsIo.move(op.source(), op.target(), false);
            } else if (!op.source().toString().equals(op.target().toString())) {
                throw new StorageException("源与目标路径不能使用不同的文件系统别名");
            }
            return null;
        });
    }

    private NamespaceOp namespaceOp(String sourceBucket, String sourceKey, String destBucket, String destKey)
            throws IOException {
        Path source = target(sourceBucket, sourceKey);
        Path target = target(destBucket, destKey);
        boolean directory = requireObject(source, sourceKey).isDirectory();
        if (!directory && folderKey(destKey)) {
            throw new StorageException("不能将文件移动或复制为目录");
        }
        paths.attributes(target);
        return new NamespaceOp(source, target);
    }

    private void requireFreeTarget(NamespaceOp op) throws IOException {
        if (op.target().startsWith(op.source()) || paths.attributes(op.target()) != null) {
            throw new StorageException("目标已存在或与源路径重叠: " + op.target());
        }
    }

    private void copyTree(Path source, Path target) throws IOException {
        BasicFileAttributes attributes = paths.attributes(source);
        if (attributes == null) {
            throw new StorageObjectNotFoundException("复制源不存在: " + source);
        }
        if (attributes.isDirectory()) {
            Files.createDirectory(target);
            for (Path child : paths.children(source)) {
                copyTree(child, target.resolve(child.getFileName()));
            }
        } else {
            try (FileChannel in = RawFsIo.readFile(source); FileChannel out = RawFsIo.newFile(target)) {
                RawFsIo.transfer(in, out, attributes.size());
                out.force(true);
            }
        }
    }

    @Override
    public boolean isDirectory(String bucket, String objectName) {
        return locked("识别目录对象", () -> {
            BasicFileAttributes attributes = requireObject(target(bucket, objectName), objectName);
            return attributes.isDirectory();
        });
    }

    @Override
    public void deleteDirectoryIfUnchanged(String bucket, String prefix, List<StorageObjectSummary> expected) {
        requireWritable();
        if (!folderKey(prefix)) {
            throw new StorageException("目录移动需要以斜杠结尾的源路径");
        }
        locked("验证并删除移动源目录", () -> {
            Path zone = requiredZone(bucket);
            Path directory = paths.key(zone, prefix);
            List<StorageObjectSummary> current = new ArrayList<>();
            current.add(summary(prefix, requireObject(directory, prefix)));
            scanObjects(zone, directory, prefix, true, true, current);
            current.sort(Comparator.comparing(StorageObjectSummary::objectName));
            if (!current.equals(expected)) {
                throw new StorageException("源目录在移动时发生变化，未删除: " + prefix);
            }
            trash.delete(bucket, prefix);
            return null;
        });
    }

    @Override
    public void deleteObject(String bucket, String objectName) {
        requireWritable();
        trash.delete(bucket, objectName);
    }

    /** Same trash semantics as deleteObject, but reports a missing object atomically. */
    public void deleteExistingObject(String bucket, String objectName) {
        requireWritable();
        locked("删除对象", () -> {
            requireObject(target(bucket, objectName), objectName);
            trash.delete(bucket, objectName);
            return null;
        });
    }

    @Override
    public String getPresignedDownloadUrl(String bucket, String objectName, String fileName, int expirySeconds) {
        throw new UnsupportedOperationException("原始目录存储不支持预签名 URL");
    }

    @Override
    public String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds) {
        throw new UnsupportedOperationException("原始目录存储不支持预签名 URL");
    }

    @Override
    public String createMultipartUpload(String bucket, String objectName, String contentType, long totalSize,
                                        long partSize) {
        requireWritable();
        return multipart.create(bucket, objectName, totalSize, partSize);
    }

    @Override
    public String uploadPart(String bucket, String objectName, String uploadId, int partNumber,
                             InputStream bodyStream, long contentLength) {
        requireWritable();
        return multipart.upload(bucket, objectName, uploadId, partNumber, bodyStream, contentLength);
    }

    @Override
    public List<StorageMultipartPart> listParts(String bucket, String objectName, String uploadId) {
        requireWritable();
        return multipart.list(bucket, objectName, uploadId);
    }

    @Override
    public String completeMultipartUpload(String bucket, String objectName, String uploadId,
                                          List<StorageMultipartPart> parts) {
        requireWritable();
        return multipart.complete(bucket, objectName, uploadId, parts);
    }

    @Override
    public void abortMultipartUpload(String bucket, String objectName, String uploadId) {
        requireWritable();
        multipart.abort(bucket, objectName, uploadId);
    }

    @Override
    public int trashRetentionDays() {
        return trash.retentionDays();
    }

    @Override
    public List<TrashEntry> listTrash(String zoneName) {
        return trash.list(zoneName);
    }

    /** Counts any remaining on-disk entry, including incomplete or unreadable trash metadata. */
    public boolean hasTrashData() {
        return locked("检查回收站数据", () -> !paths.children(rootDir.resolve(".trash")).isEmpty());
    }

    @Override
    public TrashRestoreResult restoreTrash(String trashId, TrashRestoreStrategy strategy, String actor) {
        requireWritable();
        return trash.restore(trashId, strategy, actor);
    }

    @Override
    public boolean purgeTrash(String trashId) {
        requireWritable();
        return trash.purge(trashId);
    }

    @Override
    public long emptyTrash(String zoneName) {
        requireWritable();
        return trash.empty(zoneName);
    }

    /** Listing is a snapshot only; collectGarbage enforces the same age and in-flight checks again. */
    public List<String> garbageUploadCandidates(Instant now) {
        requireWritable();
        Instant cutoff = now.minus(STAGING_RETENTION);
        return locked("列举已到期分片", () -> {
            List<String> candidates = new ArrayList<>();
            for (Path path : paths.children(uploads)) {
                String id = path.getFileName().toString();
                if (RawFsPaths.validId(id) && !isWriting(path)) {
                    try {
                        if (ownedUsage(path).latest().isBefore(cutoff)) {
                            candidates.add(id);
                        }
                    } catch (IOException | StorageException e) {
                        log.warn("跳过无法安全清理的原始目录暂存项 {}", path, e);
                    }
                }
            }
            return List.copyOf(candidates);
        });
    }

    @Override
    public void collectGarbage(Instant now, Predicate<String> activeUpload) {
        requireWritable();
        Objects.requireNonNull(now);
        Objects.requireNonNull(activeUpload);
        locked("清理原始目录存储", () -> {
            trash.collect(now);
            Instant cutoff = now.minus(STAGING_RETENTION);
            for (Path entry : paths.children(staging)) {
                if (entry.equals(uploads) || entry.equals(temp)) {
                    for (Path staged : paths.children(entry)) {
                        String id = staged.getFileName().toString();
                        if (!(entry.equals(uploads) && RawFsPaths.validId(id) && activeUpload.test(id))) {
                            collectStaged(staged, cutoff);
                        }
                    }
                } else {
                    collectStaged(entry, cutoff);
                }
            }
            return null;
        });
    }

    private void collectStaged(Path path, Instant cutoff) {
        if (!isWriting(path)) {
            try {
                if (ownedUsage(path).latest().isBefore(cutoff)) {
                    deleteTree(path);
                }
            } catch (IOException | StorageException e) {
                log.warn("跳过无法安全清理的原始目录暂存项 {}", path, e);
            }
        }
    }

    @Override
    public StorageHealth healthCheck() {
        synchronized (state) {
            Long usable = null;
            Long total = null;
            try {
                FileStore store = rootFileStore();
                usable = store.getUsableSpace();
                total = store.getTotalSpace();
                for (Path internal : List.of(staging, temp, uploads, rootDir.resolve(".trash"))) {
                    BasicFileAttributes attributes = paths.attributes(internal);
                    if (attributes != null && (!attributes.isDirectory() || (!readOnly && !Files.isWritable(internal)))) {
                        throw new StorageException("原始存储内部目录不可用: " + internal);
                    }
                }
                Usage usage = treeUsage(staging, store);
                boolean healthy = readOnly || (Files.isWritable(rootDir) && usable >= minFreeSpaceBytes);
                String message = healthy ? "OK" : usable < minFreeSpaceBytes
                        ? "原始目录存储可用空间低于水位" : "原始目录存储根目录不可写";
                return new StorageHealth(providerType(), healthy, false, message,
                        usable, total, usage.files(), usage.bytes());
            } catch (IOException | StorageException e) {
                return new StorageHealth(providerType(), false, false, e.getMessage(), usable, total);
            }
        }
    }

    void checkFreeSpace() throws IOException {
        if (minFreeSpaceBytes > 0 && rootFileStore().getUsableSpace() < minFreeSpaceBytes) {
            throw new StorageException("原始目录存储可用空间低于水位");
        }
    }

    void ensureParent(Path target) throws IOException {
        Path parent = target.getParent();
        if (paths.attributes(parent) == null) {
            checkFreeSpace();
        }
        paths.ensureDirectories(parent);
    }

    FileStore rootFileStore() throws IOException {
        BasicFileAttributes attributes = paths.attributes(rootDir);
        if (attributes == null || !attributes.isDirectory()) {
            throw new StorageException("原始目录存储根目录不存在");
        }
        return Files.getFileStore(rootDir);
    }

    Path target(String bucket, String key) throws IOException {
        Path zone = paths.zone(bucket);
        Path path = paths.key(zone, key);
        requireZone(zone, bucket);
        return path;
    }

    private Path requiredZone(String bucket) throws IOException {
        Path path = paths.zone(bucket);
        requireZone(path, bucket);
        return path;
    }

    private void requireZone(Path path, String bucket) throws IOException {
        BasicFileAttributes attributes = paths.attributes(path);
        if (attributes == null || !attributes.isDirectory()) {
            throw new StorageObjectNotFoundException("存储区不存在: " + bucket);
        }
    }

    private BasicFileAttributes requireObject(Path path, String key) throws IOException {
        BasicFileAttributes attributes = paths.attributes(path);
        if (attributes == null || (folderKey(key) && !attributes.isDirectory())) {
            throw new StorageObjectNotFoundException("对象不存在: " + key);
        }
        return attributes;
    }

    Path checkFileTarget(String bucket, String key) throws IOException {
        return checkFileTarget(bucket, key, true);
    }

    private Path checkFileTarget(String bucket, String key, boolean replace) throws IOException {
        Path target = target(bucket, key);
        BasicFileAttributes attributes = paths.attributes(target);
        if (folderKey(key) || (attributes != null && !attributes.isRegularFile())) {
            throw new StorageException("目标不是文件: " + key);
        }
        if (!replace && attributes != null) {
            throw new StorageException("目标对象已存在");
        }
        return target;
    }

    void publishFile(Path staged, String bucket, String key) {
        publishFile(staged, bucket, key, true);
    }

    private void publishFile(Path staged, String bucket, String key, boolean replace) {
        locked("发布对象", () -> {
            Path target = checkFileTarget(bucket, key, replace);
            paths.ensureDirectories(target.getParent());
            checkFileTarget(bucket, key, replace);
            BasicFileAttributes attributes = paths.attributes(staged);
            if (attributes == null || !attributes.isRegularFile()) {
                throw new StorageException("缺少待发布的原始目录暂存文件");
            }
            RawFsIo.move(staged, target, replace);
            return null;
        });
    }

    <T> T stage(PathAction<T> action) {
        Path staged = locked("创建暂存路径", () -> {
            checkFreeSpace();
            paths.ensureDirectories(temp);
            Path path = temp.resolve(newId() + ".tmp");
            beginWriting(path);
            return path;
        });
        try {
            return io("写入暂存项", () -> action.run(staged));
        } finally {
            synchronized (state) {
                deleteQuietly(staged);
                endWriting(staged);
            }
        }
    }

    Usage ownedUsage(Path path) throws IOException {
        return treeUsage(path, rootFileStore());
    }

    private Usage treeUsage(Path path, FileStore store) throws IOException {
        BasicFileAttributes attributes = paths.attributes(path);
        if (attributes == null) {
            return new Usage(0, 0, Instant.MIN);
        }
        requireSameStore(path, store);
        Instant time = attributes.lastModifiedTime().toInstant();
        if (attributes.isRegularFile()) {
            return new Usage(1, attributes.size(), time);
        }
        long files = 0;
        long bytes = 0;
        for (Path child : paths.children(path)) {
            Usage usage = treeUsage(child, store);
            files += usage.files();
            bytes += usage.bytes();
            if (usage.latest().isAfter(time)) {
                time = usage.latest();
            }
        }
        return new Usage(files, bytes, time);
    }

    private static void requireSameStore(Path path, FileStore store) throws IOException {
        if (!Files.getFileStore(path).equals(store)) {
            throw new StorageException("不允许进入不同的文件系统: " + path);
        }
    }

    void deleteTree(Path path) throws IOException {
        if (paths.attributes(path) != null) {
            // Validate the full tree before removing anything, and recheck during removal.
            FileStore store = rootFileStore();
            treeUsage(path, store);
            deleteTree(path, store);
        }
    }

    private void deleteTree(Path path, FileStore store) throws IOException {
        BasicFileAttributes attributes = paths.attributes(path);
        if (attributes != null) {
            requireSameStore(path, store);
            if (attributes.isDirectory()) {
                for (Path child : paths.children(path)) {
                    deleteTree(child, store);
                }
            }
            if (paths.attributes(path) != null) {
                requireSameStore(path, store);
                Files.deleteIfExists(path);
            }
        }
    }

    void deleteQuietly(Path path) {
        try {
            deleteTree(path);
        } catch (IOException | StorageException e) {
            log.warn("无法清理原始目录存储路径 {}", path, e);
        }
    }

    boolean isWriting(Path path) {
        return state.writing.stream().anyMatch(active -> active.startsWith(path) || path.startsWith(active));
    }

    void beginWriting(Path path) {
        state.writing.add(path);
    }

    void endWriting(Path path) {
        state.writing.remove(path);
    }

    <T> T locked(String operation, IoAction<T> action) {
        synchronized (state) {
            return io(operation, action);
        }
    }

    static <T> T io(String operation, IoAction<T> action) {
        try {
            return action.run();
        } catch (IOException e) {
            throw new StorageException("原始目录存储无法" + operation, e);
        }
    }

    static boolean folderKey(String key) {
        return key != null && key.endsWith("/");
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    private void requireWritable() {
        if (readOnly) {
            throw new StorageException("当前数据源为只读模式");
        }
    }

    private LocalDateTime stamp(Instant time) {
        return LocalDateTime.ofInstant(time, clock.getZone());
    }

    private record NamespaceOp(Path source, Path target) {
    }

    record Usage(long files, long bytes, Instant latest) {
    }

    @FunctionalInterface
    interface IoAction<T> {
        T run() throws IOException;
    }

    @FunctionalInterface
    interface PathAction<T> {
        T run(Path path) throws IOException;
    }

    private static final class State {
        private final Set<Path> writing = new HashSet<>();
    }
}
