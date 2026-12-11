package com.lan4jn.file.tools;

import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Copies MinIO objects through the local provider. Run with exclusive write access to the target. */
public final class MinioToLocalStorageMigration {
    private final ObjectStorageProvider source;
    private final ObjectStorageProvider target;

    private MinioToLocalStorageMigration(ObjectStorageProvider source, ObjectStorageProvider target) {
        this.source = Objects.requireNonNull(source);
        this.target = Objects.requireNonNull(target);
    }

    public static MigrationReport migrate(ObjectStorageProvider source, ObjectStorageProvider target,
                                          MigrationOptions options) {
        return new MinioToLocalStorageMigration(source, target).migrate(options);
    }

    private MigrationReport migrate(MigrationOptions options) {
        Progress progress = new Progress();
        List<String> buckets = options.includeBuckets();
        if (buckets.isEmpty()) {
            try {
                buckets = source.listBuckets().stream().map(StorageBucketInfo::name).toList();
            } catch (RuntimeException failure) {
                progress.failures.add(new MigrationReport.Failure(null, null,
                        operationFailed("列举 MinIO 源桶", failure)));
            }
        }
        for (String bucket : buckets) {
            migrateBucket(bucket, options, progress);
        }
        return new MigrationReport(options.dryRun(), progress.bucketsScanned, progress.bucketsCreated,
                progress.copied, progress.copiedBytes, progress.skipped, progress.plannedCopies,
                progress.plannedBytes, progress.failures);
    }

    private void migrateBucket(String bucket, MigrationOptions options, Progress progress) {
        progress.bucketsScanned++;
        List<StorageObjectSummary> objects;
        boolean targetBucketExists;
        String operation = "列举 MinIO 源对象";
        try {
            objects = source.listObjects(bucket, "", true);
            operation = "准备目标桶";
            targetBucketExists = target.bucketExists(bucket);
            if (!targetBucketExists && !options.dryRun()) {
                target.createBucket(bucket);
                targetBucketExists = true;
                progress.bucketsCreated++;
            }
        } catch (RuntimeException failure) {
            progress.failures.add(new MigrationReport.Failure(bucket, null, operationFailed(operation, failure)));
            return;
        }
        for (StorageObjectSummary item : objects) {
            migrateObject(bucket, item, options, progress, targetBucketExists);
        }
    }

    private void migrateObject(String bucket, StorageObjectSummary item, MigrationOptions options, Progress progress,
                               boolean targetBucketExists) {
        String sourceKey = item.objectName();
        String targetKey = item.dir() && !sourceKey.endsWith("/") ? sourceKey + "/" : sourceKey;
        boolean wrote = false;
        StorageObjectStat existing = null;
        String operation = "读取目标对象状态";
        try {
            if (targetKey.endsWith("/") && item.size() != 0) {
                throw new MigrationCheckException("不支持迁移目录条目或以 / 结尾的键携带非零字节的数据");
            }
            if (targetBucketExists) {
                existing = existingTarget(bucket, targetKey);
            }
            if (options.skipExisting() && existing != null && (targetKey.endsWith("/") || existing.size() == item.size())) {
                progress.skipped++;
                return;
            }
            if (options.dryRun()) {
                progress.plannedCopies++;
                progress.plannedBytes += item.size();
                return;
            }

            // An actual uploaded marker has a slash suffix. A listing-only prefix has no body on the source.
            operation = "读取 MinIO 源对象元数据";
            StorageObjectStat sourceStat = item.dir() ? null : source.statObject(bucket, sourceKey);
            if (sourceStat != null && sourceStat.size() != item.size()) {
                throw new MigrationCheckException("源对象大小在迁移期间发生变化，请重试");
            }
            MessageDigest sha256 = sha256();
            operation = "打开 MinIO 源对象";
            try (DigestInputStream stream = new DigestInputStream(
                    item.dir() ? InputStream.nullInputStream() : source.getObject(bucket, sourceKey, null, null), sha256)) {
                operation = "读取 MinIO 源内容并写入本地加密对象";
                target.putObject(bucket, targetKey, stream, item.size(), sourceStat == null ? null : sourceStat.contentType());
                wrote = true;
                operation = "关闭 MinIO 源对象流";
            }
            String hash = HexFormat.of().formatHex(sha256.digest());
            if (options.verifyAfterCopy()) {
                operation = "校验目标对象";
                verify(bucket, targetKey, item.size(), hash);
            }
            progress.copied++;
            progress.copiedBytes += item.size();
        } catch (IOException | RuntimeException failure) {
            String reason = failure instanceof MigrationCheckException ? failure.getMessage()
                    : operationFailed(operation, failure);
            if (wrote) {
                if (existing == null) {
                    try {
                        target.deleteObject(bucket, targetKey);
                    } catch (RuntimeException cleanupFailure) {
                        reason += "；" + operationFailed("清理本次副本", cleanupFailure) + "；重跑请设置 skip-existing=false";
                    }
                } else {
                    reason += overwriteRecovery(targetKey, existing);
                }
            }
            progress.failures.add(new MigrationReport.Failure(bucket, sourceKey, reason));
        }
    }

    private String overwriteRecovery(String key, StorageObjectStat existing) {
        String action = "；未确认通过校验的新版本仍占用原键，未自动删除；请尽快定向重跑并设置 skip-existing=false";
        if (!"local".equals(target.providerType()) || !target.supportsTrash()) {
            return action;
        }
        // Local stat returns no modification time for directories inferred from their children.
        if (key.endsWith("/") && existing.lastModified() == null) {
            return "；目标已有目录内容" + action;
        }
        return "；原版本已移入回收站" + action + "，或从回收站恢复原版本";
    }

    private StorageObjectStat existingTarget(String bucket, String key) {
        try {
            return target.statObject(bucket, key);
        } catch (StorageObjectNotFoundException notFound) {
            return null;
        }
    }

    private void verify(String bucket, String key, long size, String sourceHash) throws MigrationCheckException {
        StorageObjectStat stat = target.statObject(bucket, key);
        if (stat.size() != size) {
            throw new MigrationCheckException("目标对象大小校验失败：预期 " + size + "，实际 " + stat.size());
        }
        if (!sourceHash.equalsIgnoreCase(stat.sha256())) {
            throw new MigrationCheckException("目标对象 stat SHA-256 校验失败");
        }
        MessageDigest sha256 = sha256();
        long read;
        try (DigestInputStream stream = new DigestInputStream(target.getObject(bucket, key, null, null), sha256)) {
            read = stream.transferTo(OutputStream.nullOutputStream());
        } catch (IOException | RuntimeException failure) {
            throw new MigrationCheckException(operationFailed("回读目标对象明文", failure));
        }
        if (read != size || !sourceHash.equals(HexFormat.of().formatHex(sha256.digest()))) {
            throw new MigrationCheckException("目标对象回读明文大小或 SHA-256 与源对象不一致");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("当前 Java 运行时不支持 SHA-256", failure);
        }
    }

    private static String operationFailed(String operation, Exception failure) {
        // SDK and driver messages may include endpoints, paths, response bodies or credentials.
        return operation + "失败（" + failure.getClass().getSimpleName() + "）";
    }

    private static final class MigrationCheckException extends IOException {
        MigrationCheckException(String message) {
            super(message);
        }
    }

    private static final class Progress {
        int bucketsScanned;
        int bucketsCreated;
        long copied;
        long copiedBytes;
        long skipped;
        long plannedCopies;
        long plannedBytes;
        final List<MigrationReport.Failure> failures = new ArrayList<>();
    }
}
