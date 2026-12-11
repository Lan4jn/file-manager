package com.lan4jn.file.storage.replication;

import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** 跨后端传输明文；不把 ETag 当作内容指纹，也不在内存中累积整个对象或分片。 */
public final class StorageReplicaTransfer {
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final long MIN_S3_PART_SIZE = 5L * 1024 * 1024;
    private static final int MAX_PARTS = 10_000;

    private StorageReplicaTransfer() {
    }

    public record Fingerprint(long size, String sha256) {
    }

    /** 后端确认发布后，读回内容与本次写入不一致。 */
    public static final class VerificationException extends StorageException {
        private VerificationException(String message) {
            super(message);
        }
    }

    public static StorageObjectStat statOrNull(ObjectStorageProvider provider, String bucket, String key) {
        try {
            return provider.statObject(bucket, key);
        } catch (StorageObjectNotFoundException e) {
            return null;
        }
    }

    /** 读取真实明文，供无法提供 SHA-256 的后端以及对账使用。 */
    public static Fingerprint fingerprint(ObjectStorageProvider provider, String bucket, String key) {
        MessageDigest digest = sha256();
        try (InputStream in = provider.getObject(bucket, key, null, null)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            long size = 0;
            for (int count; (count = in.read(buffer)) != -1; ) {
                digest.update(buffer, 0, count);
                size += count;
            }
            return new Fingerprint(size, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            throw new StorageException("读取复制对象失败", e);
        }
    }

    public static void copy(ObjectStorageProvider source, String sourceBucket, String sourceKey,
                            ObjectStorageProvider destination, String destinationBucket, String destinationKey,
                            StorageReplicationProperties properties) {
        copy(source, sourceBucket, sourceKey, destination, destinationBucket, destinationKey, properties, true);
    }

    public static void copy(ObjectStorageProvider source, String sourceBucket, String sourceKey,
                            ObjectStorageProvider destination, String destinationBucket, String destinationKey,
                            StorageReplicationProperties properties, boolean verifySha256) {
        StorageObjectStat before = source.statObject(sourceBucket, sourceKey);
        if (source.isDirectory(sourceBucket, sourceKey)) {
            if (before.size() != 0 || !destinationKey.endsWith("/")) {
                throw new StorageException("无法复制不兼容的目录标记");
            }
            putDirectory(destination, destinationBucket, destinationKey);
            return;
        }
        copyFile(source, sourceBucket, sourceKey, before, destination, destinationBucket, destinationKey,
                properties, verifySha256, verifySha256);
    }

    static void copyFile(ObjectStorageProvider source, String sourceBucket, String sourceKey, StorageObjectStat before,
                         ObjectStorageProvider destination, String destinationBucket, String destinationKey,
                         StorageReplicationProperties properties, boolean readBackWhenMissingSha256) {
        copyFile(source, sourceBucket, sourceKey, before, destination, destinationBucket, destinationKey,
                properties, readBackWhenMissingSha256, false);
    }

    private static void copyFile(ObjectStorageProvider source, String sourceBucket, String sourceKey, StorageObjectStat before,
                                 ObjectStorageProvider destination, String destinationBucket, String destinationKey,
                                 StorageReplicationProperties properties, boolean readBackWhenMissingSha256,
                                 boolean forceReadBack) {
        MessageDigest digest = sha256();
        try (InputStream body = new DigestInputStream(source.getObject(sourceBucket, sourceKey, null, null), digest)) {
            String actual;
            if (before.size() > 0 && before.size() > properties.getMultipartThresholdBytes()) {
                actual = multipart(body, digest, before, destination, destinationBucket, destinationKey,
                        properties.getMultipartPartSizeBytes());
            } else {
                PartStream part = new PartStream(body, before.size(), before, digest);
                part.verifyEnd(); // 零字节写入可能不会读取流，先验 EOF。
                destination.putObject(destinationBucket, destinationKey, part, before.size(), before.contentType());
                if (part.left != 0 || part.actualDigest == null) {
                    throw new StorageException("主对象流长度与声明大小不同");
                }
                actual = part.actualDigest;
            }
            Fingerprint expected = new Fingerprint(before.size(), actual);
            boolean consistent = forceReadBack
                    ? fingerprint(destination, destinationBucket, destinationKey).equals(expected)
                    : matches(destination, destinationBucket, destinationKey, expected, readBackWhenMissingSha256);
            if (!consistent) {
                throw new VerificationException("副本内容校验失败");
            }
            if (!before.equals(source.statObject(sourceBucket, sourceKey))) {
                throw new StorageException("复制期间主对象已变化");
            }
        } catch (IOException e) {
            throw new StorageException("复制对象流失败", e);
        }
    }

    static Fingerprint fingerprint(ObjectStorageProvider provider, String bucket, String key, StorageObjectStat stat) {
        if (knownSha256(stat.sha256())) {
            return new Fingerprint(stat.size(), stat.sha256().toLowerCase(Locale.ROOT));
        }
        Fingerprint content = fingerprint(provider, bucket, key);
        if (stat.size() != content.size()) {
            throw new StorageException("对象大小在读取期间变化");
        }
        return content;
    }

    static boolean matches(ObjectStorageProvider provider, String bucket, String key, Fingerprint expected,
                           boolean readBackWhenMissingSha256) {
        StorageObjectStat stat = statOrNull(provider, bucket, key);
        if (stat == null || stat.size() != expected.size() || provider.isDirectory(bucket, key)) {
            return false;
        }
        if (knownSha256(stat.sha256())) {
            return stat.sha256().equalsIgnoreCase(expected.sha256());
        }
        return !readBackWhenMissingSha256 || fingerprint(provider, bucket, key).equals(expected);
    }

    static void putDirectory(ObjectStorageProvider provider, String bucket, String key) {
        StorageObjectStat stat = statOrNull(provider, bucket, key);
        if (stat == null) {
            provider.putObject(bucket, key, InputStream.nullInputStream(), 0, null);
            stat = provider.statObject(bucket, key);
        }
        if (stat.size() != 0 || !provider.isDirectory(bucket, key)) {
            throw new StorageException("副本目录标记校验失败");
        }
    }

    private static String multipart(InputStream body, MessageDigest digest, StorageObjectStat source,
                                    ObjectStorageProvider destination, String bucket, String key, long configuredPartSize)
            throws IOException {
        long partSize = Math.max(Math.max(1, configuredPartSize), (source.size() - 1) / MAX_PARTS + 1);
        if ("minio".equalsIgnoreCase(destination.providerType())) {
            partSize = Math.max(partSize, MIN_S3_PART_SIZE);
        }
        String upload = destination.createMultipartUpload(bucket, key, source.contentType(), source.size(), partSize);
        try {
            List<StorageMultipartPart> parts = new ArrayList<>();
            long left = source.size();
            for (int number = 1; left > 0; number++) {
                long length = Math.min(left, partSize);
                PartStream part = new PartStream(body, length);
                String tag = destination.uploadPart(bucket, key, upload, number, part, length);
                if (part.left != 0 || tag == null || tag.isBlank()) {
                    throw new StorageException("副本分片上传不完整");
                }
                parts.add(new StorageMultipartPart(number, tag, length));
                left -= length;
            }
            if (body.read() != -1) {
                throw new StorageException("主对象流长于声明大小");
            }
            // 在提交分片前发现源流变化，避免发布不一致的新对象。
            String actual = HexFormat.of().formatHex(digest.digest());
            verifyKnownSha256(source, actual);
            List<StorageMultipartPart> stored = destination.listParts(bucket, key, upload).stream()
                    .sorted(Comparator.comparingInt(StorageMultipartPart::partNumber)).toList();
            if (!parts.equals(stored)) {
                throw new StorageException("副本分片清单校验失败");
            }
            destination.completeMultipartUpload(bucket, key, upload, parts);
            return actual;
        } catch (RuntimeException | IOException failure) {
            try {
                destination.abortMultipartUpload(bucket, key, upload);
            } catch (RuntimeException abortFailure) {
                failure.addSuppressed(abortFailure);
            }
            throw failure;
        }
    }

    private static boolean knownSha256(String value) {
        return value != null && value.matches("[0-9a-fA-F]{64}");
    }

    private static void verifyKnownSha256(StorageObjectStat stat, String actual) {
        if (knownSha256(stat.sha256()) && !stat.sha256().equalsIgnoreCase(actual)) {
            throw new StorageException("主对象明文 SHA-256 校验失败");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 分片流 EOF 不会越过本片；关闭分片不会关闭底层的顺序读取流。 */
    private static final class PartStream extends InputStream {
        private final InputStream source;
        private final StorageObjectStat wholeObject;
        private final MessageDigest digest;
        private long left;
        private String actualDigest;

        private PartStream(InputStream source, long left) {
            this(source, left, null, null);
        }

        private PartStream(InputStream source, long left, StorageObjectStat wholeObject, MessageDigest digest) {
            this.source = source;
            this.left = left;
            this.wholeObject = wholeObject;
            this.digest = digest;
        }

        private void verifyEnd() throws IOException {
            if (wholeObject != null && left == 0 && actualDigest == null) {
                if (source.read() != -1) {
                    throw new IOException("主对象流长于声明大小");
                }
                String completed = HexFormat.of().formatHex(digest.digest());
                verifyKnownSha256(wholeObject, completed);
                actualDigest = completed;
            }
        }

        @Override
        public int read() throws IOException {
            if (left == 0) {
                return -1;
            }
            int result = source.read();
            if (result != -1) {
                left--;
                verifyEnd();
            }
            return result;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) {
                return 0;
            }
            if (left == 0) {
                return -1;
            }
            int count = source.read(bytes, offset, (int) Math.min(left, length));
            if (count > 0) {
                left -= count;
                verifyEnd();
            }
            return count;
        }
    }
}
