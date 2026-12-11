package com.lan4jn.file.tools;

import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StorageMigrationRunnerTest {
    private final ObjectStorageProvider target = mock(ObjectStorageProvider.class);
    private final StorageProperties storage = new StorageProperties();
    private final MockEnvironment environment = new MockEnvironment();
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withBean(ObjectStorageProvider.class, () -> target)
            .withBean(StorageProperties.class, () -> storage)
            .withUserConfiguration(StorageMigrationRunner.class);

    @Test
    void runnerOnlyExistsWhenExplicitlyEnabled() {
        contextRunner.run(context -> assertThat(context).doesNotHaveBean(StorageMigrationRunner.class));
        contextRunner.withPropertyValues("app.storage-migration.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(StorageMigrationRunner.class));
        contextRunner.withPropertyValues("app.storage-migration.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(StorageMigrationRunner.class));
    }

    @Test
    void defaultsToDryRunWithVerificationAndAllBuckets() {
        MigrationOptions options = runner().options();
        assertThat(options.dryRun()).isTrue();
        assertThat(options.verifyAfterCopy()).isTrue();
        assertThat(options.skipExisting()).isTrue();
        assertThat(options.includeBuckets()).isEmpty();
    }

    @Test
    void bindsMigrationSwitchesAndYamlBucketList() {
        environment.setProperty("app.storage-migration.dry-run", "false");
        environment.setProperty("app.storage-migration.verify-after-copy", "false");
        environment.setProperty("app.storage-migration.skip-existing", "false");
        environment.setProperty("app.storage-migration.include-buckets[0]", "first-bucket");
        environment.setProperty("app.storage-migration.include-buckets[1]", "second-bucket");
        MigrationOptions options = runner().options();
        assertThat(options.dryRun()).isFalse();
        assertThat(options.verifyAfterCopy()).isFalse();
        assertThat(options.skipExisting()).isFalse();
        assertThat(options.includeBuckets()).containsExactly("first-bucket", "second-bucket");
    }

    @Test
    void refusesNonLocalTargetBeforeUsingSourceConfiguration() {
        when(target.providerType()).thenReturn("minio");
        assertThatThrownBy(() -> runner().run(null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("storage.type=local");
    }

    @Test
    void refusesLocalTargetWithEncryptionDisabled() {
        when(target.providerType()).thenReturn("local");
        storage.getLocal().getEncryption().setEnabled(false);
        assertThatThrownBy(() -> runner().run(null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("storage.local.encryption.enabled=true");
    }

    @Test
    void requiresSeparatelyConfiguredMinioSource() {
        when(target.providerType()).thenReturn("local");
        storage.getLocal().getEncryption().setEnabled(true);
        assertThatThrownBy(() -> runner().run(null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.storage-migration.source-minio.endpoint");
    }

    @Test
    void invalidSourceConfigurationDoesNotExposeRawEndpointOrCredentials() {
        when(target.providerType()).thenReturn("local");
        environment.setProperty("app.storage-migration.source-minio.endpoint", "not a valid endpoint raw-endpoint");
        environment.setProperty("app.storage-migration.source-minio.access-key", "secret-access-key");
        environment.setProperty("app.storage-migration.source-minio.secret-key", "secret-value");
        assertThatThrownBy(() -> runner().run(null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MinIO 源配置")
                .hasMessageNotContaining("raw-endpoint")
                .hasMessageNotContaining("secret-access-key")
                .hasMessageNotContaining("secret-value")
                .hasNoCause();
    }

    private StorageMigrationRunner runner() {
        return new StorageMigrationRunner(target, storage, environment);
    }
}
