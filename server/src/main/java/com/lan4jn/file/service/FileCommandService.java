package com.lan4jn.file.service;

import com.lan4jn.file.dto.UploadResponse;
import com.lan4jn.file.storage.MinioStorageProvider;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

@Service
final class FileCommandService {

    private static final Logger log = LoggerFactory.getLogger(FileCommandService.class);
    private static final int UPLOAD_CONFIRM_MAX_ATTEMPTS = 10;
    private static final long UPLOAD_CONFIRM_RETRY_INTERVAL_MS = 500L;

    private final ObjectStorageProvider storageProvider;
    private final FileDomainSupport support;

    @Autowired
    FileCommandService(ObjectStorageProvider storageProvider, FileDomainSupport support) {
        this.storageProvider = storageProvider;
        this.support = support;
    }

    FileCommandService(MinioClient minioClient, FileDomainSupport support) {
        this(MinioStorageProvider.wrap(minioClient), support);
    }

    boolean supportsAtomicNamespaceOps(String zoneId) {
        return storageProvider instanceof ZoneRoutingStorageProvider router
                ? router.supportsAtomicNamespaceOps(zoneId) : storageProvider.supportsAtomicNamespaceOps();
    }

    UploadResponse uploadFile(MultipartFile file, String folder, String bucket, String defaultBucket, String publicUrl) {
        return uploadFile(file, folder, bucket, defaultBucket, publicUrl, null, null);
    }

    UploadResponse uploadFile(MultipartFile file,
                              String folder,
                              String bucket,
                              String defaultBucket,
                              String publicUrl,
                              String targetFileName,
                              String uploadTraceId) {
        long startedAt = System.currentTimeMillis();
        try {
            String requestedFileName = normalizeText(targetFileName) != null
                    ? normalizeText(targetFileName)
                    : file.getOriginalFilename();
            log.info("Application upload preparing, traceId: {}, originalFileName: {}, requestedFileName: {}, size: {}, contentType: {}, folder: {}, bucket: {}",
                    uploadTraceId, file.getOriginalFilename(), requestedFileName, file.getSize(), file.getContentType(), folder, bucket);
            FileDomainSupport.PreparedUpload preparedUpload =
                    support.prepareUpload(requestedFileName, file.getSize(), folder, bucket, defaultBucket);
            log.info("Application upload prepared, traceId: {}, resolvedBucket: {}, objectName: {}, fileName: {}",
                    uploadTraceId, preparedUpload.getBucket(), preparedUpload.getObjectName(), preparedUpload.getFileName());
            long putStartedAt = System.currentTimeMillis();
            try (InputStream stream = file.getInputStream()) {
                storageProvider.putObject(preparedUpload.getBucket(), preparedUpload.getObjectName(),
                        stream, file.getSize(), file.getContentType());
            }
            log.info("Application upload putObject completed, traceId: {}, bucket: {}, objectName: {}, elapsedMs: {}",
                    uploadTraceId, preparedUpload.getBucket(), preparedUpload.getObjectName(), System.currentTimeMillis() - putStartedAt);

            StorageObjectStat stat = statUploadedObjectWithRetry(
                    preparedUpload.getBucket(), preparedUpload.getObjectName(), uploadTraceId, false, false, null, null);
            if (stat != null) {
                log.info("Application upload confirmed, traceId: {}, bucket: {}, objectName: {}, statSize: {}, statContentType: {}, totalElapsedMs: {}",
                        uploadTraceId, preparedUpload.getBucket(), preparedUpload.getObjectName(), stat.size(), stat.contentType(), System.currentTimeMillis() - startedAt);
            } else {
                log.warn("Application upload returned success without statObject confirmation, traceId: {}, bucket: {}, objectName: {}, totalElapsedMs: {}",
                        uploadTraceId, preparedUpload.getBucket(), preparedUpload.getObjectName(), System.currentTimeMillis() - startedAt);
            }
            return support.buildUploadResponse(
                    preparedUpload.getObjectName(),
                    preparedUpload.getFileName(),
                    file.getSize(),
                    file.getContentType(),
                    preparedUpload.getBucket(),
                    publicUrl,
                    stat);
        } catch (Exception e) {
            log.error("Application upload failed, traceId: {}, originalFileName: {}, targetFileName: {}, folder: {}, bucket: {}, elapsedMs: {}, message: {}",
                    uploadTraceId, file.getOriginalFilename(), targetFileName, folder, bucket, System.currentTimeMillis() - startedAt, e.getMessage(), e);
            if (e instanceof RuntimeException runtimeException && !(e instanceof StorageException)) {
                throw runtimeException;
            }
            throw new RuntimeException("文件上传失败: " + e.getMessage(), e);
        }
    }

    FileDomainSupport.PreparedUpload prepareDirectUpload(String originalFilename,
                                                         Long size,
                                                         String folder,
                                                         String bucket,
                                                         String defaultBucket) {
        return support.prepareUpload(originalFilename, size, folder, bucket, defaultBucket);
    }

    UploadResponse completeDirectUpload(String bucket,
                                        String objectName,
                                        String fileName,
                                        String contentType,
                                        Long expectedSize,
                                        String publicUrl) {
        return completeDirectUpload(bucket, objectName, fileName, contentType, expectedSize, publicUrl, null);
    }

    UploadResponse completeDirectUpload(String bucket,
                                        String objectName,
                                        String fileName,
                                        String contentType,
                                        Long expectedSize,
                                        String publicUrl,
                                        String uploadTraceId) {
        return confirmUpload(bucket, objectName, fileName, contentType, expectedSize, publicUrl, uploadTraceId, true, null);
    }

    UploadResponse confirmIssuedDirectUpload(TransferSessionService.UploadTicket ticket, String publicUrl, String traceId) {
        return confirmUpload(ticket.getBucket(), ticket.getObjectName(), ticket.getFileName(), ticket.getContentType(),
                ticket.getSize(), publicUrl, traceId, true, ticket);
    }

    UploadResponse confirmCompletedMultipartUpload(String bucket, String objectName, String fileName,
                                                   String contentType, Long expectedSize, String publicUrl,
                                                   String uploadTraceId) {
        return confirmUpload(bucket, objectName, fileName, contentType, expectedSize, publicUrl, uploadTraceId, false, null);
    }

    private UploadResponse confirmUpload(String bucket, String objectName, String fileName, String contentType,
                                         Long expectedSize, String publicUrl, String uploadTraceId,
                                         boolean recordDirectUpload, TransferSessionService.UploadTicket ticket) {
        long startedAt = System.currentTimeMillis();
        try {
            log.info("Direct upload confirmation started, traceId: {}, bucket: {}, objectName: {}, fileName: {}, expectedSize: {}, contentType: {}",
                    uploadTraceId, bucket, objectName, fileName, expectedSize, contentType);
            StorageObjectStat stat = statUploadedObjectWithRetry(bucket, objectName, uploadTraceId, true,
                    recordDirectUpload, expectedSize, ticket);
            if (expectedSize != null && expectedSize >= 0 && stat.size() != expectedSize) {
                log.error("Direct upload size mismatch, traceId: {}, bucket: {}, objectName: {}, expectedSize: {}, actualSize: {}",
                        uploadTraceId, bucket, objectName, expectedSize, stat.size());
                throw new RuntimeException("上传文件大小校验失败");
            }
            String resolvedContentType = stat.contentType() == null || stat.contentType().isBlank()
                    ? contentType
                    : stat.contentType();
            UploadResponse response = support.buildUploadResponse(
                    objectName,
                    fileName,
                    stat.size(),
                    resolvedContentType,
                    bucket,
                    publicUrl,
                    stat
            );
            log.info("Direct upload confirmation completed, traceId: {}, bucket: {}, objectName: {}, statSize: {}, statContentType: {}, elapsedMs: {}",
                    uploadTraceId, bucket, objectName, stat.size(), stat.contentType(), System.currentTimeMillis() - startedAt);
            return response;
        } catch (RuntimeException e) {
            log.error("Direct upload confirmation failed, traceId: {}, bucket: {}, objectName: {}, fileName: {}, expectedSize: {}, elapsedMs: {}, message: {}",
                    uploadTraceId, bucket, objectName, fileName, expectedSize, System.currentTimeMillis() - startedAt, e.getMessage(), e);
            if (e instanceof StorageException) {
                throw new RuntimeException("确认上传失败: " + e.getMessage(), e);
            }
            throw e;
        }
    }

    private StorageObjectStat statUploadedObjectWithRetry(String bucket,
                                                       String objectName,
                                                       String uploadTraceId,
                                                       boolean failWhenUnavailable, boolean recordDirectUpload,
                                                        Long expectedSize, TransferSessionService.UploadTicket ticket) {
        RuntimeException lastException = null;
        for (int attempt = 1; attempt <= UPLOAD_CONFIRM_MAX_ATTEMPTS; attempt++) {
            try {
                StorageObjectStat stat;
                if (storageProvider instanceof ZoneRoutingStorageProvider router) {
                    stat = ticket != null ? router.confirmIssuedPrimaryUpload(ticket)
                            : recordDirectUpload ? router.confirmPrimaryUpload(bucket, objectName, expectedSize)
                            : router.statPrimaryObject(bucket, objectName);
                } else {
                    stat = storageProvider.statObject(bucket, objectName);
                }
                if (attempt > 1) {
                    log.info("Uploaded object visible after retry, traceId: {}, bucket: {}, objectName: {}, attempt: {}, statSize: {}, statContentType: {}",
                            uploadTraceId, bucket, objectName, attempt, stat.size(), stat.contentType());
                }
                return stat;
            } catch (RuntimeException e) {
                lastException = e;
                if (!isObjectTemporarilyInvisible(e) || attempt >= UPLOAD_CONFIRM_MAX_ATTEMPTS) {
                    if (failWhenUnavailable) {
                        log.error("Uploaded object statObject failed, traceId: {}, bucket: {}, objectName: {}, attempt: {}, retryable: {}, message: {}",
                                uploadTraceId, bucket, objectName, attempt, isObjectTemporarilyInvisible(e), e.getMessage(), e);
                        throw e;
                    }
                    log.warn("Uploaded object statObject confirmation skipped after failure, traceId: {}, bucket: {}, objectName: {}, attempt: {}, retryable: {}, message: {}",
                            uploadTraceId, bucket, objectName, attempt, isObjectTemporarilyInvisible(e), e.getMessage(), e);
                    return null;
                }
                log.warn("Uploaded object not visible yet, retrying statObject, traceId: {}, bucket: {}, objectName: {}, attempt: {}/{}, message: {}",
                        uploadTraceId, bucket, objectName, attempt, UPLOAD_CONFIRM_MAX_ATTEMPTS, e.getMessage());
                sleepBeforeDirectUploadConfirmRetry();
            }
        }
        throw lastException;
    }

    private String normalizeText(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private void sleepBeforeDirectUploadConfirmRetry() {
        try {
            Thread.sleep(UPLOAD_CONFIRM_RETRY_INTERVAL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("确认上传被中断", e);
        }
    }

    private boolean isObjectTemporarilyInvisible(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof StorageObjectNotFoundException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase();
                if (normalized.contains("object does not exist")
                        || normalized.contains("nosuchkey")
                        || normalized.contains("not found")
                        || normalized.contains("key does not exist")
                        || normalized.contains("对象不存在")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    void deleteFile(String objectName, String bucket, String defaultBucket) {
        deleteFiles(List.of(objectName), bucket, defaultBucket);
    }

    void deleteFiles(List<String> objectNames, String bucket, String defaultBucket) {
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        try {
            if (supportsAtomicNamespaceOps(resolvedBucket)) {
                for (String objectName : new LinkedHashSet<>(objectNames)) {
                    storageProvider.deleteObject(resolvedBucket, objectName);
                }
                log.info("Files deleted: {}", objectNames);
                return;
            }
            List<String> actualObjects = resolveDeleteTargets(objectNames, resolvedBucket);
            String rollbackPrefix = ".rollback/" + UUID.randomUUID() + "/";
            try {
                backupObjects(actualObjects, resolvedBucket, rollbackPrefix);
            } catch (Exception e) {
                cleanupRollbackObjects(actualObjects, resolvedBucket, rollbackPrefix);
                throw e;
            }
            try {
                for (String actualObject : actualObjects) {
                    storageProvider.deleteObject(resolvedBucket, actualObject);
                }
            } catch (Exception e) {
                restoreObjects(actualObjects, resolvedBucket, rollbackPrefix);
                throw e;
            } finally {
                cleanupRollbackObjects(actualObjects, resolvedBucket, rollbackPrefix);
            }
            log.info("Files deleted: {}", actualObjects);
        } catch (Exception e) {
            log.error("Failed to delete files: {}", objectNames, e);
            throw new RuntimeException(
                    objectNames.size() > 1 ? "批量删除失败: " + e.getMessage() : "文件删除失败: " + e.getMessage(), e);
        }
    }

    void createFolder(String folderPath, String bucket, String defaultBucket, boolean createTestFile) {
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        String normalizedPath = folderPath.endsWith("/") ? folderPath : folderPath + "/";
        try {
            support.createFolderMarker(normalizedPath, resolvedBucket);
            if (createTestFile) {
                try {
                    support.createTestFile(normalizedPath, resolvedBucket);
                } catch (Exception e) {
                    support.deleteObjectQuietly(normalizedPath + "test.txt", resolvedBucket);
                    support.deleteObjectQuietly(normalizedPath, resolvedBucket);
                    throw e;
                }
            }
            log.info("Folder created: {}", normalizedPath);
        } catch (Exception e) {
            log.error("Failed to create folder: {}", folderPath, e);
            throw new RuntimeException("创建文件夹失败: " + e.getMessage(), e);
        }
    }

    void copyFile(String sourceObjectName, String destObjectName,
                  String sourceBucket, String destBucket, String defaultBucket) {
        String resolvedSourceBucket = support.resolveBucket(sourceBucket, defaultBucket);
        String resolvedDestBucket = support.resolveBucket(destBucket, defaultBucket);
        try {
            storageProvider.copyObject(resolvedSourceBucket, sourceObjectName, resolvedDestBucket, destObjectName);
            log.info("File copied from {}/{} to {}/{}",
                    resolvedSourceBucket, sourceObjectName, resolvedDestBucket, destObjectName);
        } catch (Exception e) {
            log.error("Failed to copy file", e);
            throw new RuntimeException("文件复制失败: " + e.getMessage(), e);
        }
    }

    void moveFile(String sourceObjectName, String destObjectName,
                  String sourceBucket, String destBucket, String defaultBucket) {
        String resolvedDestBucket = support.resolveBucket(destBucket, defaultBucket);
        String resolvedSourceBucket = support.resolveBucket(sourceBucket, defaultBucket);
        if (storageProvider instanceof ZoneRoutingStorageProvider || supportsAtomicNamespaceOps(resolvedDestBucket)) {
            try {
                storageProvider.moveObject(resolvedSourceBucket, sourceObjectName, resolvedDestBucket, destObjectName);
                log.info("File moved from {}/{} to {}/{}",
                        resolvedSourceBucket, sourceObjectName, resolvedDestBucket, destObjectName);
            } catch (RuntimeException e) {
                throw new RuntimeException("移动失败: " + e.getMessage(), e);
            }
            return;
        }
        copyFile(sourceObjectName, destObjectName, sourceBucket, destBucket, defaultBucket);
        try {
            deleteFile(sourceObjectName, sourceBucket, defaultBucket);
            log.info("File moved from {}/{} to {}/{}", sourceBucket, sourceObjectName, destBucket, destObjectName);
        } catch (RuntimeException e) {
            try {
                storageProvider.deleteObject(resolvedDestBucket, destObjectName);
            } catch (Exception rollbackError) {
                log.error("Failed to rollback moved target {}/{}", resolvedDestBucket, destObjectName, rollbackError);
            }
            throw new RuntimeException("移动失败: " + e.getMessage(), e);
        }
    }

    String rename(String sourceObjectName,
                  String targetName,
                  String bucket,
                  String defaultBucket,
                  String conflictPolicy) {
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        String normalizedSource = normalizeRequiredText(sourceObjectName, "sourcePath不能为空");
        String normalizedTargetName = normalizeTargetName(targetName);
        boolean isFolder = normalizedSource.endsWith("/");
        boolean atomic = supportsAtomicNamespaceOps(resolvedBucket);
        String targetPath = buildRenameTargetPath(normalizedSource, normalizedTargetName, isFolder, resolvedBucket,
                conflictPolicy, atomic);
        if (atomic || storageProvider instanceof ZoneRoutingStorageProvider) {
            try {
                storageProvider.renameObject(resolvedBucket, normalizedSource, targetPath);
            } catch (RuntimeException e) {
                if (isFolder && e instanceof StorageObjectNotFoundException) {
                    throw new IllegalArgumentException("源目录不存在", e);
                }
                throw new RuntimeException("重命名失败: " + e.getMessage(), e);
            }
        } else if (isFolder) {
            renameFolder(normalizedSource, targetPath, resolvedBucket);
        } else {
            renameFile(normalizedSource, targetPath, resolvedBucket);
        }
        return targetPath;
    }

    private void renameFile(String sourceObjectName, String targetPath, String bucket) {
        try {
            storageProvider.copyObject(bucket, sourceObjectName, bucket, targetPath);
            storageProvider.deleteObject(bucket, sourceObjectName);
        } catch (Exception e) {
            throw new RuntimeException("重命名失败: " + e.getMessage(), e);
        }
    }

    private String normalizeRequiredText(String value, String message) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private String normalizeTargetName(String targetName) {
        String normalized = normalizeRequiredText(targetName, "targetName不能为空");
        if (normalized.contains("/") || normalized.contains("\\")) {
            throw new IllegalArgumentException("名称不合法，不能包含路径分隔符");
        }
        return normalized;
    }

    private void renameFolder(String sourcePrefix, String targetPrefix, String bucket) {
        try {
            List<String> sources = resolveDeleteTargets(List.of(sourcePrefix), bucket);
            if (sources.isEmpty()) {
                throw new IllegalArgumentException("源目录不存在");
            }
            for (String source : sources) {
                String suffix = source.substring(sourcePrefix.length());
                String target = targetPrefix + suffix;
                storageProvider.copyObject(bucket, source, bucket, target);
            }
            for (String source : sources) {
                storageProvider.deleteObject(bucket, source);
            }
        } catch (StorageException e) {
            throw new RuntimeException("重命名失败: " + e.getMessage(), e);
        }
    }

    private String buildRenameTargetPath(String sourceObjectName,
                                         String targetName,
                                         boolean isFolder,
                                         String bucket,
                                         String conflictPolicy,
                                         boolean atomic) {
        int lastSlash = sourceObjectName.endsWith("/")
                ? sourceObjectName.substring(0, sourceObjectName.length() - 1).lastIndexOf('/')
                : sourceObjectName.lastIndexOf('/');
        String parent = lastSlash >= 0 ? sourceObjectName.substring(0, lastSlash + 1) : "";
        String targetPath = parent + targetName + (isFolder ? "/" : "");
        if (sourceObjectName.equals(targetPath)) {
            return targetPath;
        }
        if (!support.objectExists(bucket, targetPath)) {
            return targetPath;
        }
        if ("ASK".equalsIgnoreCase(String.valueOf(conflictPolicy))) {
            throw new IllegalStateException("目标名称已存在");
        }
        if ("RENAME".equalsIgnoreCase(String.valueOf(conflictPolicy))) {
            int counter = 2;
            String extension = isFolder ? "" : resolveExtension(targetName);
            String baseName = targetName;
            if (!isFolder && !extension.isEmpty()) {
                baseName = targetName.substring(0, targetName.length() - extension.length() - 1);
            }
            while (counter < 1000) {
                String candidateName = !isFolder && !extension.isEmpty()
                        ? baseName + "_" + counter + "." + extension
                        : baseName + "_" + counter;
                String candidatePath = parent + candidateName + (isFolder ? "/" : "");
                if (!support.objectExists(bucket, candidatePath)) {
                    return candidatePath;
                }
                counter++;
            }
        }
        // The atomic SPI rejects existing targets; pre-deleting one would break atomicity.
        if (!atomic) {
            deleteFile(targetPath, bucket, bucket);
        }
        return targetPath;
    }

    private String resolveExtension(String targetName) {
        int dotIndex = targetName.lastIndexOf('.');
        if (dotIndex <= 0 || dotIndex >= targetName.length() - 1) {
            return "";
        }
        return targetName.substring(dotIndex + 1);
    }

    private List<String> resolveDeleteTargets(List<String> objectNames, String bucket) {
        LinkedHashSet<String> targets = new LinkedHashSet<>();
        for (String objectName : objectNames) {
            if (objectName.endsWith("/")) {
                for (StorageObjectSummary entry : storageProvider.listObjects(bucket, objectName, true)) {
                    if (!entry.dir()) {
                        targets.add(entry.objectName());
                    }
                }
                if (support.objectExists(bucket, objectName)) {
                    targets.add(objectName);
                }
            } else {
                targets.add(objectName);
            }
        }
        return new ArrayList<>(targets);
    }

    private void backupObjects(List<String> objectNames, String bucket, String rollbackPrefix) throws Exception {
        for (String objectName : objectNames) {
            storageProvider.copyObject(bucket, objectName, bucket, rollbackPrefix + objectName);
        }
    }

    private void restoreObjects(List<String> objectNames, String bucket, String rollbackPrefix) {
        for (String objectName : objectNames) {
            try {
                storageProvider.copyObject(bucket, rollbackPrefix + objectName, bucket, objectName);
            } catch (Exception restoreError) {
                log.error("Failed to restore object {} from rollback backup", objectName, restoreError);
            }
        }
    }

    private void cleanupRollbackObjects(List<String> objectNames, String bucket, String rollbackPrefix) {
        for (String objectName : objectNames) {
            try {
                storageProvider.deleteObject(bucket, rollbackPrefix + objectName);
            } catch (Exception cleanupError) {
                log.warn("Failed to cleanup rollback object {}", rollbackPrefix + objectName, cleanupError);
            }
        }
    }
}
