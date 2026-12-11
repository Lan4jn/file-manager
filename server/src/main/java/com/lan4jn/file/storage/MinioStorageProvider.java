package com.lan4jn.file.storage;

import cn.hutool.core.util.StrUtil;
import com.lan4jn.file.config.MinioMultipartClient;
import io.minio.BucketExistsArgs;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveBucketArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.InvalidResponseException;
import io.minio.http.Method;
import io.minio.messages.Item;
import io.minio.messages.Part;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.web.util.UriUtils;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class MinioStorageProvider implements ObjectStorageProvider {

    private static final Logger LOG = LogManager.getLogger(MinioStorageProvider.class);
    private static final String PROVIDER_TYPE = "minio";

    private final MinioClient minioClient;
    private final MinioMultipartClient multipartClient;

    public MinioStorageProvider(MinioClient minioClient, MinioMultipartClient multipartClient) {
        this.minioClient = minioClient;
        this.multipartClient = multipartClient;
    }

    public static MinioStorageProvider wrap(MinioClient minioClient) {
        return new MinioStorageProvider(minioClient, null);
    }

    @Override
    public String providerType() {
        return PROVIDER_TYPE;
    }

    @Override
    public List<StorageBucketInfo> listBuckets() {
        return execute("list buckets", () -> client().listBuckets().stream()
                .map(bucket -> new StorageBucketInfo(bucket.name(), localDateTime(bucket.creationDate())))
                .toList());
    }

    @Override
    public boolean bucketExists(String bucket) {
        return execute("check bucket", () -> client().bucketExists(BucketExistsArgs.builder().bucket(bucket).build()));
    }

    @Override
    public void createBucket(String bucket) {
        execute("create bucket", () -> {
            client().makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            return null;
        });
    }

    @Override
    public void deleteBucket(String bucket) {
        execute("delete bucket", () -> {
            client().removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
            return null;
        });
    }

    @Override
    public void putObject(String bucket, String objectName, InputStream stream, long size, String contentType) {
        execute("put object", () -> {
            PutObjectArgs.Builder args = PutObjectArgs.builder().bucket(bucket).object(objectName).stream(stream, size, -1);
            if (contentType != null) {
                args.contentType(contentType);
            }
            return client().putObject(args.build());
        });
    }

    @Override
    public InputStream getObject(String bucket, String objectName, Long offset, Long length) {
        return execute("get object", () -> {
            GetObjectArgs.Builder args = GetObjectArgs.builder().bucket(bucket).object(objectName);
            if (offset != null) {
                args.offset(offset);
            }
            if (length != null) {
                args.length(length);
            }
            return client().getObject(args.build());
        });
    }

    @Override
    public StorageObjectStat statObject(String bucket, String objectName) {
        return execute("stat object", () -> {
            StatObjectResponse response = stat(bucket, objectName);
            return new StorageObjectStat(objectName, response.size(), response.contentType(), response.etag(),
                    localDateTime(response.lastModified()), null);
        });
    }

    @Override
    public boolean objectExists(String bucket, String objectName) {
        try {
            execute("stat object", () -> stat(bucket, objectName));
            return true;
        } catch (StorageObjectNotFoundException e) {
            return false;
        }
    }

    @Override
    public List<StorageObjectSummary> listObjects(String bucket, String prefix, boolean recursive) {
        return execute("list objects", () -> {
            Iterable<Result<Item>> results = client().listObjects(ListObjectsArgs.builder()
                    .bucket(bucket).prefix(prefix).recursive(recursive).build());
            List<StorageObjectSummary> objects = new ArrayList<>();
            for (Result<Item> result : results) {
                Item item = result.get();
                objects.add(new StorageObjectSummary(item.objectName(), item.size(), item.isDir(),
                        lastModified(item), item.etag()));
            }
            return objects;
        });
    }

    @Override
    public void copyObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        execute("copy object", () -> client().copyObject(CopyObjectArgs.builder()
                .source(CopySource.builder().bucket(sourceBucket).object(sourceObjectName).build())
                .bucket(destBucket).object(destObjectName).build()));
    }

    @Override
    public void deleteObject(String bucket, String objectName) {
        execute("delete object", () -> {
            client().removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectName).build());
            return null;
        });
    }

    @Override
    public boolean supportsPresignedUrl() {
        return true;
    }

    @Override
    public String getPresignedDownloadUrl(String bucket, String objectName, String fileName, int expirySeconds) {
        return execute("presign download", () -> {
            Map<String, String> queryParams = StrUtil.isNotBlank(fileName)
                    ? Map.of("response-content-disposition",
                            "attachment; filename*=UTF-8''" + UriUtils.encode(fileName, StandardCharsets.UTF_8))
                    : Map.of();
            return client().getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder().method(Method.GET)
                    .bucket(bucket).object(objectName).expiry(expirySeconds).extraQueryParams(queryParams).build());
        });
    }

    @Override
    public String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds) {
        return execute("presign upload", () -> client().getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                .method(Method.PUT).bucket(bucket).object(objectName).expiry(expirySeconds).build()));
    }

    @Override
    public String createMultipartUpload(String bucket, String objectName, String contentType, long totalSize,
                                        long partSize) {
        // MinIO initiates the upload without size metadata; each part supplies its own length.
        return execute("create multipart upload", () -> multipart().createMultipartUpload(bucket, objectName, contentType));
    }

    @Override
    public String uploadPart(String bucket, String objectName, String uploadId, int partNumber,
                             InputStream bodyStream, long contentLength) {
        return execute("upload part", () -> multipart()
                .uploadPartStream(bucket, objectName, uploadId, partNumber, bodyStream, contentLength));
    }

    @Override
    public List<StorageMultipartPart> listParts(String bucket, String objectName, String uploadId) {
        return execute("list multipart upload parts", () -> multipart().listParts(bucket, objectName, uploadId).stream()
                .map(part -> new StorageMultipartPart(part.partNumber(), part.etag(), part.partSize()))
                .toList());
    }

    @Override
    public String completeMultipartUpload(String bucket, String objectName, String uploadId,
                                          List<StorageMultipartPart> parts) {
        return execute("complete multipart upload", () -> multipart().completeMultipartUpload(bucket, objectName,
                uploadId, parts.stream().map(part -> new Part(part.partNumber(), part.etag())).toList()));
    }

    @Override
    public void abortMultipartUpload(String bucket, String objectName, String uploadId) {
        execute("abort multipart upload", () -> {
            multipart().abortMultipartUpload(bucket, objectName, uploadId);
            return null;
        });
    }

    @Override
    public StorageHealth healthCheck() {
        try {
            execute("list buckets", () -> client().listBuckets());
            return new StorageHealth(providerType(), true, false, "OK", null, null);
        } catch (StorageException e) {
            LOG.warn("Storage health check failed for {} ({})", providerType(), e.getClass().getSimpleName());
            return new StorageHealth(providerType(), false, false, "MinIO storage is unavailable", null, null);
        }
    }

    private MinioClient client() {
        if (minioClient == null) {
            throw new StorageException("MinIO client is not configured");
        }
        return minioClient;
    }

    private MinioMultipartClient multipart() {
        if (multipartClient == null) {
            throw new StorageException("MinIO multipart client is not configured");
        }
        return multipartClient;
    }

    private StatObjectResponse stat(String bucket, String objectName) throws Exception {
        return client().statObject(StatObjectArgs.builder().bucket(bucket).object(objectName).build());
    }

    private static LocalDateTime lastModified(Item item) {
        if (item.isDir()) {
            return null;
        }
        try {
            return localDateTime(item.lastModified());
        } catch (RuntimeException e) {
            // MinIO's Item.lastModified() dereferences a nullable SDK date.
            return null;
        }
    }

    private static LocalDateTime localDateTime(ZonedDateTime date) {
        return date == null ? null : LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }

    private static <T> T execute(String action, StorageCall<T> call) {
        try {
            return call.run();
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            throw translate(action, e);
        }
    }

    private static StorageException translate(String action, Exception error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            message = "MinIO failed to " + action;
        }
        boolean missingObject = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrorResponseException responseError) {
                String code = responseError.errorResponse() == null ? null : responseError.errorResponse().code();
                if ("NoSuchUpload".equals(code)) {
                    return new StorageMultipartUploadNotFoundException(message, error);
                }
                if ("NoSuchBucket".equals(code)) {
                    return new StorageException(message, error);
                }
                int status = responseError.response() == null ? 0 : responseError.response().code();
                missingObject |= "NoSuchKey".equals(code) || status == 404;
                if (!missingObject && isRequestRejection(status)) {
                    return new StorageException(message, error, true);
                }
            } else if (cause instanceof InvalidResponseException invalidResponse) {
                // MinIO 8.5.12 exposes the status only in its fixed constructor message prefix.
                String detail = invalidResponse.getMessage();
                String prefix = "Non-XML response from server. Response code: ";
                if (detail != null && detail.startsWith(prefix)) {
                    int status = detail.substring(prefix.length()).chars().takeWhile(Character::isDigit)
                            .limit(3).reduce(0, (value, digit) -> value * 10 + digit - '0');
                    missingObject |= status == 404;
                    if (!missingObject && isRequestRejection(status)) {
                        return new StorageException(message, error, true);
                    }
                }
            }
        }
        return missingObject ? new StorageObjectNotFoundException(message, error) : new StorageException(message, error);
    }

    private static boolean isRequestRejection(int status) {
        return status >= 400 && status < 500 && status != 408 && status != 429;
    }

    @FunctionalInterface
    private interface StorageCall<T> {
        T run() throws Exception;
    }
}
