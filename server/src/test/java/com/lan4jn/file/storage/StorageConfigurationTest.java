package com.lan4jn.file.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.MinioConfig;
import com.lan4jn.file.config.MinioMultipartClient;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StorageConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(StorageConfiguration.class);

    @Test
    void usesMinioByDefaultWithoutRequiringMultipartClient() {
        contextRunner.withBean(MinioClient.class, () -> mock(MinioClient.class))
                .run(context -> {
                    assertThat(context).hasSingleBean(ObjectStorageProvider.class);
                    assertThat(context.getBean(ObjectStorageProvider.class).providerType()).isEqualTo("minio");
                    StorageProperties properties = context.getBean(StorageProperties.class);
                    assertThat(properties.getType()).isEqualTo("minio");
                    assertThat(properties.getDefaultBucket()).isEmpty();
                    assertThat(properties.resolveDefaultBucket("legacy-bucket")).isEqualTo("legacy-bucket");
                });
    }

    @Test
    void bindsAnExplicitStorageBucket() {
        contextRunner.withBean(MinioClient.class, () -> mock(MinioClient.class))
                .withPropertyValues("storage.type=minio", "storage.default-bucket=storage-bucket")
                .run(context -> {
                    assertThat(context).hasSingleBean(MinioStorageProvider.class);
                    StorageProperties properties = context.getBean(StorageProperties.class);
                    assertThat(properties.resolveDefaultBucket("legacy-bucket")).isEqualTo("storage-bucket");
                });
    }

    @Test
    void localModeDoesNotStartMinioOrRequireItsConnectionProperties(@TempDir Path directory) {
        localContext(directory).withPropertyValues(
                        "storage.local.encryption.enabled=false", "storage.local.min-free-space-bytes=0",
                        "storage.local.chunk-size-bytes=65536", "minio.default-bucket=legacy-bucket")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(MinioClient.class);
                    assertThat(context).doesNotHaveBean(MinioMultipartClient.class);
                    assertThat(context).hasSingleBean(ObjectStorageProvider.class);
                    assertThat(context).hasSingleBean(LocalEncryptedStorageProvider.class);
                    assertThat(context).hasSingleBean(MasterKeyRing.class);
                    assertThat(context).hasSingleBean(ChunkedAesGcmCipher.class);
                    assertThat(context.getBean(ObjectStorageProvider.class).providerType()).isEqualTo("local");
                    assertThat(context.getBean(StorageProperties.class).getLocal().getChunkSizeBytes()).isEqualTo(65_536);
                });
    }

    @Test
    void encryptedLocalModeRejectsAnInvalidConfiguredMasterKey(@TempDir Path directory) {
        localContext(directory).withPropertyValues("storage.local.encryption.master-key=invalid")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(IllegalStateException.class));
    }

    @Test
    void enforcesChunkSizeBounds() {
        StorageProperties.Local local = new StorageProperties.Local();
        assertThat(local.getChunkSizeBytes()).isEqualTo(1_048_576);
        assertThat(local.getRootDir()).isEqualTo("./data/storage");
        assertThat(local.getMinFreeSpaceBytes()).isEqualTo(536_870_912L);
        assertThat(local.getTrashRetentionDays()).isEqualTo(7);
        assertThrows(IllegalArgumentException.class, () -> local.setChunkSizeBytes(65_535));
        assertThrows(IllegalArgumentException.class, () -> local.setChunkSizeBytes(4_194_305));
    }

    private ApplicationContextRunner localContext(Path directory) {
        return contextRunner.withUserConfiguration(MinioConfig.class)
                .withPropertyValues("storage.type=local", "storage.local.root-dir=" + directory)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(StorageBucketRepository.class, () -> mock(StorageBucketRepository.class))
                .withBean(StorageObjectRepository.class, () -> mock(StorageObjectRepository.class))
                .withBean(PlatformTransactionManager.class, () -> {
                    PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
                    when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
                    return manager;
                });
    }
}
