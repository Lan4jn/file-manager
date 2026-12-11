package com.lan4jn.file.storage;

import java.io.InputStream;
import java.util.Comparator;
import java.util.List;

/** Storage operations used by the application, independent of the backend SDK. */
public interface ObjectStorageProvider {

    String providerType();

    List<StorageBucketInfo> listBuckets();

    boolean bucketExists(String bucket);

    void createBucket(String bucket);

    void deleteBucket(String bucket);

    /** Writes a stream of known size. The caller owns the stream. */
    void putObject(String bucket, String objectName, InputStream stream, long size, String contentType);

    /** A null offset or length leaves that part of the range unspecified. The caller closes the stream. */
    InputStream getObject(String bucket, String objectName, Long offset, Long length);

    StorageObjectStat statObject(String bucket, String objectName);

    boolean objectExists(String bucket, String objectName);

    List<StorageObjectSummary> listObjects(String bucket, String prefix, boolean recursive);

    void copyObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName);

    void deleteObject(String bucket, String objectName);

    /** Object stores use a trailing slash for directories; filesystem providers may also accept an alias. */
    default boolean isDirectory(String bucket, String objectName) {
        return objectName.endsWith("/");
    }

    /** Removes a directory after the caller has copied its sorted recursive listing. */
    default void deleteDirectoryIfUnchanged(String bucket, String prefix, List<StorageObjectSummary> expected) {
        List<StorageObjectSummary> current = listObjects(bucket, prefix, true).stream()
                .filter(item -> item.objectName().startsWith(prefix))
                .sorted(Comparator.comparing(StorageObjectSummary::objectName))
                .toList();
        if (!current.equals(expected)) {
            throw new StorageException("源目录在移动时发生变化，未删除: " + prefix);
        }
        deleteObject(bucket, prefix);
    }

    default boolean supportsAtomicNamespaceOps() {
        return false;
    }

    default boolean supportsAtomicNamespaceOps(String zoneId) {
        return supportsAtomicNamespaceOps();
    }

    default boolean supportsTrash() {
        return false;
    }

    default boolean supportsTrash(String zoneId) {
        return supportsTrash();
    }

    default boolean supportsPresignedUrl() {
        return false;
    }

    default boolean supportsPresignedUrl(String zoneId) {
        return supportsPresignedUrl();
    }

    default void renameObject(String bucket, String sourceObjectName, String targetObjectName) {
        throw new UnsupportedOperationException("Atomic rename is not supported by " + providerType());
    }

    default void moveObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        throw new UnsupportedOperationException("Atomic move is not supported by " + providerType());
    }

    String getPresignedDownloadUrl(String bucket, String objectName, String fileName, int expirySeconds);

    String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds);

    default String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds, long maxSize) {
        return getPresignedUploadUrl(bucket, objectName, expirySeconds);
    }

    String createMultipartUpload(String bucket, String objectName, String contentType, long totalSize, long partSize);

    String uploadPart(String bucket, String objectName, String uploadId, int partNumber,
                      InputStream bodyStream, long contentLength);

    List<StorageMultipartPart> listParts(String bucket, String objectName, String uploadId);

    String completeMultipartUpload(String bucket, String objectName, String uploadId, List<StorageMultipartPart> parts);

    void abortMultipartUpload(String bucket, String objectName, String uploadId);

    StorageHealth healthCheck();
}
