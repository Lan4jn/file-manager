package com.lan4jn.file.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.MinioMultipartClient;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import com.lan4jn.file.storage.fs.RawFsStorageProvider;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import com.lan4jn.file.storage.replication.ReplicationReadRouter;
import com.lan4jn.file.storage.replication.StorageReplicationEngine;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import io.minio.MinioClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Path;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfiguration {

    @Bean
    @Primary
    @ConditionalOnBean(DynamicStorageRegistry.class)
    @ConditionalOnProperty(prefix = "storage.routing", name = "enabled", havingValue = "true", matchIfMissing = true)
    public ZoneRoutingStorageProvider zoneRoutingStorageProvider(DynamicStorageRegistry registry,
                                                                 StorageZoneRepository zones,
                                                                 ObjectProvider<StorageReplicationEngine> replication,
                                                                 ObjectProvider<ReplicationReadRouter> reads,
                                                                 ObjectProvider<StorageZoneReplicaRepository> replicas) {
        return new ZoneRoutingStorageProvider(registry, zones, replication.getIfAvailable(), reads.getIfAvailable(),
                replicas.getIfAvailable());
    }

    @Bean
    @Lazy
    @ConditionalOnProperty(prefix = "storage", name = "type", havingValue = "minio", matchIfMissing = true)
    public MinioStorageProvider objectStorageProvider(
            MinioClient minioClient, ObjectProvider<MinioMultipartClient> multipartClient) {
        return new MinioStorageProvider(minioClient, multipartClient.getIfAvailable());
    }

    @Bean
    @Lazy
    @ConditionalOnProperty(prefix = "storage", name = "type", havingValue = "fs")
    public RawFsStorageProvider rawFsStorageProvider(StorageProperties properties,
            @Value("${minio.default-bucket:file-manager}") String legacyDefaultBucket) {
        StorageProperties.Local settings = properties.getLocal();
        RawFsStorageProvider provider = new RawFsStorageProvider(Path.of(settings.getRootDir()), false,
                settings.getMinFreeSpaceBytes(), settings.getTrashRetentionDays(), RawFsSecurityActor::currentUsername);
        String bucket = properties.resolveDefaultBucket(legacyDefaultBucket);
        if (!provider.bucketExists(bucket)) {
            provider.createBucket(bucket);
        }
        return provider;
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "storage", name = "type", havingValue = "local")
    static class LocalStorageConfiguration {

        @Bean
        SmartInitializingSingleton initializeStandaloneLocalStorage(ObjectProvider<ZoneRoutingStorageProvider> routing,
                                                                   ObjectProvider<LocalEncryptedStorageProvider> local) {
            return () -> {
                if (routing.getIfAvailable() == null) {
                    local.getObject();
                }
            };
        }

        @Bean
        @Lazy
        MasterKeyRing masterKeyRing(StorageProperties properties) {
            return new MasterKeyRing(properties.getLocal().getEncryption());
        }

        @Bean
        ChunkedAesGcmCipher chunkedAesGcmCipher() {
            return new ChunkedAesGcmCipher();
        }

        @Bean
        @Lazy
        LocalEncryptedStorageProvider localEncryptedStorageProvider(
                StorageProperties properties, MasterKeyRing keyRing, ChunkedAesGcmCipher cipher,
                StorageBucketRepository buckets, StorageObjectRepository objects,
                PlatformTransactionManager transactionManager, ObjectMapper objectMapper,
                @Value("${minio.default-bucket:file-manager}") String legacyDefaultBucket) {
            return new LocalEncryptedStorageProvider(properties.getLocal(),
                    properties.resolveDefaultBucket(legacyDefaultBucket), keyRing, cipher,
                    buckets, objects, transactionManager, objectMapper);
        }
    }
}
