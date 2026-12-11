package com.lan4jn.file.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.entity.StorageObjectEntity;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false)
@ContextConfiguration(classes = MinioToLocalStorageMigrationTest.JpaConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MinioToLocalStorageMigrationTest {
    private static final String BUCKET = "files-bucket";
    private static final String OTHER_BUCKET = "other-bucket";
    private static final String EMPTY_BUCKET = "empty-bucket";
    private static final String DEFAULT_BUCKET = "default-bucket";
    private static final String CONTENT_TYPE = "text/plain";
    private static final String HELLO_SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
    private static final byte[] HELLO = bytes("hello");
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 1, 1, 0, 0);

    @TempDir
    static Path databaseDirectory;

    @TempDir
    Path storageRoot;

    @Autowired StorageBucketRepository buckets;
    @Autowired StorageObjectRepository objects;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;

    private final ObjectStorageProvider source = mock(ObjectStorageProvider.class);
    private LocalEncryptedStorageProvider target;

    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = StorageObjectEntity.class)
    @EnableJpaRepositories(basePackageClasses = StorageObjectRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {StorageBucketRepository.class, StorageObjectRepository.class}))
    static class JpaConfig {
    }

    @DynamicPropertySource
    static void useTemporarySqlite(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + databaseDirectory.resolve("migration.db"));
        registry.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        registry.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @BeforeEach
    void createProvider() {
        String databaseUrl = jdbc.execute((ConnectionCallback<String>) connection -> connection.getMetaData().getURL());
        assertThat(databaseUrl).isEqualTo("jdbc:sqlite:" + databaseDirectory.resolve("migration.db"));
        objects.deleteAllInBatch();
        buckets.deleteAllInBatch();
        StorageProperties.Local properties = new StorageProperties.Local();
        properties.setRootDir(storageRoot.toString());
        properties.setMinFreeSpaceBytes(0);
        properties.getEncryption().setEnabled(true);
        properties.getEncryption().setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        properties.getEncryption().setActiveKeyId("test");
        target = new LocalEncryptedStorageProvider(properties, DEFAULT_BUCKET,
                new MasterKeyRing(properties.getEncryption()), new ChunkedAesGcmCipher(),
                buckets, objects, transactionManager, new ObjectMapper());
        when(source.providerType()).thenReturn("minio");
        when(source.listBuckets()).thenReturn(List.of(new StorageBucketInfo(BUCKET, TIME),
                new StorageBucketInfo(OTHER_BUCKET, TIME), new StorageBucketInfo(EMPTY_BUCKET, TIME)));
    }

    @Test
    void copiesAllBucketsIncludingAnEmptyBucketWithEncryptedBlobsAndDirectoryMarkers() throws IOException {
        byte[] large = new byte[10 * 1024 * 1024];
        Arrays.fill(large, (byte) 7);
        StorageObjectSummary file = object(BUCKET, "业务/文档.txt", HELLO);
        StorageObjectSummary directory = object(BUCKET, "空目录/", new byte[0]);
        StorageObjectSummary emptyFile = object(BUCKET, "zero-byte.dat", new byte[0]);
        StorageObjectSummary largeFile = object(OTHER_BUCKET, "large.bin", large);
        when(source.getObject(OTHER_BUCKET, "large.bin", null, null)).thenAnswer(call -> new ByteArrayInputStream(large) {
            @Override
            public synchronized byte[] readAllBytes() {
                throw new AssertionError("源对象必须流式读取");
            }
        });
        list(BUCKET, file, directory, emptyFile);
        list(OTHER_BUCKET, largeFile);
        list(EMPTY_BUCKET);

        MigrationReport report = migrate(target, false, true, true);

        assertThat(report.failures()).isEmpty();
        assertThat(report.bucketsScanned()).isEqualTo(3);
        assertThat(report.bucketsCreated()).isEqualTo(3);
        assertThat(report.copied()).isEqualTo(4);
        assertThat(report.copiedBytes()).isEqualTo(10 * 1024 * 1024L + 5L);
        assertThat(target.listObjects(EMPTY_BUCKET, "", true)).isEmpty();
        assertThat(target.listObjects(BUCKET, "", true)).filteredOn(StorageObjectSummary::dir)
                .extracting(StorageObjectSummary::objectName).containsExactly("空目录/");
        StorageObjectStat stat = target.statObject(BUCKET, "业务/文档.txt");
        assertThat(stat.sha256()).isEqualTo(HELLO_SHA256);
        assertThat(stat.contentType()).isEqualTo(CONTENT_TYPE);
        assertThat(read(BUCKET, "业务/文档.txt")).isEqualTo(HELLO);
        assertThat(read(BUCKET, "zero-byte.dat")).isEmpty();
        assertThat(read(OTHER_BUCKET, "large.bin")).isEqualTo(large);
        assertThat(objects.findAll()).filteredOn(row -> !row.getFolder()).allSatisfy(row -> {
            assertThat(row.getEncryptionVersion()).isEqualTo(1);
            assertThat(row.getStoredSize()).isGreaterThan(row.getPlainSize());
        });
        try (Stream<Path> paths = Files.walk(storageRoot.resolve("blobs"))) {
            assertThat(paths.filter(Files::isRegularFile).map(path -> path.getFileName().toString()).toList())
                    .hasSize(3).allMatch(name -> name.endsWith(".enc"));
        }
    }

    @Test
    void onlyMigratesExplicitlyIncludedBucketsWithoutListingAllBuckets() {
        when(source.listBuckets()).thenThrow(new StorageException("缺少列举所有桶权限"));
        list(BUCKET, object(BUCKET, "wanted.txt", HELLO));
        list(OTHER_BUCKET, object(OTHER_BUCKET, "unwanted.txt", HELLO));

        MigrationReport report = migrate(target, false, true, true, BUCKET, BUCKET);

        assertThat(report.failures()).isEmpty();
        assertThat(report.bucketsScanned()).isEqualTo(1);
        assertThat(target.objectExists(BUCKET, "wanted.txt")).isTrue();
        assertThat(target.bucketExists(OTHER_BUCKET)).isFalse();
    }

    @Test
    void dryRunDoesNotCreateBucketsReplaceObjectsOrWriteAnyBlob() throws IOException {
        target.createBucket(BUCKET);
        put(target, BUCKET, "existing.txt", bytes("old"));
        list(BUCKET, object(BUCKET, "existing.txt", HELLO), object(BUCKET, "new.txt", HELLO));
        list(OTHER_BUCKET, object(OTHER_BUCKET, "child.txt", HELLO));
        when(source.getObject(BUCKET, "existing.txt", null, null)).thenThrow(new StorageException("不应读取源内容"));

        MigrationReport report = migrate(target, true, true, true, BUCKET, OTHER_BUCKET);

        assertThat(report.dryRun()).isTrue();
        assertThat(report.failures()).isEmpty();
        assertThat(report.plannedCopies()).isEqualTo(3);
        assertThat(report.plannedBytes()).isEqualTo(15);
        assertThat(report.copied()).isZero();
        assertThat(report.copiedBytes()).isZero();
        assertThat(report.bucketsCreated()).isZero();
        assertThat(target.bucketExists(OTHER_BUCKET)).isFalse();
        assertThat(target.objectExists(BUCKET, "new.txt")).isFalse();
        assertThat(read(BUCKET, "existing.txt")).isEqualTo(bytes("old"));
        assertThat(objects.count()).isEqualTo(1);
        try (Stream<Path> paths = Files.walk(storageRoot.resolve("blobs"))) {
            assertThat(paths.filter(Files::isRegularFile).count()).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsNonEmptySlashKeysAndDirectoryItemsBeforePlanningOrSkipping(boolean dryRun) throws IOException {
        target.createBucket(BUCKET);
        put(target, BUCKET, "slash-file/", new byte[0]);
        StorageObjectSummary slashKey = object(BUCKET, "slash-file/", HELLO);
        StorageObjectSummary directory = new StorageObjectSummary("directory-item", 5, true, TIME, "source-etag");
        list(BUCKET, slashKey, directory, object(BUCKET, "normal.txt", HELLO));

        MigrationReport report = migrate(target, dryRun, true, true, BUCKET);

        assertThat(report.failures()).hasSize(2).allSatisfy(failure -> {
            assertThat(failure.bucket()).isEqualTo(BUCKET);
            assertThat(failure.reason()).contains("目录", "非零字节");
        });
        assertThat(report.failures()).extracting(MigrationReport.Failure::key)
                .containsExactly("slash-file/", "directory-item");
        assertThat(report.skipped()).isZero();
        assertThat(report.plannedCopies()).isEqualTo(dryRun ? 1 : 0);
        assertThat(report.plannedBytes()).isEqualTo(dryRun ? 5 : 0);
        assertThat(report.copied()).isEqualTo(dryRun ? 0 : 1);
        assertThat(target.objectExists(BUCKET, "normal.txt")).isEqualTo(!dryRun);
        assertThat(target.objectExists(BUCKET, "directory-item/")).isFalse();
        assertThat(read(BUCKET, "slash-file/")).isEmpty();
    }

    @Test
    void skipsSameSizeFilesAndExistingDirectoriesOnRerun() throws IOException {
        target.createBucket(BUCKET);
        put(target, BUCKET, "existing.txt", bytes("world"));
        put(target, BUCKET, "dir/child.txt", HELLO);
        list(BUCKET, object(BUCKET, "existing.txt", HELLO), object(BUCKET, "dir/", new byte[0]));
        when(source.getObject(BUCKET, "existing.txt", null, null)).thenThrow(new StorageException("不应读取源内容"));
        when(source.getObject(BUCKET, "dir/", null, null)).thenThrow(new StorageException("不应读取目录"));

        MigrationReport report = migrate(target, false, true, true, BUCKET);

        assertThat(report.failures()).isEmpty();
        assertThat(report.copied()).isZero();
        assertThat(report.skipped()).isEqualTo(2);
        assertThat(read(BUCKET, "existing.txt")).isEqualTo(bytes("world"));
        assertThat(objects.count()).isEqualTo(2);
    }

    @Test
    void recordsSourceReadFailureContinuesAndCopiesOnlyMissingFileAfterRepair() throws IOException {
        list(BUCKET, object(BUCKET, "bad.txt", HELLO), object(BUCKET, "good.txt", HELLO));
        when(source.getObject(BUCKET, "bad.txt", null, null))
                .thenThrow(new StorageException("源端读取失败 bad-endpoint secret-value"));

        MigrationReport first = migrate(target, false, true, true, BUCKET);
        assertThat(first.copied()).isEqualTo(1);
        assertFailure(first, "bad.txt", "打开 MinIO 源对象");
        assertThat(first.failures().get(0).reason()).doesNotContain("bad-endpoint", "secret-value");
        assertThat(target.objectExists(BUCKET, "bad.txt")).isFalse();
        assertThat(read(BUCKET, "good.txt")).isEqualTo(HELLO);

        doAnswer(call -> new ByteArrayInputStream(HELLO)).when(source).getObject(BUCKET, "bad.txt", null, null);
        MigrationReport retried = migrate(target, false, true, true, BUCKET);
        assertThat(retried.failures()).isEmpty();
        assertThat(retried.copied()).isEqualTo(1);
        assertThat(retried.skipped()).isEqualTo(1);
        assertThat(read(BUCKET, "bad.txt")).isEqualTo(HELLO);
    }

    @Test
    void failedStatSha256VerificationClearsNewObjectSoEqualSizeDoesNotSkipTheRetry() throws IOException {
        list(BUCKET, object(BUCKET, "retry.txt", HELLO), object(BUCKET, "another.txt", HELLO));
        ObjectStorageProvider faulted = afterPut("retry.txt", () -> jdbc.update(
                "update storage_object set sha256 = ? where bucket_name = ? and object_key = ? and status = 'ACTIVE'",
                "0".repeat(64), BUCKET, "retry.txt"));

        MigrationReport first = migrate(faulted, false, true, true, BUCKET);
        assertFailure(first, "retry.txt", "SHA-256");
        assertThat(first.copied()).isEqualTo(1);
        assertThat(target.objectExists(BUCKET, "retry.txt")).isFalse();

        MigrationReport retried = migrate(target, false, true, true, BUCKET);
        assertThat(retried.failures()).isEmpty();
        assertThat(retried.copied()).isEqualTo(1);
        assertThat(retried.skipped()).isEqualTo(1);
        assertThat(read(BUCKET, "retry.txt")).isEqualTo(HELLO);
    }

    @Test
    void failsVerificationWhenReadbackHasDifferentPlaintextDespiteMatchingStat() {
        list(BUCKET, object(BUCKET, "readback.txt", HELLO));
        ObjectStorageProvider faulted = afterPut("readback.txt", () -> {
            put(target, BUCKET, "readback.txt", bytes("world"));
            jdbc.update("update storage_object set sha256 = ? where bucket_name = ? and object_key = ? and status = 'ACTIVE'",
                    HELLO_SHA256, BUCKET, "readback.txt");
        });

        MigrationReport report = migrate(faulted, false, true, true, BUCKET);

        assertFailure(report, "readback.txt", "回读");
        assertThat(report.copied()).isZero();
        assertThat(target.objectExists(BUCKET, "readback.txt")).isFalse();
    }

    @Test
    void preexistingTargetIsNotDeletedOnVerificationFailureAndCanBeRepairedWithSkipDisabled() throws IOException {
        target.createBucket(BUCKET);
        put(target, BUCKET, "replace.txt", bytes("previous content"));
        list(BUCKET, object(BUCKET, "replace.txt", HELLO));
        ObjectStorageProvider faulted = afterPut("replace.txt", () -> jdbc.update(
                "update storage_object set plain_size = ? where bucket_name = ? and object_key = ? and status = 'ACTIVE'",
                3, BUCKET, "replace.txt"));

        MigrationReport first = migrate(faulted, false, true, true, BUCKET);
        assertFailure(first, "replace.txt", "大小");
        assertThat(first.failures().get(0).reason())
                .contains("原版本已移入回收站", "新版本仍占用原键", "未自动删除", "skip-existing=false", "从回收站恢复");
        assertThat(objects.findAll()).filteredOn(row -> "ACTIVE".equals(row.getStatus()))
                .extracting(StorageObjectEntity::getObjectKey).containsExactly("replace.txt");
        assertThat(objects.findAll()).filteredOn(row -> "TRASHED".equals(row.getStatus())).singleElement()
                .satisfies(row -> {
                    assertThat(row.getOriginalKey()).isEqualTo("replace.txt");
                    assertThat(row.getPlainSize()).isEqualTo(16L);
                });

        // Force a repair even when target metadata says the object is already the right size.
        jdbc.update("update storage_object set plain_size = ? where bucket_name = ? and object_key = ? and status = 'ACTIVE'",
                HELLO.length, BUCKET, "replace.txt");
        MigrationReport retried = migrate(target, false, true, false, BUCKET);
        assertThat(retried.failures()).isEmpty();
        assertThat(retried.copied()).isEqualTo(1);
        assertThat(read(BUCKET, "replace.txt")).isEqualTo(HELLO);
    }

    @Test
    void failedMarkerVerificationDoesNotDeleteExistingImplicitDirectoryChildren() throws IOException {
        target.createBucket(BUCKET);
        put(target, BUCKET, "implicit/child.txt", HELLO);
        list(BUCKET, object(BUCKET, "implicit/", new byte[0]));
        ObjectStorageProvider faulted = afterPut("implicit/", () -> jdbc.update(
                "update storage_object set sha256 = ? where bucket_name = ? and object_key = ? and status = 'ACTIVE'",
                "0".repeat(64), BUCKET, "implicit/"));

        MigrationReport report = migrate(faulted, false, true, false, BUCKET);

        assertFailure(report, "implicit/", "SHA-256");
        assertThat(report.failures().get(0).reason()).contains("已有目录内容", "未自动删除", "skip-existing=false")
                .doesNotContain("原版本已移入回收站");
        assertThat(objects.findAll()).allSatisfy(row -> assertThat(row.getStatus()).isEqualTo("ACTIVE"));
        assertThat(read(BUCKET, "implicit/child.txt")).isEqualTo(HELLO);
    }

    @Test
    void verificationCanBeDisabled() throws IOException {
        list(BUCKET, object(BUCKET, "no-verify.txt", HELLO));
        ObjectStorageProvider faulted = afterPut("no-verify.txt", () -> jdbc.update(
                "update storage_object set sha256 = ? where bucket_name = ? and object_key = ? and status = 'ACTIVE'",
                "0".repeat(64), BUCKET, "no-verify.txt"));

        MigrationReport report = migrate(faulted, false, false, true, BUCKET);

        assertThat(report.failures()).isEmpty();
        assertThat(report.copied()).isEqualTo(1);
        assertThat(read(BUCKET, "no-verify.txt")).isEqualTo(HELLO);
    }

    private MigrationReport migrate(ObjectStorageProvider destination, boolean dryRun, boolean verify,
                                    boolean skipExisting, String... include) {
        MigrationOptions options = new MigrationOptions(dryRun, skipExisting, verify, List.of(include));
        return MinioToLocalStorageMigration.migrate(source, destination, options);
    }

    private void list(String bucket, StorageObjectSummary... summaries) {
        when(source.listObjects(bucket, "", true)).thenReturn(List.of(summaries));
    }

    private StorageObjectSummary object(String bucket, String key, byte[] value) {
        when(source.statObject(bucket, key)).thenReturn(
                new StorageObjectStat(key, value.length, CONTENT_TYPE, "source-etag", TIME, null));
        when(source.getObject(bucket, key, null, null)).thenAnswer(call -> new ByteArrayInputStream(value));
        // MinIO recursive listings return slash-suffixed uploaded markers as actual objects (dir=false).
        return new StorageObjectSummary(key, value.length, false, TIME, "source-etag");
    }

    private ObjectStorageProvider afterPut(String key, Runnable fault) {
        ObjectStorageProvider intercept = mock(ObjectStorageProvider.class, delegatesTo(target));
        doAnswer(call -> {
            target.putObject(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                    call.getArgument(3), call.getArgument(4));
            fault.run();
            return null;
        }).when(intercept).putObject(eq(BUCKET), eq(key), any(InputStream.class), anyLong(), nullable(String.class));
        return intercept;
    }

    private static void assertFailure(MigrationReport report, String key, String reason) {
        assertThat(report.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.bucket()).isEqualTo(BUCKET);
            assertThat(failure.key()).isEqualTo(key);
            assertThat(failure.reason()).contains(reason);
        });
    }

    private byte[] read(String bucket, String key) throws IOException {
        try (InputStream stream = target.getObject(bucket, key, null, null)) {
            return stream.readAllBytes();
        }
    }

    private static void put(ObjectStorageProvider provider, String bucket, String key, byte[] value) {
        provider.putObject(bucket, key, new ByteArrayInputStream(value), value.length, CONTENT_TYPE);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
