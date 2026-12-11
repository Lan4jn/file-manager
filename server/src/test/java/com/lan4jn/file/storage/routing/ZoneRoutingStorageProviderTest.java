package com.lan4jn.file.storage.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.dto.DatasourceHealthDTO;
import com.lan4jn.file.dto.ImportZonesRequest.ImportZoneItem;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.ZoneDatasourceOption;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.rbac.BucketAction;
import com.lan4jn.file.rbac.PermissionCodes;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.service.ConfigService;
import com.lan4jn.file.service.FileService;
import com.lan4jn.file.service.OperationLogService;
import com.lan4jn.file.service.PermissionAssertService;
import com.lan4jn.file.service.PermissionResolverService;
import com.lan4jn.file.service.PermissionSnapshot;
import com.lan4jn.file.service.StorageHealthService;
import com.lan4jn.file.service.StorageTrashService;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageConfiguration;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.ObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.messages.Bucket;
import okhttp3.Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = ZoneRoutingStorageProviderTest.TestConfiguration.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class ZoneRoutingStorageProviderTest {
    private static final String PLAIN_SOURCE = "source-plain";
    private static final String LUKS_SOURCE = "source-luks";
    private static final String ENCRYPTED_SOURCE = "source-encrypted";
    private static final String MINIO_SOURCE = "default";
    private static final String PLAIN = "zone-plain";
    private static final String LUKS = "zone-luks";
    private static final String ENCRYPTED = "zone-encrypted";
    private static final String MINIO = "zone-minio";
    private static final String PHYSICAL = "shared-name";
    private static final String MINIO_ACCESS = "routing-test-only-access";
    private static final String MINIO_SECRET = "routing-test-only-secret";
    private static final String ENCRYPTION_KEY = Base64.getEncoder().encodeToString(new byte[32]);

    @TempDir
    static Path databaseDirectory;

    @TempDir
    Path roots;

    @Autowired
    private DynamicStorageRegistry registry;
    @Autowired
    private ObjectStorageProvider storage;
    @Autowired
    private StorageDatasourceRepository datasources;
    @Autowired
    private StorageZoneRepository zones;
    @Autowired
    private StorageBucketRepository buckets;
    @Autowired
    private StorageObjectRepository objects;
    @Autowired
    private StorageTrashService trash;
    @Autowired
    private StorageHealthService health;
    @Autowired
    private StorageSecretProtector secrets;
    @Autowired
    private ObjectMapper json;
    @MockBean
    private MinioClient minio;
    @MockBean
    private PermissionResolverService permissions;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {StorageDatasourceEntity.class, OperationLog.class})
    @EnableJpaRepositories(basePackageClasses = StorageDatasourceRepository.class)
    @Import({DynamicStorageRegistry.class, StorageDatasourceConfigCodec.class, StorageSecretProtector.class,
            StorageConfiguration.class, StorageTrashService.class, StorageHealthService.class,
            PermissionAssertService.class, OperationLogService.class})
    static class TestConfiguration {
    }

    @DynamicPropertySource
    static void configureIsolatedDatasource(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",
                () -> "jdbc:sqlite:" + databaseDirectory.resolve("routing.db"));
        properties.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        properties.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        properties.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        properties.add("spring.sql.init.mode", () -> "never");
        properties.add("storage.type", () -> "minio");
        properties.add("storage.routing.enabled", () -> "true");
        properties.add("jwt.secret", () -> "routing-integration-test-secret");
        properties.add("minio.default-bucket", () -> PHYSICAL);
        properties.add("minio.endpoint", () -> "http://localhost:9000");
        properties.add("minio.access-key", () -> MINIO_ACCESS);
        properties.add("minio.secret-key", () -> MINIO_SECRET);
    }

    @BeforeEach
    void setUpMixedSources() throws Exception {
        Bucket bucket = mock(Bucket.class);
        when(bucket.name()).thenReturn(PHYSICAL);
        when(minio.listBuckets()).thenReturn(List.of(bucket));
        when(minio.bucketExists(argThat(args -> args != null && PHYSICAL.equals(args.bucket())))).thenReturn(true);
        zones.deleteAllInBatch();
        objects.deleteAllInBatch();
        buckets.deleteAllInBatch();
        registry.initialize();
        saveSource(PLAIN_SOURCE, "FS", fsConfig(Files.createDirectory(roots.resolve("plain")), 7));
        // Model an already mounted LUKS filesystem with a separate ordinary directory; no mount or OS tools.
        saveSource(LUKS_SOURCE, "FS", fsConfig(Files.createDirectory(roots.resolve("mounted-luks")), 7));
        // An encrypted datasource keeps its root for the lifetime of this registry.
        Path encryptedRoot = Files.createDirectories(databaseDirectory.resolve("encrypted"));
        saveSource(ENCRYPTED_SOURCE, "LOCAL_ENCRYPTED", Map.of(
                "rootDir", encryptedRoot.toString(), "minFreeSpaceBytes", 0,
                "chunkSizeBytes", 65_536, "trashRetentionDays", 7, "encryptionEnabled", true,
                "activeKeyId", "test-key", "masterKey", secrets.protectForStorage(ENCRYPTION_KEY)));
        registry.reloadAll();
        addZone(PLAIN, PLAIN_SOURCE);
        addZone(LUKS, LUKS_SOURCE);
        addZone(ENCRYPTED, ENCRYPTED_SOURCE);
        addZone(MINIO, MINIO_SOURCE);
        assertThat(storage).isInstanceOf(ZoneRoutingStorageProvider.class);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("alice", ""));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void listsAllSupportedTypesButExcludesDisabledAndReadOnlyDatasourceChoices() {
        assertThat(router().listZoneDatasourceOptions()).extracting(ZoneDatasourceOption::type)
                .containsExactlyInAnyOrder("FS", "FS", "MINIO", "LOCAL_ENCRYPTED");

        StorageDatasourceEntity plain = datasources.findById(PLAIN_SOURCE).orElseThrow();
        plain.setEnabled(false);
        datasources.saveAndFlush(plain);
        StorageDatasourceEntity luks = datasources.findById(LUKS_SOURCE).orElseThrow();
        luks.setReadOnly(true);
        datasources.saveAndFlush(luks);
        registry.reloadAll();

        assertThat(router().listZoneDatasourceOptions()).extracting(ZoneDatasourceOption::id)
                .containsExactlyInAnyOrder(ENCRYPTED_SOURCE, MINIO_SOURCE);
    }

    @Test
    void routesSamePhysicalNameByLogicalZoneIdAcrossAllFourSources() throws Exception {
        stubMinioObject("same.txt", bytes("minio"));
        put(PLAIN, "same.txt", bytes("plain"));
        put(LUKS, "same.txt", bytes("mounted-luks"));
        put(ENCRYPTED, "same.txt", bytes("encrypted"));

        assertThat(storage.listBuckets()).extracting(StorageBucketInfo::name)
                .containsExactlyInAnyOrder(PLAIN, LUKS, ENCRYPTED, MINIO);
        assertThat(contents(PLAIN, "same.txt")).isEqualTo("plain");
        assertThat(contents(LUKS, "same.txt")).isEqualTo("mounted-luks");
        assertThat(contents(ENCRYPTED, "same.txt")).isEqualTo("encrypted");
        assertThat(contents(MINIO, "same.txt")).isEqualTo("minio");
        assertThat(roots.resolve("plain").resolve(PHYSICAL).resolve("same.txt")).hasContent("plain");
        assertThat(roots.resolve("mounted-luks").resolve(PHYSICAL).resolve("same.txt")).hasContent("mounted-luks");
        assertThat(router().supportsPresignedUrl(MINIO)).isTrue();
        assertThat(router().supportsPresignedUrl(ENCRYPTED)).isFalse();
        assertThat(router().supportsTrash(MINIO)).isFalse();
        assertThat(router().supportsTrash(LUKS)).isTrue();
    }

    @Test
    void requiresRegistrationBeforeAccessingPhysicalBuckets() throws Exception {
        stubMinioObject("legacy.txt", bytes("legacy"));
        assertThatThrownBy(() -> read(PHYSICAL, "legacy.txt")).isInstanceOf(StorageException.class);
        zones.deleteById(MINIO);
        zones.flush();

        assertThat(storage.bucketExists(PHYSICAL)).isFalse();
        assertThatThrownBy(() -> read(PHYSICAL, "legacy.txt"))
                .isInstanceOf(StorageException.class).hasMessageContaining("未登记");
        StorageZoneEntity imported = router().importExistingZones(MINIO_SOURCE, List.of(PHYSICAL)).get(0);
        assertThat(imported.getId()).isEqualTo(PHYSICAL);
        assertThat(contents(PHYSICAL, "legacy.txt")).isEqualTo("legacy");
        imported.setStatus("DISABLED");
        zones.saveAndFlush(imported);
        assertThatThrownBy(() -> read(PHYSICAL, "legacy.txt"))
                .isInstanceOf(StorageException.class).hasMessageContaining("未启用");
    }

    @Test
    void readsReadOnlyZonesAndSourcesButRejectsWritesAndMoves() throws IOException {
        put(PLAIN, "original.txt", bytes("plain"));
        put(LUKS, "original.txt", bytes("mounted-luks"));
        trashFile(PLAIN, "trashed.txt", "not visible after marking the zone read-only");
        String trashId = routerTrash().listTrash(PLAIN).get(0).id();
        StorageZoneEntity plain = zones.findById(PLAIN).orElseThrow();
        plain.setReadOnly(true);
        zones.saveAndFlush(plain);
        StorageDatasourceEntity luks = datasources.findById(LUKS_SOURCE).orElseThrow();
        luks.setReadOnly(true);
        datasources.saveAndFlush(luks);
        registry.reloadDatasource(LUKS_SOURCE);

        for (String zone : List.of(PLAIN, LUKS)) {
            assertThatThrownBy(() -> put(zone, "new.txt", bytes("blocked"))).isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> storage.deleteObject(zone, "original.txt")).isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> storage.moveObject(zone, "original.txt", ENCRYPTED, "moved.txt"))
                    .isInstanceOf(StorageException.class);
            storage.copyObject(zone, "original.txt", ENCRYPTED, zone + ".txt");
        }
        assertThat(routerTrash().listTrash(PLAIN)).isEmpty();
        assertThat(router().supportsTrash(PLAIN)).isFalse();
        assertThatThrownBy(() -> routerTrash().purgeTrash(trashId)).isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> storage.createMultipartUpload(PLAIN, "denied", "text/plain", 1, 1))
                .isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> storage.getPresignedDownloadUrl(PLAIN, "original.txt", "original.txt", 60))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> storage.getPresignedUploadUrl(PLAIN, "denied", 60))
                .isInstanceOf(StorageException.class);
        assertThat(contents(PLAIN, "original.txt")).isEqualTo("plain");
        assertThat(contents(LUKS, "original.txt")).isEqualTo("mounted-luks");
        assertThat(contents(ENCRYPTED, PLAIN + ".txt")).isEqualTo("plain");
        assertThat(contents(ENCRYPTED, LUKS + ".txt")).isEqualTo("mounted-luks");
        assertThat(storage.objectExists(ENCRYPTED, "moved.txt")).isFalse();
    }

    @Test
    void createsMatchingNamesAcrossSourcesButRejectsSameSourceConflictsBeforeCreatingStorage() {
        StorageZoneEntity plain = router().createZone(PLAIN_SOURCE, "共享文档", "team-docs", "说明", true);
        StorageZoneEntity encrypted = router().createZone(ENCRYPTED_SOURCE, "共享文档", "team-docs", null, false);

        assertThat(plain.getId()).isNotEqualTo(encrypted.getId());
        assertThat(plain.getId()).isNotEqualTo("team-docs");
        assertThat(plain.isReadOnly()).isTrue();
        assertThat(plain.getDescription()).isEqualTo("说明");
        assertThatThrownBy(() -> router().createZone(PLAIN_SOURCE, "共享文档", "other-docs", null, false))
                .isInstanceOf(StorageException.class).hasMessageContaining("名称");
        assertThat(registry.getProvider(PLAIN_SOURCE).bucketExists("other-docs")).isFalse();
        assertThatThrownBy(() -> router().createZone(PLAIN_SOURCE, "另一区", "team-docs", null, false))
                .isInstanceOf(StorageException.class).hasMessageContaining("物理");
    }

    @Test
    void derivesSafePhysicalNameFromDisplayNameWhenOmitted() {
        StorageZoneEntity zone = router().createZone(PLAIN_SOURCE, "../Project 项目 文档", null, null, false);

        assertThat(zone.getName()).isEqualTo("../Project 项目 文档");
        assertThat(zone.getPhysicalName()).matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]");
        assertThat(roots.resolve("plain").resolve(zone.getPhysicalName())).isDirectory();
        assertThat(storage.bucketExists(zone.getId())).isTrue();
    }

    @Test
    void keepsPortableDisplayNameAsPhysicalNameWhenOmitted() {
        StorageZoneEntity zone = router().createZone(PLAIN_SOURCE, "team-docs", null, null, false);

        assertThat(zone.getPhysicalName()).isEqualTo("team-docs");
    }

    @Test
    void doesNotUseWindowsDeviceNameForOmittedPhysicalName() {
        StorageZoneEntity zone = router().createZone(PLAIN_SOURCE, "con.docs", null, null, false);

        assertThat(zone.getPhysicalName()).isNotEqualTo("con.docs");
        assertThat(roots.resolve("plain").resolve(zone.getPhysicalName())).isDirectory();
    }

    @Test
    void legacyFileServiceCreationSelectsDefaultDatasourceAndReturnsNewLogicalId() {
        FileService files = new FileService(storage, mock(ConfigService.class));

        BucketInfo created = files.createBucket("legacy-request");

        assertThat(created.getName()).isEqualTo(created.getZoneId()).isNotEqualTo("legacy-request");
        assertThat(created.getDisplayName()).isEqualTo("legacy-request");
        assertThat(created.getPhysicalName()).isEqualTo("legacy-request");
        assertThat(created.getDatasourceId()).isEqualTo(MINIO_SOURCE);
        assertThat(created.getDatasourceType()).isEqualTo("MINIO");
        assertThat(zones.findById(created.getZoneId())).isPresent();
    }

    @Test
    void listsRegisteredMetadataUsingLogicalIdsWithoutResurrectingStalePermissionBindings() {
        FileService files = new FileService(storage, mock(ConfigService.class));
        BucketInfo created = files.createBucket(PLAIN_SOURCE, "团队文档", "documents", "放项目资料", true);

        List<BucketInfo> listed = files.listBuckets(List.of("stale-zone-id", created.getZoneId()), "name", "asc");

        assertThat(listed).singleElement().satisfies(zone -> {
            assertThat(zone.getName()).isEqualTo(created.getZoneId());
            assertThat(zone.getDisplayName()).isEqualTo("团队文档");
            assertThat(zone.getPhysicalName()).isEqualTo("documents");
            assertThat(zone.getDatasourceId()).isEqualTo(PLAIN_SOURCE);
            assertThat(zone.getDatasourceName()).isEqualTo(PLAIN_SOURCE);
            assertThat(zone.getDatasourceType()).isEqualTo("FS");
            assertThat(zone.getDescription()).isEqualTo("放项目资料");
            assertThat(zone.isReadOnly()).isTrue();
        });
    }

    @Test
    void detachesEncryptedZoneWithoutDeletingDataAndReimportsUnderANewId() throws Exception {
        put(ENCRYPTED, "keep.txt", bytes("preserve encrypted metadata and blob"));

        router().deleteZone(ENCRYPTED, true);

        assertThat(zones.findById(ENCRYPTED)).isEmpty();
        assertThat(storage.bucketExists(ENCRYPTED)).isFalse();
        assertThat(storage.bucketExists(PHYSICAL)).isFalse();
        assertThat(registry.getProvider(ENCRYPTED_SOURCE).bucketExists(PHYSICAL)).isTrue();
        StorageZoneEntity imported = router().importZones(ENCRYPTED_SOURCE, List.of(
                new ImportZoneItem(PHYSICAL, "Imported archive", "imported", false))).get(0);
        assertThat(imported.getId()).isNotIn(ENCRYPTED, PHYSICAL);
        assertThat(imported.getName()).isEqualTo("Imported archive");
        assertThat(contents(imported.getId(), "keep.txt")).isEqualTo("preserve encrypted metadata and blob");
    }

    @Test
    void removesPhysicalFilesystemZoneAndTrashOnDefaultDelete() {
        FileService files = new FileService(storage, mock(ConfigService.class));
        put(PLAIN, "docs/one.txt", bytes("active data"));
        trashFile(PLAIN, "deleted.txt", "old trash");

        files.deleteBucket(PLAIN);

        assertThat(zones.findById(PLAIN)).isEmpty();
        assertThat(registry.getProvider(PLAIN_SOURCE).bucketExists(PHYSICAL)).isFalse();
        assertThat(((TrashCapableProvider) registry.getProvider(PLAIN_SOURCE)).listTrash(PHYSICAL)).isEmpty();
    }

    @Test
    void removesTrashBeforeDroppingARegistrationWhosePhysicalDirectoryIsGone() throws IOException {
        trashFile(PLAIN, "trashed.txt", "orphaned trash");
        Path plainRoot = roots.resolve("plain");
        Files.move(plainRoot.resolve(PHYSICAL), plainRoot.resolve("moved-away"));
        var provider = (TrashCapableProvider) registry.getProvider(PLAIN_SOURCE);
        assertThat(provider.listTrash(PHYSICAL)).hasSize(1);

        router().deleteZone(PLAIN, false);

        assertThat(zones.findById(PLAIN)).isEmpty();
        assertThat(provider.listTrash(PHYSICAL)).isEmpty();
    }

    @Test
    void doesNotImportAnAliasForAnAlreadyRegisteredFilesystemDirectory() {
        String alias = PHYSICAL.toUpperCase(java.util.Locale.ROOT);
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(roots.resolve("plain").resolve(alias)),
                "requires a case-insensitive filesystem");

        assertThatThrownBy(() -> router().importZones(PLAIN_SOURCE, List.of(
                new ImportZoneItem(alias, "Alias", null, false))))
                .hasMessageContaining("扫描");
        assertThat(zones.findAllByDatasourceId(PLAIN_SOURCE)).extracting(StorageZoneEntity::getId)
                .containsExactly(PLAIN);
    }

    @Test
    void rejectsDetachWhenTrashWouldBecomeOrphaned() {
        trashFile(PLAIN, "trashed.txt", "still recoverable");

        assertThatThrownBy(() -> router().deleteZone(PLAIN, true))
                .isInstanceOf(StorageException.class).hasMessageContaining("回收站");
        assertThat(storage.bucketExists(PLAIN)).isTrue();
        assertThat(routerTrash().listTrash(PLAIN)).hasSize(1);
    }

    @Test
    void copiesAndMovesFilesAndDirectoriesWithinOneSource() throws IOException {
        String archive = router().createZone(PLAIN_SOURCE, "archive", "archive", null, false).getId();
        put(PLAIN, "file.bin", bytes("file-content"));
        put(PLAIN, "docs/sub/file.txt", bytes("nested-content"));
        put(PLAIN, "docs/empty/", new byte[0]);

        storage.copyObject(PLAIN, "file.bin", archive, "copied.bin");
        storage.copyObject(PLAIN, "docs/", archive, "copied/");
        assertThat(contents(archive, "copied.bin")).isEqualTo("file-content");
        assertThat(contents(archive, "copied/sub/file.txt")).isEqualTo("nested-content");
        assertThat(storage.objectExists(archive, "copied/empty/")).isTrue();

        storage.moveObject(PLAIN, "file.bin", archive, "moved.bin");
        storage.moveObject(PLAIN, "docs/", archive, "moved/");
        assertThat(contents(archive, "moved.bin")).isEqualTo("file-content");
        assertThat(contents(archive, "moved/sub/file.txt")).isEqualTo("nested-content");
        assertThat(storage.objectExists(archive, "moved/empty/")).isTrue();
        assertThat(storage.objectExists(PLAIN, "file.bin")).isFalse();
        assertThat(storage.objectExists(PLAIN, "docs/")).isFalse();
    }

    @Test
    void streamsAcrossProvidersAndMovesOnlyAfterCopyingFilesAndDirectoryChildren() throws Exception {
        byte[] payload = new byte[400_000];
        new Random(17L).nextBytes(payload);
        AtomicBoolean closed = stubMinioObject("remote.bin", payload);
        put(PLAIN, "docs/sub/file.txt", bytes("nested-content"));
        put(PLAIN, "docs/empty/", new byte[0]);

        storage.copyObject(MINIO, "remote.bin", ENCRYPTED, "remote-copy.bin");
        assertThat(closed).isTrue();
        assertThat(read(ENCRYPTED, "remote-copy.bin")).containsExactly(payload);
        assertThat(storage.statObject(ENCRYPTED, "remote-copy.bin").contentType()).isEqualTo("application/x-routing-test");
        storage.moveObject(ENCRYPTED, "remote-copy.bin", LUKS, "remote-move.bin");
        assertThat(read(LUKS, "remote-move.bin")).containsExactly(payload);
        assertThat(storage.objectExists(ENCRYPTED, "remote-copy.bin")).isFalse();

        storage.copyObject(PLAIN, "docs/", ENCRYPTED, "copied/");
        assertThat(contents(ENCRYPTED, "copied/sub/file.txt")).isEqualTo("nested-content");
        assertThat(storage.objectExists(ENCRYPTED, "copied/empty/")).isTrue();
        assertThat(contents(PLAIN, "docs/sub/file.txt")).isEqualTo("nested-content");
        storage.moveObject(PLAIN, "docs/", LUKS, "moved/");
        assertThat(contents(LUKS, "moved/sub/file.txt")).isEqualTo("nested-content");
        assertThat(storage.objectExists(LUKS, "moved/empty/")).isTrue();
        assertThat(storage.objectExists(PLAIN, "docs/")).isFalse();
    }

    @Test
    void keepsEverySourceObjectWhenAChildWriteToTheTargetFails() throws IOException {
        put(PLAIN, "docs/a.txt", bytes("first child"));
        put(PLAIN, "docs/sub/b.txt", bytes("second child"));
        put(LUKS, "archive/sub", bytes("file blocks a target directory"));

        assertThatThrownBy(() -> storage.moveObject(PLAIN, "docs/", LUKS, "archive/"))
                .isInstanceOf(StorageException.class);

        assertThat(contents(PLAIN, "docs/a.txt")).isEqualTo("first child");
        assertThat(contents(PLAIN, "docs/sub/b.txt")).isEqualTo("second child");
        assertThat(contents(LUKS, "archive/sub")).isEqualTo("file blocks a target directory");
    }

    @Test
    void recognizesRawFsDirectoryWithoutATrailingSlashForCrossSourceMove() throws IOException {
        put(PLAIN, "docs/sub/file.txt", bytes("source file"));

        storage.moveObject(PLAIN, "docs", ENCRYPTED, "archive");

        assertThat(contents(ENCRYPTED, "archive/sub/file.txt")).isEqualTo("source file");
        assertThat(storage.objectExists(PLAIN, "docs/")).isFalse();
    }

    @Test
    void doesNotDeleteDirectoryContainingEntriesOmittedByTheRawFsListing() throws IOException {
        put(PLAIN, "docs/visible.txt", bytes("visible"));
        Path hidden = roots.resolve("plain").resolve(PHYSICAL).resolve("docs").resolve("legacy~1.txt");
        Files.writeString(hidden, "written outside the application");
        assertThat(storage.listObjects(PLAIN, "docs/", true)).extracting(item -> item.objectName())
                .doesNotContain("docs/legacy~1.txt");

        assertThatThrownBy(() -> storage.moveObject(PLAIN, "docs/", LUKS, "archive/"))
                .isInstanceOf(StorageException.class);
        assertThat(hidden).hasContent("written outside the application");
        assertThat(contents(PLAIN, "docs/visible.txt")).isEqualTo("visible");
    }

    @Test
    void invalidConfigurationTakesOnlyItsOwnDatasourceOffline() throws Exception {
        put(PLAIN, "available.txt", bytes("plain"));
        put(ENCRYPTED, "available.txt", bytes("encrypted"));
        stubMinioObject("available.txt", bytes("minio"));
        Path invalidRoot = Files.writeString(roots.resolve("not-a-directory"), "not a directory");
        saveSource(LUKS_SOURCE, "FS", fsConfig(invalidRoot, 7));
        registry.reloadDatasource(LUKS_SOURCE);

        assertThatThrownBy(() -> put(LUKS, "unavailable.txt", bytes("unavailable")))
                .isInstanceOf(StorageException.class);
        assertThat(contents(PLAIN, "available.txt")).isEqualTo("plain");
        assertThat(contents(ENCRYPTED, "available.txt")).isEqualTo("encrypted");
        assertThat(contents(MINIO, "available.txt")).isEqualTo("minio");
        assertThat(storage.listBuckets()).extracting(StorageBucketInfo::name)
                .containsExactlyInAnyOrder(PLAIN, ENCRYPTED, MINIO);
    }

    @Test
    void paginatesAuthorizedTrashAcrossSourcesAndChecksPermissionsBeforeRestoreOrEmpty() throws IOException {
        trashFile(PLAIN, "report_%.txt", "plain report");
        trashFile(ENCRYPTED, "report_%.txt", "encrypted report");
        trashFile(LUKS, "report_%.txt", "hidden report");
        trashFile(PLAIN, "report_1.txt", "not a keyword match");
        grant(Map.of(PLAIN, Set.of(BucketAction.LIST_FILE, BucketAction.DELETE),
                ENCRYPTED, Set.of(BucketAction.LIST_FILE, BucketAction.UPLOAD)));

        PageResult<TrashItemDTO> first = trash.listItems(null, "REPORT_%", 1, 1);
        PageResult<TrashItemDTO> second = trash.listItems(null, "REPORT_%", 2, 1);
        assertThat(first.getTotal()).isEqualTo(2);
        assertThat(second.getTotal()).isEqualTo(2);
        assertThat(first.getItems()).hasSize(1);
        assertThat(second.getItems()).hasSize(1);
        List<TrashItemDTO> visible = Stream.concat(first.getItems().stream(), second.getItems().stream()).toList();
        assertThat(visible).extracting(item -> List.of(item.bucketName(), item.zoneName(), item.datasourceId(),
                        item.datasourceName()))
                .containsExactlyInAnyOrder(List.of(PLAIN, PHYSICAL, PLAIN_SOURCE, PLAIN_SOURCE),
                        List.of(ENCRYPTED, PHYSICAL, ENCRYPTED_SOURCE, ENCRYPTED_SOURCE));
        assertThat(visible).extracting(TrashItemDTO::originalKey).containsOnly("report_%.txt");
        assertThat(visible).extracting(TrashItemDTO::id).doesNotHaveDuplicates();
        assertThatThrownBy(() -> trash.listItems(LUKS, null, 1, 10)).isInstanceOf(SecurityException.class);

        String encryptedItem = visible.stream().filter(item -> ENCRYPTED.equals(item.bucketName()))
                .findFirst().orElseThrow().id();
        String hiddenItem = routerTrash().listTrash(LUKS).get(0).id();
        assertThatThrownBy(() -> trash.restoreItems(List.of(encryptedItem, hiddenItem), "ASK"))
                .isInstanceOf(SecurityException.class);
        assertThat(storage.objectExists(ENCRYPTED, "report_%.txt")).isFalse();
        assertThat(trash.restoreItems(List.of(encryptedItem), "ASK").restoredCount()).isEqualTo(1);
        assertThat(contents(ENCRYPTED, "report_%.txt")).isEqualTo("encrypted report");

        assertThatThrownBy(() -> trash.emptyTrash(LUKS)).isInstanceOf(SecurityException.class);
        assertThat(((Number) trash.emptyTrash(null).get("purgedCount")).longValue()).isEqualTo(2);
        assertThat(routerTrash().listTrash(null)).extracting(TrashEntry::zoneName).containsExactly(LUKS);
    }

    @Test
    void checksDuplicateRestoreTargetsBeforeMutatingAnyDatasourceWithAsk() {
        trashFile(PLAIN, "unique.txt", "plain");
        trashFile(ENCRYPTED, "duplicate.txt", "first version");
        trashFile(ENCRYPTED, "duplicate.txt", "second version");
        String unrelated = routerTrash().listTrash(PLAIN).get(0).id();
        List<String> ids = Stream.concat(Stream.of(unrelated),
                routerTrash().listTrash(ENCRYPTED).stream().map(TrashEntry::id)).toList();
        grant(Map.of(PLAIN, Set.of(BucketAction.DELETE), ENCRYPTED, Set.of(BucketAction.DELETE)));

        var response = trash.restoreItems(ids, "ASK");

        assertThat(response.restoredCount()).isZero();
        assertThat(response.conflicts()).hasSize(1);
        assertThat(storage.objectExists(PLAIN, "unique.txt")).isFalse();
        assertThat(routerTrash().listTrash(ENCRYPTED)).hasSize(2);
    }

    @Test
    void restoresAndPurgesHealthySourcesWhenAnotherSourceGoesOffline() throws IOException {
        trashFile(PLAIN, "restore.txt", "plain");
        trashFile(ENCRYPTED, "purge.txt", "encrypted");
        trashFile(LUKS, "offline.txt", "offline");
        String plainItem = routerTrash().listTrash(PLAIN).get(0).id();
        String encryptedItem = routerTrash().listTrash(ENCRYPTED).get(0).id();
        String offlineItem = routerTrash().listTrash(LUKS).get(0).id();
        Path offlineRoot = Files.writeString(roots.resolve("failed-luks-mount"), "not a directory");
        saveSource(LUKS_SOURCE, "FS", fsConfig(offlineRoot, 7));
        registry.reloadDatasource(LUKS_SOURCE);
        grant(Map.of(PLAIN, Set.of(BucketAction.DELETE), ENCRYPTED, Set.of(BucketAction.DELETE),
                LUKS, Set.of(BucketAction.DELETE)));

        assertThat(trash.restoreItems(List.of(offlineItem, plainItem), "ASK").restoredCount()).isEqualTo(1);
        assertThat(contents(PLAIN, "restore.txt")).isEqualTo("plain");
        assertThat(((Number) trash.purgeItems(List.of(offlineItem, encryptedItem)).get("purgedCount")).intValue())
                .isEqualTo(1);
        assertThat(routerTrash().listTrash(ENCRYPTED)).isEmpty();
    }

    @Test
    void garbageCollectionRespectsPerSourceRetentionAndKeepsActiveObjects() throws Exception {
        saveSource(PLAIN_SOURCE, "FS", fsConfig(roots.resolve("plain"), 0));
        registry.reloadDatasource(PLAIN_SOURCE);
        trashFile(PLAIN, "expired.txt", "expired");
        trashFile(LUKS, "retained.txt", "held by its retention window");
        trashFile(ENCRYPTED, "retained.txt", "encrypted retention");
        put(ENCRYPTED, "active.txt", bytes("not in trash"));

        trash.collectGarbage();

        assertThat(routerTrash().listTrash(null)).extracting(TrashEntry::zoneName)
                .containsExactlyInAnyOrder(LUKS, ENCRYPTED);
        routerTrash().collectGarbage(Instant.now().plus(8, ChronoUnit.DAYS), uploadId -> false);
        assertThat(routerTrash().listTrash(null)).isEmpty();
        assertThat(contents(ENCRYPTED, "active.txt")).isEqualTo("not in trash");
    }

    @Test
    void aggregatesFourDatasourceHealthEntriesWithoutExposingCredentials() throws Exception {
        var diagnostics = health.getHealth();
        assertThat(diagnostics.healthy()).isTrue();
        assertThat(diagnostics.datasources()).extracting(DatasourceHealthDTO::id)
                .containsExactlyInAnyOrder(PLAIN_SOURCE, LUKS_SOURCE, ENCRYPTED_SOURCE, MINIO_SOURCE);
        assertThat(diagnostics.datasources()).allSatisfy(source -> {
            assertThat(source.healthy()).isTrue();
            assertThat(source.zoneCount()).isEqualTo(1);
        });
        assertThat(diagnostics.datasources()).filteredOn(DatasourceHealthDTO::encryptionEnabled)
                .extracting(DatasourceHealthDTO::id).containsExactly(ENCRYPTED_SOURCE);
        assertThat(diagnostics.datasources()).filteredOn(DatasourceHealthDTO::defaultSource)
                .extracting(DatasourceHealthDTO::id).containsExactly(MINIO_SOURCE);
        assertThat(json.writeValueAsString(diagnostics))
                .doesNotContain(MINIO_ACCESS, MINIO_SECRET, ENCRYPTION_KEY, "enc:v1:", "configJson");

        when(minio.listBuckets()).thenThrow(new IOException("remote error: " + MINIO_ACCESS + ':' + MINIO_SECRET));
        var degraded = health.getHealth();
        assertThat(degraded.healthy()).isFalse();
        assertThat(degraded.datasources()).filteredOn(source -> !source.healthy())
                .extracting(DatasourceHealthDTO::id).containsExactly(MINIO_SOURCE);
        assertThat(json.writeValueAsString(degraded)).doesNotContain(MINIO_ACCESS, MINIO_SECRET, "remote error:");
    }

    private void trashFile(String zone, String key, String contents) {
        put(zone, key, bytes(contents));
        storage.deleteObject(zone, key);
    }

    private void grant(Map<String, Set<String>> bucketActions) {
        when(permissions.resolveByUsername("alice")).thenReturn(new PermissionSnapshot(1L, "alice", false,
                Set.of(), Set.of(), Set.of(PermissionCodes.API_FILE_BROWSE, PermissionCodes.API_FILE_OPERATE),
                bucketActions));
    }

    private TrashCapableProvider routerTrash() {
        return (TrashCapableProvider) storage;
    }

    private void addZone(String id, String datasourceId) {
        if (!registry.getProvider(datasourceId).bucketExists(PHYSICAL)) {
            registry.getProvider(datasourceId).createBucket(PHYSICAL);
        }
        zones.findByDatasourceIdAndPhysicalName(datasourceId, PHYSICAL).ifPresent(zone -> {
            zones.delete(zone);
            zones.flush();
        });
        StorageZoneEntity zone = new StorageZoneEntity();
        zone.setId(id);
        zone.setDatasourceId(datasourceId);
        zone.setName(PHYSICAL);
        zone.setPhysicalName(PHYSICAL);
        zone.setStatus("ACTIVE");
        zones.saveAndFlush(zone);
    }

    private Map<String, Object> fsConfig(Path root, int retentionDays) {
        return Map.of("rootDir", root.toString(), "minFreeSpaceBytes", 0, "trashRetentionDays", retentionDays);
    }

    private void saveSource(String id, String type, Map<String, Object> config) throws IOException {
        StorageDatasourceEntity datasource = new StorageDatasourceEntity();
        datasource.setId(id);
        datasource.setName(id);
        datasource.setType(type);
        datasource.setConfigJson(json.writeValueAsString(config));
        datasource.setEnabled(true);
        datasources.saveAndFlush(datasource);
    }

    private ZoneRoutingStorageProvider router() {
        return (ZoneRoutingStorageProvider) storage;
    }

    private void put(String zone, String key, byte[] payload) {
        storage.putObject(zone, key, new ByteArrayInputStream(payload), payload.length, "text/plain");
    }

    private byte[] read(String zone, String key) throws IOException {
        try (InputStream input = storage.getObject(zone, key, null, null)) {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            input.transferTo(result);
            return result.toByteArray();
        }
    }

    private String contents(String zone, String key) throws IOException {
        return new String(read(zone, key), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private AtomicBoolean stubMinioObject(String key, byte[] payload) throws Exception {
        Headers headers = new Headers.Builder().add("Content-Length", Integer.toString(payload.length))
                .add("Content-Type", "application/x-routing-test").add("ETag", "routing-test")
                .add("Last-Modified", "Fri, 09 Feb 2024 10:15:30 GMT").build();
        when(minio.statObject(argThat(args -> matches(args, key))))
                .thenReturn(new StatObjectResponse(headers, PHYSICAL, null, key));
        AtomicBoolean closed = new AtomicBoolean();
        when(minio.getObject(argThat(args -> matches(args, key)))).thenAnswer(invocation ->
                new GetObjectResponse(headers, PHYSICAL, null, key, new ByteArrayInputStream(payload)) {
                    @Override
                    public byte[] readAllBytes() {
                        throw new AssertionError("The router must not load the full source into a byte array");
                    }

                    @Override
                    public byte[] readNBytes(int length) throws IOException {
                        if (length > 128 * 1024) {
                            throw new AssertionError("The router must read the source in bounded chunks");
                        }
                        return super.readNBytes(length);
                    }

                    @Override
                    public void close() throws IOException {
                        super.close();
                        closed.set(true);
                    }
                });
        return closed;
    }

    private static boolean matches(ObjectArgs args, String key) {
        return args != null && PHYSICAL.equals(args.bucket()) && key.equals(args.object());
    }
}
