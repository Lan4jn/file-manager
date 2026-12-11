package com.lan4jn.file.config;

import com.lan4jn.file.storage.StorageProperties;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration
@Lazy
@ConditionalOnProperty(prefix = "storage", name = "type", havingValue = "minio", matchIfMissing = true)
public class MinioConfig {

    private static final Logger log = LoggerFactory.getLogger(MinioConfig.class);

    private final StorageProperties storageProperties;

    public MinioConfig() {
        this(new StorageProperties());
    }

    @Autowired
    public MinioConfig(StorageProperties storageProperties) {
        this.storageProperties = storageProperties;
    }

    @Value("${minio.endpoint}")
    private String endpoint;

    @Value("${minio.access-key}")
    private String accessKey;

    @Value("${minio.secret-key}")
    private String secretKey;

    @Value("${minio.default-bucket:file-manager}")
    private String bucketName;

    @Value("${minio.http.connect-timeout-ms:30000}")
    private long connectTimeoutMs;

    @Value("${minio.http.write-timeout-ms:300000}")
    private long writeTimeoutMs;

    @Value("${minio.http.read-timeout-ms:300000}")
    private long readTimeoutMs;

    @Bean
    public MinioClient minioClient() {
        MinioClient minioClient = MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
        minioClient.setTimeout(connectTimeoutMs, writeTimeoutMs, readTimeoutMs);

        String defaultBucket = storageProperties.resolveDefaultBucket(bucketName);
        // 确保默认存储桶存在。
        try {
            boolean exists = minioClient.bucketExists(
                    BucketExistsArgs.builder().bucket(defaultBucket).build()
            );
            if (!exists) {
                minioClient.makeBucket(
                        MakeBucketArgs.builder().bucket(defaultBucket).build()
                );
                log.info("Bucket '{}' created successfully", defaultBucket);
            }
        } catch (Exception e) {
            log.warn("Failed to initialize the default MinIO bucket ({})", e.getClass().getSimpleName());
        }

        return minioClient;
    }

    @Bean
    public MinioMultipartClient minioMultipartClient(MinioClient minioClient) {
        return new MinioMultipartClient(minioClient, endpoint, accessKey, secretKey,
                connectTimeoutMs, writeTimeoutMs, readTimeoutMs);
    }
}
