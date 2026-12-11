package com.lan4jn.file.storage.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.MinioStorageProvider;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamicStorageRegistryTest {
    @TempDir
    Path temp;

    private final ObjectMapper mapper = new ObjectMapper();
    private final StorageDatasourceRepository datasources = mock(StorageDatasourceRepository.class);
    private final StorageZoneRepository zones = mock(StorageZoneRepository.class);
    private final StaticListableBeanFactory dependencies = new StaticListableBeanFactory();
    private final MockEnvironment environment = new MockEnvironment()
            .withProperty("minio.endpoint", "http://127.0.0.1:9000")
            .withProperty("minio.public-url", "https://public.example.invalid")
            .withProperty("minio.access-key", "legacy-user")
            .withProperty("minio.secret-key", "legacy-secret");
    private final StorageDatasourceConfigCodec configs = new StorageDatasourceConfigCodec(mapper,
            new StorageSecretProtector("isolated-test-secret", name -> Map.of("MINIO_SECRET", "fake-secret").get(name)));

    @Test
    void protectsResolvesAndMasksMinioCredentials() throws Exception {
        String stored = configs.protectForStorage(StorageDatasourceType.MINIO, """
                {"endpoint":"http://localhost:9000","accessKey":"fake-access","secretKey":"env:MINIO_SECRET",
                 "publicUrl":"https://objects.example.invalid","connectTimeoutMs":500}
                """);
        JsonNode config = mapper.readTree(stored);
        assertThat(config.path("accessKey").asText()).startsWith("enc:v1:").doesNotContain("fake-access");
        assertThat(config.path("secretKey").asText()).isEqualTo("env:MINIO_SECRET");
        StorageDatasourceConfig.Minio resolved = (StorageDatasourceConfig.Minio) configs.resolve(
                StorageDatasourceType.MINIO, stored);
        assertThat(resolved.accessKey()).isEqualTo("fake-access");
        assertThat(resolved.secretKey()).isEqualTo("fake-secret");
        assertThat(resolved.publicUrl()).isEqualTo("https://objects.example.invalid");
        assertThat(resolved.connectTimeoutMs()).isEqualTo(500);
        assertThat(resolved.toString()).doesNotContain("fake-access", "fake-secret");
        JsonNode masked = mapper.readTree(configs.maskForDisplay(StorageDatasourceType.MINIO, stored));
        assertThat(masked.path("accessKey").asText()).isEqualTo("******");
        assertThat(masked.path("secretKey").asText()).isEqualTo("env:MINIO_SECRET");
    }

    @Test
    void protectsEveryLocalKeyAndUsesLocalDefaults() throws Exception {
        String source = mapper.createObjectNode().put("rootDir", temp.toString()).put("activeKeyId", "k1")
                .set("keys", mapper.createObjectNode().put("k1", "test-key")).toString();
        String stored = configs.protectForStorage(StorageDatasourceType.LOCAL_ENCRYPTED, source);
        assertThat(mapper.readTree(stored).path("keyRing").path("k1").asText()).startsWith("enc:v1:");
        var resolved = (StorageDatasourceConfig.LocalEncrypted) configs.resolve(StorageDatasourceType.LOCAL_ENCRYPTED,
                stored);
        assertThat(resolved.properties().getEncryption().getKeyRing()).containsEntry("k1", "test-key");
        assertThat(resolved.properties().getMinFreeSpaceBytes()).isEqualTo(536_870_912L);
        assertThat(resolved.properties().getTrashRetentionDays()).isEqualTo(7);
        assertThat(configs.maskForDisplay(StorageDatasourceType.LOCAL_ENCRYPTED, stored))
                .contains("******").doesNotContain("test-key", "enc:v1:");
    }

    @Test
    void initializesOnceConcurrentlyAndImportsLegacyBucketNames() throws Exception {
        MinioStorageProvider minio = mock(MinioStorageProvider.class);
        when(minio.listBuckets()).thenReturn(List.of(new StorageBucketInfo("existing-bucket", null)));
        dependencies.addBean("legacyMinio", minio);
        DynamicStorageRegistry registry = registry();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Callable<ObjectStorageProvider>> calls = IntStream.range(0, 12)
                    .mapToObj(i -> (Callable<ObjectStorageProvider>) () -> registry.getProvider("default")).toList();
            for (var future : executor.invokeAll(calls)) {
                assertThat(future.get()).isSameAs(minio);
            }
        } finally {
            executor.shutdownNow();
        }
        var datasource = ArgumentCaptor.forClass(StorageDatasourceEntity.class);
        verify(datasources).save(datasource.capture());
        assertThat(datasource.getValue().getConfigJson()).doesNotContain("legacy-secret", "legacy-user");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<StorageZoneEntity>> imported = ArgumentCaptor.forClass(List.class);
        verify(zones).saveAll(imported.capture());
        assertThat(imported.getValue()).singleElement().satisfies(zone -> {
            assertThat(zone.getId()).isEqualTo("existing-bucket");
            assertThat(zone.getName()).isEqualTo("existing-bucket");
            assertThat(zone.getPhysicalName()).isEqualTo("existing-bucket");
            assertThat(zone.getDatasourceId()).isEqualTo("default");
        });
        assertThat(registry.getPublicUrl("default")).isEqualTo("https://public.example.invalid");
        assertThat(registry.getPublicUrl("not-registered")).isEmpty();
        verify(minio, times(1)).listBuckets();
    }

    @Test
    void reportsOfflineLegacyMinioWithoutFailingBootstrapOrLeakingErrorDetails() {
        MinioStorageProvider minio = mock(MinioStorageProvider.class);
        when(minio.listBuckets()).thenThrow(new StorageException("secret-web-error"));
        dependencies.addBean("legacyMinio", minio);
        DynamicStorageRegistry registry = registry();

        assertThat(registry.listManagedDatasources()).singleElement().satisfies(source -> {
            assertThat(source.entity().isEnabled()).isTrue();
            assertThat(source.lastError()).contains("不可用").doesNotContain("secret-web-error");
        });
        assertThatThrownBy(() -> registry.getProvider("default")).isInstanceOf(StorageException.class)
                .hasMessageContaining("不可用");
    }

    @Test
    void retriesPendingLegacyImportWithoutOverwritingRegisteredPhysicalNames() {
        MinioStorageProvider minio = mock(MinioStorageProvider.class);
        when(minio.listBuckets()).thenThrow(new StorageException("offline"))
                .thenReturn(List.of(new StorageBucketInfo("already-mapped", null),
                        new StorageBucketInfo("new-bucket", null)));
        dependencies.addBean("legacyMinio", minio);
        DynamicStorageRegistry registry = registry();
        registry.initialize();
        var saved = ArgumentCaptor.forClass(StorageDatasourceEntity.class);
        verify(datasources).save(saved.capture());
        StorageDatasourceEntity pending = saved.getValue();
        assertThat(pending.getConfigJson()).contains("_legacyImportPending");
        when(datasources.findById("default")).thenReturn(Optional.of(pending));

        StorageZoneEntity existing = new StorageZoneEntity();
        existing.setId("logical-override");
        existing.setName("logical-override");
        existing.setDatasourceId("default");
        existing.setPhysicalName("already-mapped");
        when(zones.findAll()).thenReturn(List.of(existing));
        registry.reloadDatasource("default");
        assertThat(registry.getProvider("default")).isSameAs(minio);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<StorageZoneEntity>> imported = ArgumentCaptor.forClass(List.class);
        verify(zones).saveAll(imported.capture());
        assertThat(imported.getValue()).extracting(StorageZoneEntity::getPhysicalName).containsExactly("new-bucket");
        assertThat(registry.getManagedDatasource("default").entity().getConfigJson())
                .doesNotContain("_legacyImportPending");
    }

    @Test
    void isolatesInvalidAndDisabledRowsAndAllowsHotReload() throws Exception {
        Path goodRoot = Files.createDirectory(temp.resolve("healthy"));
        StorageDatasourceEntity good = fs("good", goodRoot, true);
        StorageDatasourceEntity disabled = fs("disabled", temp.resolve("must-not-be-created"), false);
        StorageDatasourceEntity invalid = fs("invalid", temp, true);
        invalid.setConfigJson("{not-json:credential-marker}");
        when(datasources.findAll()).thenReturn(List.of(invalid, disabled, good));
        DynamicStorageRegistry registry = registry();

        assertThat(registry.getProvider("good").providerType()).isEqualTo("fs");
        assertThat(registry.getManagedDatasource("invalid").lastError()).doesNotContain("credential-marker");
        assertThatThrownBy(() -> registry.getProvider("invalid")).isInstanceOf(StorageException.class)
                .hasMessageContaining("不可用");
        assertThatThrownBy(() -> registry.getProvider("disabled")).isInstanceOf(StorageException.class)
                .hasMessageContaining("禁用");
        assertThat(temp.resolve("must-not-be-created")).doesNotExist();

        StorageDatasourceEntity reopened = fs("disabled", Files.createDirectory(temp.resolve("now-enabled")), true);
        when(datasources.findById("disabled")).thenReturn(Optional.of(reopened));
        registry.reloadDatasource("disabled");
        assertThat(registry.getProvider("disabled").providerType()).isEqualTo("fs");
        registry.evictDatasource("disabled");
        assertThat(registry.listManagedDatasources()).extracting(source -> source.entity().getId())
                .containsExactly("good", "invalid");
        when(datasources.findAll()).thenReturn(List.of(reopened));
        registry.reloadAll();
        assertThat(registry.listManagedDatasources()).extracting(source -> source.entity().getId())
                .containsExactly("disabled");
    }

    @Test
    void listsOnlyUnregisteredPhysicalNamesAndDoesNotRetainConnectionProbe() throws Exception {
        Path root = Files.createDirectory(temp.resolve("fs"));
        Files.createDirectory(root.resolve("on-disk"));
        Files.createDirectory(root.resolve("import-me"));
        when(datasources.findAll()).thenReturn(List.of(fs("fs", root, true)));
        StorageZoneEntity previous = new StorageZoneEntity();
        previous.setDatasourceId("fs");
        previous.setPhysicalName("on-disk");
        previous.setStatus("DISABLED");
        when(zones.findAll()).thenReturn(List.of(previous));
        DynamicStorageRegistry registry = registry();

        assertThat(registry.scanPhysicalNames("fs")).containsExactly("import-me");
        Path missingRoot = temp.resolve("probe-only");
        assertThat(registry.testConnection(fs("probe", missingRoot, true)).healthy()).isFalse();
        assertThat(missingRoot).doesNotExist();
        assertThat(registry.testConnection(fs("probe", root, true)).healthy()).isTrue();
        assertThat(root).isDirectoryContaining(path -> path.getFileName().toString().equals("import-me"));
        try (var children = Files.list(root)) {
            assertThat(children.map(path -> path.getFileName().toString()).toList())
                    .containsExactlyInAnyOrder("on-disk", "import-me");
        }
        assertThat(registry.listManagedDatasources()).extracting(source -> source.entity().getId())
                .containsExactly("fs");
    }

    @Test
    void bootstrapsLegacyFsAndNeverCreatesMountsOnReload() throws Exception {
        Path root = temp.resolve("legacy-fs");
        environment.setProperty("storage.fs.root-dir", root.toString());
        environment.setProperty("storage.fs.min-free-space-bytes", "0");
        StorageProperties properties = new StorageProperties();
        properties.setType("fs");
        DynamicStorageRegistry registry = registry(properties);
        assertThat(registry.getProvider("default").providerType()).isEqualTo("fs");
        assertThat(root).isDirectory();

        Path unmounted = temp.resolve("not-mounted");
        when(datasources.findById("unmounted")).thenReturn(Optional.of(fs("unmounted", unmounted, true)));
        registry.reloadDatasource("unmounted");
        assertThatThrownBy(() -> registry.getProvider("unmounted")).isInstanceOf(StorageException.class)
                .hasMessageContaining("未挂载");
        assertThat(unmounted).doesNotExist();
    }

    @Test
    void keepsTheLegacyEncryptedRootBoundAcrossHotReload() throws Exception {
        Path root = Files.createDirectory(temp.resolve("legacy-encrypted"));
        StorageProperties properties = new StorageProperties();
        properties.setType("local");
        properties.getLocal().setRootDir(root.toString());
        LocalEncryptedStorageProvider local = mock(LocalEncryptedStorageProvider.class);
        when(local.healthCheck()).thenReturn(new StorageHealth("local", true, true, "OK", null, null));
        when(local.listBuckets()).thenReturn(List.of(new StorageBucketInfo("documents", null)));
        dependencies.addBean("legacyLocal", local);
        DynamicStorageRegistry registry = registry(properties);
        assertThat(registry.getProvider("default")).isSameAs(local);

        StorageDatasourceEntity moved = fs("default", temp.resolve("wrong-root"), true);
        moved.setType("LOCAL_ENCRYPTED");
        when(datasources.findById("default")).thenReturn(Optional.of(moved));
        registry.reload("default");
        assertThatThrownBy(() -> registry.getProvider("default")).isInstanceOf(StorageException.class)
                .hasMessageContaining("根目录");

        StorageDatasourceEntity alias = fs("alias", root.resolve("blobs"), true);
        when(datasources.findById("alias")).thenReturn(Optional.of(alias));
        registry.reload("alias");
        assertThatThrownBy(() -> registry.getProvider("alias")).isInstanceOf(StorageException.class)
                .hasMessageContaining("重叠");
        assertThat(root.resolve("blobs")).doesNotExist();
    }

    @Test
    void doesNotInitializeInternalDirectoriesOnAReadOnlyEncryptedMount() throws Exception {
        Path root = Files.createDirectory(temp.resolve("read-only-encrypted"));
        StorageDatasourceEntity row = fs("read-only", root, true);
        row.setReadOnly(true);
        row.setType("LOCAL_ENCRYPTED");
        row.setConfigJson(mapper.createObjectNode().put("rootDir", root.toString())
                .put("encryptionEnabled", false).put("minFreeSpaceBytes", 0).toString());
        when(datasources.findAll()).thenReturn(List.of(row));
        dependencies.addBean("bucketRepository", mock(StorageBucketRepository.class));
        dependencies.addBean("objectRepository", mock(StorageObjectRepository.class));
        dependencies.addBean("transactionManager", mock(PlatformTransactionManager.class));

        assertThat(registry().listManagedDatasources()).hasSize(1);
        try (var children = Files.list(root)) {
            assertThat(children.toList()).isEmpty();
        }
    }

    @Test
    void keepsTheOnlineFsWhenAnotherSourceAliasesOrNestsItsRoot() throws Exception {
        Path root = Files.createDirectory(temp.resolve("existing-root"));
        Path nested = Files.createDirectory(root.resolve("nested"));
        StorageDatasourceEntity original = fs("z-original", root, true);
        original.setReadOnly(true);
        when(datasources.findAll()).thenReturn(List.of(original));
        DynamicStorageRegistry registry = registry();
        assertThat(registry.getProvider("z-original").providerType()).isEqualTo("fs");

        StorageDatasourceEntity alias = fs("a-alias", root.resolve("."), true);
        StorageDatasourceEntity child = fs("b-child", nested, true);
        when(datasources.findAll()).thenReturn(List.of(alias, child, original));
        registry.reloadAll();
        assertThat(registry.getProvider("z-original").providerType()).isEqualTo("fs");
        assertThatThrownBy(() -> registry.getProvider("a-alias")).isInstanceOf(StorageException.class)
                .hasMessageContaining("根目录").hasMessageContaining("重叠");
        assertThatThrownBy(() -> registry.getProvider("b-child")).isInstanceOf(StorageException.class)
                .hasMessageContaining("根目录").hasMessageContaining("重叠");
    }

    @Test
    void rejectsAnEquivalentMinioEndpointBeforeConnecting() {
        MinioStorageProvider legacy = mock(MinioStorageProvider.class);
        when(legacy.listBuckets()).thenReturn(List.of());
        dependencies.addBean("legacyMinio", legacy);
        DynamicStorageRegistry registry = registry();
        assertThat(registry.getProvider("default")).isSameAs(legacy);
        StorageDatasourceEntity alias = new StorageDatasourceEntity();
        alias.setId("alias");
        alias.setType("MINIO");
        alias.setEnabled(true);
        alias.setConfigJson(configs.protectForStorage(StorageDatasourceType.MINIO, """
                {"endpoint":"HTTP://127.0.0.1:9000/","accessKey":"other-user","secretKey":"other-secret"}
                """));
        when(datasources.findById("alias")).thenReturn(Optional.of(alias));
        registry.reloadDatasource("alias");
        assertThatThrownBy(() -> registry.getProvider("alias")).isInstanceOf(StorageException.class)
                .hasMessageContaining("端点").hasMessageContaining("重复");
        assertThat(registry.getProvider("default")).isSameAs(legacy);
    }

    private DynamicStorageRegistry registry() {
        return registry(new StorageProperties());
    }

    private DynamicStorageRegistry registry(StorageProperties properties) {
        return new DynamicStorageRegistry(datasources, zones, configs, environment, properties,
                dependencies.getBeanProvider(MinioStorageProvider.class),
                dependencies.getBeanProvider(LocalEncryptedStorageProvider.class),
                dependencies.getBeanProvider(StorageBucketRepository.class),
                dependencies.getBeanProvider(StorageObjectRepository.class),
                dependencies.getBeanProvider(PlatformTransactionManager.class));
    }

    private StorageDatasourceEntity fs(String id, Path root, boolean enabled) {
        StorageDatasourceEntity row = new StorageDatasourceEntity();
        row.setId(id);
        row.setName(id);
        row.setType("FS");
        row.setEnabled(enabled);
        row.setConfigJson(mapper.createObjectNode().put("rootDir", root.toString()).put("minFreeSpaceBytes", 0).toString());
        return row;
    }
}
