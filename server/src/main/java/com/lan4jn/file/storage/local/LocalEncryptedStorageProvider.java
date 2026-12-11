package com.lan4jn.file.storage.local;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.entity.StorageBucketEntity;
import com.lan4jn.file.entity.StorageObjectEntity;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.StorageRequestException;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import com.lan4jn.file.storage.TrashSummary;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/** A transactional namespace over immutable, optionally encrypted local blobs. */
public final class LocalEncryptedStorageProvider implements TrashCapableProvider {
    private static final String ACTIVE = "ACTIVE";
    private static final String DELETED = "DELETED";
    private static final String TRASHED = "TRASHED";
    private static final String TRASH_PREFIX = "__trash__/";
    private static final int MAX_KEY_LENGTH = 1000;
    private static final int GC_BATCH_SIZE = 250;
    private static final long STAGING_GRACE_MILLIS = Duration.ofHours(24).toMillis();
    private static final int ENCRYPTION_VERSION = 1;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Object[] NAMESPACE_LOCKS = IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    private static final Logger log = LoggerFactory.getLogger(LocalEncryptedStorageProvider.class);
    private static final Set<Path> WRITING_STAGING = ConcurrentHashMap.newKeySet();
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private final LocalStorageFiles files;
    private final Object namespaceLock;
    private final StorageBucketRepository buckets;
    private final StorageObjectRepository objects;
    private final TransactionTemplate transactions;
    private final LocalMultipartUploads uploads;
    private final MasterKeyRing keyRing;
    private final ChunkedAesGcmCipher cipher;
    private final boolean encryptionEnabled;
    private final int chunkSize;
    private final long retentionMillis;
    private final String datasourceId;
    private final boolean readOnly;

    public LocalEncryptedStorageProvider(StorageProperties.Local properties, String defaultBucket,
                                         MasterKeyRing keyRing, ChunkedAesGcmCipher cipher,
                                         StorageBucketRepository buckets, StorageObjectRepository objects,
                                         PlatformTransactionManager tx, ObjectMapper objectMapper) {
        this(properties, defaultBucket, keyRing, cipher, buckets, objects, tx, objectMapper, false);
    }

    public LocalEncryptedStorageProvider(StorageProperties.Local properties, String defaultBucket,
                                         MasterKeyRing keyRing, ChunkedAesGcmCipher cipher,
                                         StorageBucketRepository buckets, StorageObjectRepository objects,
                                         PlatformTransactionManager tx, ObjectMapper objectMapper, boolean readOnly) {
        this(properties, keyRing, cipher, buckets, objects, tx, objectMapper, null, defaultBucket, readOnly);
    }

    /** Creates a datasource-scoped provider; buckets are provisioned separately. */
    public LocalEncryptedStorageProvider(StorageProperties.Local properties, MasterKeyRing keyRing,
                                         ChunkedAesGcmCipher cipher, StorageBucketRepository buckets,
                                         StorageObjectRepository objects, PlatformTransactionManager tx,
                                         ObjectMapper objectMapper, String datasourceId) {
        this(properties, keyRing, cipher, buckets, objects, tx, objectMapper, datasourceId, false);
    }

    public LocalEncryptedStorageProvider(StorageProperties.Local properties, MasterKeyRing keyRing,
                                         ChunkedAesGcmCipher cipher, StorageBucketRepository buckets,
                                         StorageObjectRepository objects, PlatformTransactionManager tx,
                                         ObjectMapper objectMapper, String datasourceId, boolean readOnly) {
        this(properties, keyRing, cipher, buckets, objects, tx, objectMapper,
                requireDatasourceId(datasourceId), null, readOnly);
    }

    private LocalEncryptedStorageProvider(StorageProperties.Local properties, MasterKeyRing keyRing,
                                          ChunkedAesGcmCipher cipher, StorageBucketRepository buckets,
                                          StorageObjectRepository objects, PlatformTransactionManager tx,
                                          ObjectMapper objectMapper, String datasourceId, String defaultBucket,
                                          boolean readOnly) {
        this.datasourceId = datasourceId;
        this.readOnly = readOnly;
        this.files = new LocalStorageFiles(properties.getRootDir(), properties.getMinFreeSpaceBytes(), readOnly);
        this.namespaceLock = NAMESPACE_LOCKS[Math.floorMod(files.root.hashCode(), NAMESPACE_LOCKS.length)];
        this.buckets = buckets;
        this.objects = objects;
        this.transactions = new TransactionTemplate(tx);
        // Each mutation must commit before returning success, even if invoked by a transactional caller.
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.keyRing = keyRing;
        this.cipher = cipher;
        this.encryptionEnabled = properties.getEncryption().isEnabled();
        this.chunkSize = properties.getChunkSizeBytes();
        if (chunkSize <= 0 || properties.getTrashRetentionDays() < 0) {
            throw new StorageException("Invalid local storage chunk size or trash retention");
        }
        this.retentionMillis = Duration.ofDays(properties.getTrashRetentionDays()).toMillis();
        this.uploads = new LocalMultipartUploads(this, files, objectMapper, keyRing, cipher, encryptionEnabled, chunkSize);
        if (datasourceId == null && !readOnly) {
            createBucket(defaultBucket);
        }
    }

    @Override
    public String providerType() {
        return "local";
    }

    @Override
    public boolean supportsAtomicNamespaceOps() {
        return true;
    }

    @Override
    public boolean supportsTrash() {
        return true;
    }

    @Override
    public String getPresignedDownloadUrl(String bucket, String objectName, String fileName, int expirySeconds) {
        throw new UnsupportedOperationException("Local storage does not support presigned URLs");
    }

    @Override
    public String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds) {
        throw new UnsupportedOperationException("Local storage does not support presigned URLs");
    }

    @Override
    public List<StorageBucketInfo> listBuckets() {
        return locked(() -> findScopedBuckets().stream()
                .filter(bucket -> ACTIVE.equals(bucket.getStatus()))
                .sorted(Comparator.comparing(this::bucketDisplayName))
                .map(b -> new StorageBucketInfo(bucketDisplayName(b), dateTime(b.getCreateTime())))
                .toList());
    }

    @Override
    public boolean bucketExists(String bucket) {
        validateBucket(bucket);
        return locked(() -> activeBucket(bucket).isPresent());
    }

    @Override
    public void createBucket(String bucket) {
        validateBucket(bucket);
        mutate(() -> {
            String key = storageBucketKey(bucket);
            StorageBucketEntity entity = buckets.findById(key).orElse(null);
            if (entity == null) {
                entity = new StorageBucketEntity();
                entity.setBucketName(key);
                entity.setDatasourceId(datasourceId);
                if (datasourceId != null) {
                    entity.setPhysicalName(bucket);
                }
            } else if (!owns(entity) || !bucket.equals(bucketDisplayName(entity))) {
                throw new StorageException("Local storage bucket key collision: " + bucket);
            }
            if (!ACTIVE.equals(entity.getStatus())) {
                long now = System.currentTimeMillis();
                entity.setStatus(ACTIVE);
                entity.setCreateTime(now);
                entity.setUpdateTime(now);
                buckets.saveAndFlush(entity);
            }
            return null;
        });
    }

    @Override
    public void deleteBucket(String bucket) {
        validateBucket(bucket);
        mutate(() -> {
            StorageBucketEntity entity = requiredBucket(bucket);
            if (!prefixRows(bucket, "").isEmpty()) {
                throw new StorageException("Storage bucket is not empty: " + bucket);
            }
            entity.setStatus(DELETED);
            entity.setUpdateTime(System.currentTimeMillis());
            buckets.saveAndFlush(entity);
            return null;
        });
    }

    @Override
    public void putObject(String bucket, String objectName, InputStream stream, long size, String contentType) {
        requireWritable();
        validateTarget(bucket, objectName);
        if (stream == null || size < 0 || (isFolderKey(objectName) && size != 0)) {
            throw new StorageException("Invalid local object stream or size");
        }
        if (isFolderKey(objectName)) {
            try {
                String digest = LocalStorageFiles.copyExactly(stream, null, 0);
                publish(bucket, objectName, contentType, new Blob(null, 0, 0, digest, null), null);
            } catch (IOException e) {
                throw new StorageException("Cannot read local folder marker stream", e);
            }
            return;
        }
        saveBlob(bucket, objectName, contentType, LocalStorageFiles.newId(), (channel, path, id) ->
                writeBlob(stream, channel, id, size, encryptionEnabled, chunkSize));
    }

    @Override
    public InputStream getObject(String bucket, String objectName, Long offset, Long length) {
        validateTarget(bucket, objectName);
        StorageObjectEntity row = locked(() -> activeBucket(bucket).flatMap(b -> activeObject(bucket, objectName))
                .orElseThrow(() -> missing(objectName)));
        long size = row.getPlainSize();
        long start = offset == null ? 0 : offset;
        if (start < 0 || start > size || (length != null && (length < 0 || length > size - start))) {
            throw new StorageRequestException("Invalid local object byte range");
        }
        long count = length == null ? size - start : length;
        if (Boolean.TRUE.equals(row.getFolder())) {
            return InputStream.nullInputStream();
        }
        boolean encrypted = Objects.equals(row.getEncryptionVersion(), ENCRYPTION_VERSION);
        Path path = files.blob(row.getBlobId(), encrypted);
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != row.getStoredSize()) {
                throw new StorageException("Local blob is missing or has an invalid length");
            }
            if (encrypted) {
                byte[] dek = keyRing.unwrapDek(row.getKekId(), row.getEncryptedDek());
                return cipher.openDecryptStream(path, row.getBlobId(), dek, size, start, count);
            }
            if (!Objects.equals(row.getEncryptionVersion(), 0) || row.getStoredSize() != size) {
                throw new StorageException("Invalid local blob format");
            }
            return openPlainRange(path, start, count);
        } catch (IOException e) {
            throw new StorageException("Cannot open local object", e);
        }
    }

    private static InputStream openPlainRange(Path path, long offset, long size) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            channel.position(offset);
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        return new FilterInputStream(Channels.newInputStream(channel)) {
            private long remaining = size;

            @Override
            public int read() throws IOException {
                if (remaining == 0) {
                    return -1;
                }
                int value = in.read();
                if (value < 0) {
                    throw new IOException("Truncated local blob");
                }
                remaining--;
                return value;
            }

            @Override
            public int read(byte[] bytes, int off, int len) throws IOException {
                Objects.checkFromIndexSize(off, len, bytes.length);
                if (len == 0) {
                    return 0;
                }
                if (remaining == 0) {
                    return -1;
                }
                int count = in.read(bytes, off, (int) Math.min(remaining, len));
                if (count < 0) {
                    throw new IOException("Truncated local blob");
                }
                remaining -= count;
                return count;
            }

            @Override
            public long skip(long n) throws IOException {
                long count = Math.max(0, Math.min(remaining, n));
                channel.position(channel.position() + count);
                remaining -= count;
                return count;
            }

            @Override
            public int available() {
                return (int) Math.min(remaining, Integer.MAX_VALUE);
            }
        };
    }

    @Override
    public StorageObjectStat statObject(String bucket, String objectName) {
        validateTarget(bucket, objectName);
        return locked(() -> {
            if (activeBucket(bucket).isEmpty()) {
                throw missing(objectName);
            }
            Optional<StorageObjectEntity> row = activeObject(bucket, objectName);
            if (row.isPresent()) {
                StorageObjectEntity item = row.get();
                return new StorageObjectStat(objectName, item.getPlainSize(), item.getContentType(), item.getEtag(),
                        dateTime(item.getUpdateTime()), item.getSha256());
            }
            if (isFolderKey(objectName) && !prefixRows(bucket, objectName).isEmpty()) {
                return new StorageObjectStat(objectName, 0, null, null, null, null);
            }
            throw missing(objectName);
        });
    }

    @Override
    public boolean objectExists(String bucket, String objectName) {
        validateTarget(bucket, objectName);
        return locked(() -> activeBucket(bucket).isPresent() && (activeObject(bucket, objectName).isPresent()
                || (isFolderKey(objectName) && !prefixRows(bucket, objectName).isEmpty())));
    }

    @Override
    public List<StorageObjectSummary> listObjects(String bucket, String prefix, boolean recursive) {
        validateBucket(bucket);
        String requestedPrefix = prefix == null ? "" : prefix;
        return locked(() -> {
            requiredBucket(bucket);
            TreeMap<String, StorageObjectSummary> results = new TreeMap<>();
            for (StorageObjectEntity row : prefixRows(bucket, requestedPrefix)) {
                String key = row.getObjectKey();
                int separator = key.indexOf('/', requestedPrefix.length());
                if (!recursive && separator >= 0 && separator < key.length() - 1) {
                    String folder = key.substring(0, separator + 1);
                    results.putIfAbsent(folder, new StorageObjectSummary(folder, 0, true, null, null));
                } else {
                    results.put(key, new StorageObjectSummary(key, row.getPlainSize(), Boolean.TRUE.equals(row.getFolder()),
                            dateTime(row.getUpdateTime()), row.getEtag()));
                }
            }
            return List.copyOf(results.values());
        });
    }

    @Override
    public void copyObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        rewriteNamespace(sourceBucket, sourceObjectName, destBucket, destObjectName, true);
    }

    @Override
    public void renameObject(String bucket, String sourceObjectName, String targetObjectName) {
        moveObject(bucket, sourceObjectName, bucket, targetObjectName);
    }

    @Override
    public void moveObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        rewriteNamespace(sourceBucket, sourceObjectName, destBucket, destObjectName, false);
    }

    private void rewriteNamespace(String sourceBucket, String sourceName, String destBucket, String destName, boolean copy) {
        validateTarget(sourceBucket, sourceName);
        validateTarget(destBucket, destName);
        mutate(() -> {
            requiredBucket(sourceBucket);
            requiredBucket(destBucket);
            Namespace source = namespace(sourceBucket, sourceName);
            boolean folder = isFolderKey(source.key());
            String target = folder && !isFolderKey(destName) ? destName + "/" : destName;
            if (folder != isFolderKey(target)) {
                throw new StorageException("Cannot change the object type during namespace operations");
            }
            boolean sameBucket = sourceBucket.equals(destBucket);
            if (!copy && sameBucket && source.key().equals(target)) {
                return null;
            }
            if ((sameBucket && folder && target.startsWith(source.key()))
                    || (folder ? !prefixRows(destBucket, target).isEmpty() : activeObject(destBucket, target).isPresent())) {
                throw new StorageException("Destination already exists or overlaps the source namespace: " + target);
            }
            long now = System.currentTimeMillis();
            List<StorageObjectEntity> changed = new ArrayList<>(source.rows().size());
            for (StorageObjectEntity row : source.rows()) {
                String key = target + row.getObjectKey().substring(source.key().length());
                validateKey(key);
                StorageObjectEntity item = copy ? copyMetadata(row, now) : row;
                item.setBucketName(storageBucketKey(destBucket));
                item.setObjectKey(key);
                item.setParentPrefix(parentPrefix(key));
                item.setUpdateTime(now);
                changed.add(item);
            }
            // All rows change in one transaction; immutable data files are never moved or copied.
            objects.saveAllAndFlush(changed);
            return null;
        });
    }

    @Override
    public void deleteDirectoryIfUnchanged(String bucket, String prefix, List<StorageObjectSummary> expected) {
        locked(() -> {
            TrashCapableProvider.super.deleteDirectoryIfUnchanged(bucket, prefix, expected);
            return null;
        });
    }

    @Override
    public void deleteObject(String bucket, String objectName) {
        validateTarget(bucket, objectName);
        mutate(() -> {
            requiredBucket(bucket);
            trashTarget(bucket, objectName, System.currentTimeMillis(), currentUsername());
            return null;
        });
    }

    /** Called during a trash namespace transaction, including for an overwritten restore target. */
    public void trashTarget(String bucket, String key, long now, String username) {
        requireWritable();
        requiredBucket(bucket);
        Namespace namespace = findNamespace(bucket, key);
        if (namespace == null) {
            return;
        }
        List<StorageObjectEntity> rows = new ArrayList<>(namespace.rows());
        if (isFolderKey(key) && rows.stream().noneMatch(row -> key.equals(row.getObjectKey()))) {
            rows.add(objects.saveAndFlush(folderMarker(storageBucketKey(bucket), key, now)));
        }
        String batchId = LocalStorageFiles.newId();
        rows.forEach(row -> trash(row, now, username, batchId));
        objects.saveAllAndFlush(rows);
    }

    private void trash(StorageObjectEntity row, long now, String username, String batchId) {
        row.setOriginalKey(row.getObjectKey());
        row.setObjectKey(TRASH_PREFIX + row.getId());
        row.setParentPrefix(TRASH_PREFIX);
        row.setStatus(TRASHED);
        row.setTrashBatchId(batchId);
        row.setDeletedAt(now);
        row.setDeletedBy(username);
        row.setExpireAt(now + retentionMillis);
        row.setUpdateTime(now);
    }

    private static String currentUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication == null || authentication instanceof AnonymousAuthenticationToken ? null : authentication.getName();
    }

    /** Creates an explicit marker for a missing parent during a trash namespace transaction. */
    public void createTrashRestoreParent(String bucket, String key, long now) {
        requireWritable();
        validateTarget(bucket, key);
        StorageBucketEntity owner = requiredBucket(bucket);
        objects.save(folderMarker(owner.getBucketName(), key, now));
    }

    private static StorageObjectEntity folderMarker(String bucket, String key, long now) {
        StorageObjectEntity marker = new StorageObjectEntity();
        marker.setBucketName(bucket);
        marker.setObjectKey(key);
        marker.setParentPrefix(parentPrefix(key));
        marker.setStatus(ACTIVE);
        marker.setFolder(true);
        marker.setPlainSize(0L);
        marker.setStoredSize(0L);
        marker.setEncryptionVersion(0);
        marker.setSha256(EMPTY_SHA256);
        marker.setEtag(EMPTY_SHA256);
        marker.setCreateTime(now);
        marker.setUpdateTime(now);
        return marker;
    }

    private static StorageObjectEntity copyMetadata(StorageObjectEntity source, long now) {
        StorageObjectEntity row = new StorageObjectEntity();
        row.setStatus(ACTIVE);
        row.setFolder(source.getFolder());
        row.setBlobId(source.getBlobId());
        row.setContentType(source.getContentType());
        row.setPlainSize(source.getPlainSize());
        row.setStoredSize(source.getStoredSize());
        row.setEtag(source.getEtag());
        row.setSha256(source.getSha256());
        row.setEncryptionVersion(source.getEncryptionVersion());
        row.setKekId(source.getKekId());
        row.setEncryptedDek(source.getEncryptedDek());
        row.setCreateTime(now);
        return row;
    }

    @Override
    public String createMultipartUpload(String bucket, String objectName, String contentType, long totalSize, long partSize) {
        requireWritable();
        return uploads.create(bucket, objectName, contentType, totalSize, partSize);
    }

    @Override
    public String uploadPart(String bucket, String objectName, String uploadId, int partNumber,
                             InputStream bodyStream, long contentLength) {
        requireWritable();
        return uploads.uploadPart(bucket, objectName, uploadId, partNumber, bodyStream, contentLength);
    }

    @Override
    public List<StorageMultipartPart> listParts(String bucket, String objectName, String uploadId) {
        return uploads.listParts(bucket, objectName, uploadId);
    }

    @Override
    public String completeMultipartUpload(String bucket, String objectName, String uploadId, List<StorageMultipartPart> parts) {
        requireWritable();
        return uploads.complete(bucket, objectName, uploadId, parts);
    }

    @Override
    public void abortMultipartUpload(String bucket, String objectName, String uploadId) {
        requireWritable();
        uploads.abort(bucket, objectName, uploadId);
    }

    @Override
    public StorageHealth healthCheck() {
        return files.health(encryptionEnabled);
    }

    void requireExistingTarget(String bucket, String objectName) {
        validateTarget(bucket, objectName);
        locked(() -> requiredBucket(bucket));
    }

    Blob writeBlob(InputStream input, FileChannel out, String blobId, long size, boolean encrypted, int writeChunkSize)
            throws IOException {
        if (!encrypted) {
            return new Blob(blobId, size, size, LocalStorageFiles.copyExactly(input, out, size), null);
        }
        byte[] dek = randomBytes(32);
        MasterKeyRing.WrappedDek wrapped = keyRing.wrapDek(dek);
        ChunkedAesGcmCipher.WriteResult result = cipher.encryptStream(input, out, blobId, dek, size, writeChunkSize,
                randomBytes(8));
        return new Blob(blobId, result.plainSize(), result.storedSize(), result.sha256(), wrapped);
    }

    String saveBlob(String bucket, String objectName, String contentType, String blobId, BlobWriter writer) {
        requireExistingTarget(bucket, objectName);
        Path staging = files.stagedBlob(LocalStorageFiles.newId());
        Path target = null;
        AtomicBoolean safeToDelete = new AtomicBoolean(true);
        boolean newBlob = false;
        WRITING_STAGING.add(staging);
        try {
            files.checkFreeSpace(files.staging);
            Blob blob;
            try (FileChannel channel = FileChannel.open(staging, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                blob = writer.write(channel, staging, blobId);
                channel.force(true);
            }
            target = files.blob(blobId, blob.wrapped() != null);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new StorageException("Local blob ID collision");
            }
            newBlob = true;
            files.promoteBlob(staging, target);
            publish(bucket, objectName, contentType, blob, safeToDelete);
            return blob.sha256();
        } catch (IOException e) {
            throw new StorageException("Cannot write local blob", e);
        } finally {
            LocalStorageFiles.deleteQuietly(staging);
            WRITING_STAGING.remove(staging);
            if (newBlob && safeToDelete.get()) {
                LocalStorageFiles.deleteQuietly(target);
            }
        }
    }

    private void publish(String bucket, String key, String contentType, Blob blob, AtomicBoolean safeToDelete) {
        mutate(() -> {
            if (safeToDelete != null) {
                // Before entering the transaction there can be no DB reference. Afterwards remove only
                // on a definitely completed rollback; STATUS_UNKNOWN may represent a committed extent.
                safeToDelete.set(false);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        safeToDelete.set(status == STATUS_ROLLED_BACK);
                    }
                });
            }
            StorageBucketEntity owner = requiredBucket(bucket);
            long now = System.currentTimeMillis();
            Optional<StorageObjectEntity> previous = activeObject(bucket, key);
            if (previous.isPresent()) {
                trash(previous.get(), now, currentUsername(), LocalStorageFiles.newId());
                objects.saveAndFlush(previous.get());
            }
            StorageObjectEntity row = new StorageObjectEntity();
            row.setBucketName(owner.getBucketName());
            row.setObjectKey(key);
            row.setParentPrefix(parentPrefix(key));
            row.setStatus(ACTIVE);
            row.setFolder(isFolderKey(key));
            row.setContentType(contentType);
            row.setBlobId(blob.id());
            row.setPlainSize(blob.plainSize());
            row.setStoredSize(blob.storedSize());
            row.setSha256(blob.sha256());
            row.setEtag(blob.sha256());
            row.setEncryptionVersion(blob.wrapped() == null ? 0 : ENCRYPTION_VERSION);
            if (blob.wrapped() != null) {
                row.setKekId(blob.wrapped().kekId());
                row.setEncryptedDek(blob.wrapped().encryptedDek());
            }
            row.setCreateTime(now);
            row.setUpdateTime(now);
            objects.saveAndFlush(row);
            return null;
        });
    }

    /** Serialize trash changes with COW copies and other local namespace transactions. */
    public <T> T inTrashTransaction(Supplier<T> action) {
        return mutate(action);
    }

    @Override
    public int trashRetentionDays() {
        return (int) Duration.ofMillis(retentionMillis).toDays();
    }

    @Override
    public List<TrashEntry> listTrash(String zoneName) {
        if (zoneName != null) {
            validateBucket(zoneName);
        }
        return locked(() -> trashOperations().scopedZones().entrySet().stream()
                .filter(entry -> zoneName == null || zoneName.equals(entry.getValue()))
                .flatMap(entry -> trashRows(entry.getKey()).stream().map(row -> trashEntry(row, entry.getValue())))
                .sorted(Comparator.comparingLong(TrashEntry::deletedAt).thenComparing(TrashEntry::id).reversed())
                .toList());
    }

    @Override
    public TrashSummary summarizeTrash(String zoneName) {
        if (zoneName != null) {
            validateBucket(zoneName);
        }
        return locked(() -> trashOperations().summarize(zoneName, zone -> true));
    }

    @Override
    public TrashSummary summarizeVisibleTrash(Predicate<String> visibleZone) {
        return locked(() -> trashOperations().summarize(null, visibleZone));
    }

    @Override
    public PageResult<TrashItemDTO> listTrashPage(String zoneName, Predicate<String> visibleZone, String keyword,
                                                 int page, int pageSize) {
        return locked(() -> trashOperations().list(zoneName, visibleZone, keyword, page, pageSize));
    }

    @Override
    public TrashRestoreResponse restoreTrashBatch(List<String> ids, TrashRestoreStrategy strategy, String actor,
                                                  Consumer<String> authorizeZone) {
        return trashOperations().restoreBatch(ids, strategy, actor, authorizeZone);
    }

    @Override
    public int purgeTrashBatch(List<String> ids, Consumer<String> authorizeZone) {
        return trashOperations().purgeBatch(ids, authorizeZone);
    }

    @Override
    public int emptyTrashZones(String zoneName, Predicate<String> authorizedZone) {
        return trashOperations().empty(zoneName, authorizedZone);
    }

    private LocalEncryptedTrashOperations trashOperations() {
        return new LocalEncryptedTrashOperations(this, objects);
    }

    @Override
    public TrashRestoreResult restoreTrash(String trashId, TrashRestoreStrategy strategy, String actor) {
        return inTrashTransaction(() -> {
            StorageObjectEntity root = findTrashRow(trashId).orElseThrow(() ->
                    new StorageObjectNotFoundException("Local trash item does not exist: " + trashId));
            String bucket = findOwnedBucket(root.getBucketName()).map(this::bucketDisplayName).orElseThrow();
            requiredBucket(bucket);
            String original = root.getOriginalKey();
            boolean conflict = findNamespace(bucket, original) != null;
            TrashRestoreStrategy policy = strategy == null ? TrashRestoreStrategy.ASK : strategy;
            if (conflict && policy == TrashRestoreStrategy.ASK) {
                return new TrashRestoreResult(false, original);
            }

            List<StorageObjectEntity> rows = trashGroup(root);
            String target = conflict && policy == TrashRestoreStrategy.RENAME ? nextRestoreName(bucket, root, rows) : original;
            List<String> keys = rows.stream().map(row -> target + row.getOriginalKey().substring(original.length())).toList();
            keys.forEach(LocalEncryptedStorageProvider::validateKey);
            long now = System.currentTimeMillis();
            if (conflict && policy == TrashRestoreStrategy.OVERWRITE) {
                trashTarget(bucket, target, now, actor);
            }
            restoreMissingParents(bucket, keys, now);
            for (int i = 0; i < rows.size(); i++) {
                restoreRow(rows.get(i), keys.get(i), now);
            }
            objects.saveAllAndFlush(rows);
            return new TrashRestoreResult(true, target);
        });
    }

    @Override
    public boolean purgeTrash(String trashId) {
        return purgeTrashRows(() -> findTrashRow(trashId).map(this::trashGroup).orElseGet(List::of)) > 0;
    }

    @Override
    public long emptyTrash(String zoneName) {
        validateBucket(zoneName);
        return trashOperations().empty(zoneName, zone -> true);
    }

    @Override
    public void collectGarbage(Instant now, Predicate<String> activeUpload) {
        if (readOnly) {
            return;
        }
        long nowMillis = now.toEpochMilli();
        Objects.requireNonNull(activeUpload, "activeUpload");
        replayBlobGcIntents();
        try {
            int removed;
            do {
                removed = purgeTrashRows(() -> expiredTrashBatches(nowMillis));
            } while (removed >= GC_BATCH_SIZE);
        } catch (RuntimeException e) {
            log.warn("Could not collect expired trash metadata", e);
        }
        try {
            collectTrashStaging(nowMillis - STAGING_GRACE_MILLIS, activeUpload);
        } catch (RuntimeException e) {
            log.warn("Could not collect orphaned local upload staging", e);
        }
    }

    private List<StorageObjectEntity> expiredTrashBatches(long now) {
        List<StorageObjectEntity> seeds = objects.findExpiredTrashInScope(
                TRASHED, now, datasourceId, PageRequest.of(0, GC_BATCH_SIZE));
        List<StorageObjectEntity> rows = new ArrayList<>(seeds.size());
        Set<TrashBatch> included = new HashSet<>();
        for (StorageObjectEntity seed : seeds) {
            if (seed.getTrashBatchId() == null) {
                rows.add(seed);
            } else {
                // All members share their expiry. The page limits discovery, not deletion atomicity.
                TrashBatch batch = new TrashBatch(seed.getBucketName(), seed.getTrashBatchId());
                if (included.add(batch)) {
                    rows.addAll(trashBatchRows(batch));
                }
            }
        }
        return rows;
    }

    private List<StorageObjectEntity> trashBatchRows(TrashBatch batch) {
        return objects.findAllByBucketNameAndStatusAndTrashBatchId(batch.zoneName(), TRASHED, batch.id());
    }

    private List<StorageObjectEntity> trashRows(String zoneName) {
        return objects.findAllByBucketNameAndStatus(zoneName, TRASHED);
    }

    private Optional<StorageObjectEntity> findTrashRow(String trashId) {
        return trashId == null ? Optional.empty() : objects.findById(trashId)
                .filter(row -> TRASHED.equals(row.getStatus()) && findOwnedBucket(row.getBucketName()).isPresent());
    }

    private List<StorageObjectEntity> trashGroup(StorageObjectEntity root) {
        if (!Boolean.TRUE.equals(root.getFolder()) || root.getTrashBatchId() == null) {
            return List.of(root);
        }
        // The prefix alone can include independently deleted versions; only expand this deletion batch.
        return trashBatchRows(new TrashBatch(root.getBucketName(), root.getTrashBatchId())).stream()
                .filter(row -> row.getOriginalKey().startsWith(root.getOriginalKey())).toList();
    }

    private static TrashEntry trashEntry(StorageObjectEntity row, String zoneName) {
        return new TrashEntry(row.getId(), zoneName, row.getOriginalKey(), Boolean.TRUE.equals(row.getFolder()),
                orZero(row.getPlainSize()), orZero(row.getStoredSize()), row.getDeletedBy(),
                orZero(row.getDeletedAt()), orZero(row.getExpireAt()));
    }

    private static long orZero(Long value) {
        return value == null ? 0 : value;
    }

    private String nextRestoreName(String bucket, StorageObjectEntity root, List<StorageObjectEntity> rows) {
        String original = root.getOriginalKey();
        boolean folder = Boolean.TRUE.equals(root.getFolder());
        String parent = parentPrefix(original);
        String leaf = original.substring(parent.length(), original.length() - (folder ? 1 : 0));
        int dot = folder ? -1 : leaf.lastIndexOf('.');
        String ending = folder ? "/" : dot > 0 ? leaf.substring(dot) : "";
        String stem = dot > 0 ? leaf.substring(0, dot) : leaf;
        int longestChild = rows.stream().mapToInt(row -> row.getOriginalKey().length() - original.length()).max().orElse(0);
        for (int number = 2; ; number++) {
            String suffix = "_restored_" + number;
            int remaining = MAX_KEY_LENGTH - parent.length() - suffix.length() - ending.length() - longestChild;
            if (remaining < 0) {
                throw new StorageException("Local trash restore target is too long: " + original);
            }
            int stemEnd = Math.min(stem.length(), remaining);
            if (stemEnd > 0 && Character.isHighSurrogate(stem.charAt(stemEnd - 1))) {
                stemEnd--;
            }
            String candidate = parent + stem.substring(0, stemEnd) + suffix + ending;
            if (findNamespace(bucket, candidate) == null) {
                return candidate;
            }
        }
    }

    private void restoreMissingParents(String bucket, List<String> keys, long now) {
        Set<String> planned = new HashSet<>(keys);
        Set<String> checked = new HashSet<>();
        for (String key : keys) {
            List<String> parents = new ArrayList<>();
            for (String parent = parentPrefix(key); !parent.isEmpty() && checked.add(parent); parent = parentPrefix(parent)) {
                parents.add(parent);
            }
            for (int i = parents.size() - 1; i >= 0; i--) {
                String parent = parents.get(i);
                if (!planned.contains(parent) && findNamespace(bucket, parent) == null) {
                    createTrashRestoreParent(bucket, parent, now);
                }
            }
        }
    }

    private static void restoreRow(StorageObjectEntity row, String key, long now) {
        row.setObjectKey(key);
        row.setParentPrefix(parentPrefix(key));
        row.setStatus(ACTIVE);
        row.setOriginalKey(null);
        row.setTrashBatchId(null);
        row.setDeletedAt(null);
        row.setDeletedBy(null);
        row.setExpireAt(null);
        row.setUpdateTime(now);
    }

    public int purgeTrashRows(Supplier<List<StorageObjectEntity>> selection) {
        requireWritable();
        return locked(() -> {
            int count = transactions.execute(status -> {
                List<StorageObjectEntity> selected = selection.get();
                if (!selected.stream().map(StorageObjectEntity::getBucketName).distinct()
                        .allMatch(bucket -> findOwnedBucket(bucket).isPresent())) {
                    throw new IllegalArgumentException("回收站项目不属于当前存储源");
                }
                Set<LocalStorageFiles.BlobGcIntent> intents = new HashSet<>();
                for (StorageObjectEntity row : selected) {
                    if (row.getBlobId() != null) {
                        intents.add(new LocalStorageFiles.BlobGcIntent(row.getBlobId(),
                                Objects.equals(row.getEncryptionVersion(), ENCRYPTION_VERSION)));
                    }
                }
                // Persist before changing metadata: a crash after commit still leaves a retry,
                // and a rollback leaves references that prevent the pending intent deleting data.
                try {
                    files.markBlobGcIntents(intents);
                } catch (IOException e) {
                    throw new StorageException("Cannot prepare local blob garbage collection", e);
                }
                objects.deleteAll(selected);
                objects.flush();
                return selected.size();
            });
            collectPendingBlobs();
            return count;
        });
    }

    public void replayBlobGcIntents() {
        if (readOnly) {
            return;
        }
        locked(() -> {
            collectPendingBlobs();
            return null;
        });
    }

    private void collectPendingBlobs() {
        // This runs only after the deletion transaction returned successfully, under the same
        // root lock as copy/publish. REQUIRES_NEW also avoids any caller's old read snapshot.
        List<LocalStorageFiles.BlobGcIntent> candidates;
        try {
            candidates = files.readBlobGcIntents();
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read local blob GC intents: {}", e.getMessage());
            return;
        }
        for (LocalStorageFiles.BlobGcIntent candidate : candidates) {
            try {
                long references = transactions.execute(status -> objects.countByBlobId(candidate.id()));
                if (references == 0) {
                    files.deleteBlob(candidate.id(), candidate.encrypted());
                }
                files.clearBlobGcIntent(candidate);
            } catch (IOException | RuntimeException e) {
                // A post-commit failure must not turn a committed purge into an apparent failure.
                log.warn("Could not collect local blob {}; will retry: {}", candidate.id(), e.getMessage());
            }
        }
    }

    public void collectTrashStaging(long olderThan, Predicate<String> ownedUpload) {
        if (readOnly) {
            return;
        }
        files.collectStaging(olderThan, WRITING_STAGING);
        uploads.collectOrphans(olderThan, ownedUpload);
    }

    String datasourceId() {
        return datasourceId;
    }

    String storageBucketKey(String bucket) {
        if (datasourceId == null) {
            return bucket;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Neither input may contain NUL, so the pair's encoding is unambiguous.
            byte[] hash = digest.digest((datasourceId + '\0' + bucket).getBytes(StandardCharsets.UTF_8));
            return "scoped-" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    List<StorageBucketEntity> findScopedBuckets() {
        return buckets.findAllByDatasourceId(datasourceId).stream().filter(this::owns).toList();
    }

    Optional<StorageBucketEntity> findOwnedBucket(String storageBucketKey) {
        return buckets.findById(storageBucketKey)
                .filter(bucket -> storageBucketKey.equals(bucket.getBucketName()) && owns(bucket));
    }

    String bucketDisplayName(StorageBucketEntity bucket) {
        return datasourceId == null ? bucket.getBucketName() : bucket.getPhysicalName();
    }

    private boolean owns(StorageBucketEntity bucket) {
        return Objects.equals(datasourceId, bucket.getDatasourceId())
                && (datasourceId == null || (bucket.getPhysicalName() != null
                && storageBucketKey(bucket.getPhysicalName()).equals(bucket.getBucketName())));
    }

    private Optional<StorageBucketEntity> activeBucket(String bucket) {
        return buckets.findByBucketNameAndStatus(storageBucketKey(bucket), ACTIVE)
                .filter(found -> owns(found) && bucket.equals(bucketDisplayName(found)));
    }

    StorageBucketEntity requiredBucket(String bucket) {
        return activeBucket(bucket)
                .orElseThrow(() -> new StorageException("Storage bucket does not exist: " + bucket));
    }

    private Optional<StorageObjectEntity> activeObject(String bucket, String objectName) {
        return objects.findByBucketNameAndObjectKeyAndStatus(storageBucketKey(bucket), objectName, ACTIVE);
    }

    private List<StorageObjectEntity> prefixRows(String bucket, String prefix) {
        return objects.findAllByBucketNameAndStatusAndObjectKeyPrefix(storageBucketKey(bucket), ACTIVE, prefix);
    }

    private Namespace namespace(String bucket, String key) {
        Namespace namespace = findNamespace(bucket, key);
        if (namespace == null) {
            throw missing(key);
        }
        return namespace;
    }

    private Namespace findNamespace(String bucket, String key) {
        if (!isFolderKey(key)) {
            return activeObject(bucket, key).map(row -> new Namespace(key, List.of(row))).orElse(null);
        }
        List<StorageObjectEntity> rows = prefixRows(bucket, key);
        return rows.isEmpty() ? null : new Namespace(key, rows);
    }

    private <T> T locked(Supplier<T> action) {
        synchronized (namespaceLock) {
            try {
                return action.get();
            } catch (DataAccessException | TransactionException e) {
                throw new StorageException("Local namespace database operation failed", e);
            }
        }
    }

    private <T> T mutate(Supplier<T> action) {
        requireWritable();
        return locked(() -> transactions.execute(status -> action.get()));
    }

    private void requireWritable() {
        if (readOnly) {
            throw new StorageException("Local storage datasource is read-only");
        }
    }

    private static StorageObjectNotFoundException missing(String key) {
        return new StorageObjectNotFoundException("Local storage object does not exist: " + key);
    }

    static void validateTarget(String bucket, String key) {
        validateBucket(bucket);
        validateKey(key);
    }

    private static String requireDatasourceId(String datasourceId) {
        if (datasourceId == null || datasourceId.isBlank() || datasourceId.length() > 64
                || datasourceId.indexOf('\0') >= 0) {
            throw new StorageException("Invalid local storage datasource id");
        }
        return datasourceId;
    }

    private static void validateBucket(String bucket) {
        if (bucket == null || bucket.isBlank() || bucket.length() > 128 || bucket.indexOf('\0') >= 0) {
            throw new StorageException("Invalid local storage bucket name");
        }
    }

    private static void validateKey(String key) {
        if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH || key.indexOf('\0') >= 0 || key.startsWith(TRASH_PREFIX)
                || key.equals("__trash__")) {
            throw new StorageRequestException("Invalid or reserved local storage object key");
        }
    }

    private static boolean isFolderKey(String key) {
        return key.endsWith("/");
    }

    private static String parentPrefix(String key) {
        int last = key.lastIndexOf('/', key.length() - (isFolderKey(key) ? 2 : 1));
        return key.substring(0, last + 1);
    }

    private static LocalDateTime dateTime(Long millis) {
        return millis == null ? null : LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }

    static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    record Blob(String id, long plainSize, long storedSize, String sha256, MasterKeyRing.WrappedDek wrapped) {
    }

    @FunctionalInterface
    interface BlobWriter {
        Blob write(FileChannel output, Path staged, String blobId) throws IOException;
    }

    private record TrashBatch(String zoneName, String id) {
    }

    private record Namespace(String key, List<StorageObjectEntity> rows) {
    }
}
