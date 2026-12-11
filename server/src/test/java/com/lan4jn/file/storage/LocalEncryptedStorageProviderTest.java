package com.lan4jn.file.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.entity.StorageBucketEntity;
import com.lan4jn.file.entity.StorageObjectEntity;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(showSql = false)
@ContextConfiguration(classes = LocalEncryptedStorageProviderTest.JpaConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext
@Execution(ExecutionMode.SAME_THREAD)
// Provider operations must commit or roll back in their own transactions, not join a test transaction.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LocalEncryptedStorageProviderTest {

    private static final String DEFAULT_BUCKET = "default-bucket";
    private static final String OTHER_BUCKET = "other-bucket";
    private static final String CONTENT_TYPE = "application/x-storage-test";
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final int RETENTION_DAYS = 3;
    private static final int HEADER_SIZE = 32;
    private static final int GCM_TAG_SIZE = 16;
    private static final String PAYLOAD_MARKER = "local-storage-test: recognizable plaintext payload!";

    @TempDir
    static Path databaseDirectory;

    @TempDir
    Path storageRoot;

    private final StorageBucketRepository buckets;
    private final StorageObjectRepository objects;
    private final PlatformTransactionManager tx;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final ChunkedAesGcmCipher cipher = new ChunkedAesGcmCipher();

    private StorageProperties.Local properties;
    private MasterKeyRing keyRing;
    private LocalEncryptedStorageProvider provider;

    @Autowired
    LocalEncryptedStorageProviderTest(StorageBucketRepository buckets, StorageObjectRepository objects,
                                      PlatformTransactionManager tx, JdbcTemplate jdbc) {
        this.buckets = buckets;
        this.objects = objects;
        this.tx = tx;
        this.jdbc = jdbc;
    }

    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = StorageObjectEntity.class)
    @EnableJpaRepositories(basePackageClasses = StorageObjectRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {StorageBucketRepository.class, StorageObjectRepository.class}))
    static class JpaConfig {
    }

    @DynamicPropertySource
    static void useTemporarySqlite(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + databaseDirectory.resolve("storage.db"));
        registry.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        registry.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @BeforeEach
    void createProvider() {
        objects.deleteAllInBatch();
        buckets.deleteAllInBatch();
        properties = localProperties(true, 0);
        keyRing = new MasterKeyRing(properties.getEncryption());
        provider = restartProvider();
    }

    @Test
    void persistsBucketCreationAndDeletionAndRejectsDeletionWhileObjectsAreActive() throws IOException {
        assertThat(provider.bucketExists(DEFAULT_BUCKET)).isTrue();
        assertThat(provider.bucketExists(OTHER_BUCKET)).isFalse();
        provider.createBucket(OTHER_BUCKET);

        LocalEncryptedStorageProvider restarted = restartProvider();
        assertThat(restarted.listBuckets()).extracting(StorageBucketInfo::name)
                .containsExactlyInAnyOrder(DEFAULT_BUCKET, OTHER_BUCKET);
        assertThat(restarted.listBuckets()).allSatisfy(bucket -> assertThat(bucket.creationDate()).isNotNull());
        assertThat(buckets.findAll()).extracting(StorageBucketEntity::getBucketName)
                .containsExactlyInAnyOrder(DEFAULT_BUCKET, OTHER_BUCKET);

        restarted.deleteBucket(OTHER_BUCKET);
        assertThat(provider.bucketExists(OTHER_BUCKET)).isFalse();
        assertThat(buckets.findAllByStatus("ACTIVE")).extracting(StorageBucketEntity::getBucketName)
                .containsExactly(DEFAULT_BUCKET);
        assertThat(buckets.findById(OTHER_BUCKET).orElseThrow().getStatus()).isEqualTo("DELETED");

        provider.createBucket(OTHER_BUCKET);
        byte[] content = payload(12, 1);
        put(OTHER_BUCKET, "active.bin", content);
        assertThatThrownBy(() -> provider.deleteBucket(OTHER_BUCKET)).isInstanceOf(StorageException.class);
        assertThat(restarted.bucketExists(OTHER_BUCKET)).isTrue();
        assertThat(read(restarted, OTHER_BUCKET, "active.bin", null, null)).isEqualTo(content);

        provider.deleteObject(OTHER_BUCKET, "active.bin");
        provider.deleteBucket(OTHER_BUCKET);
        assertThat(restarted.bucketExists(OTHER_BUCKET)).isFalse();
    }

    @Test
    void rejectsDuplicateBucketAndObjectKeyAtTheSqliteLayer() {
        byte[] content = payload(12, 51);
        put(DEFAULT_BUCKET, "first.bin", content);
        put(DEFAULT_BUCKET, "second.bin", content);
        provider.createBucket(OTHER_BUCKET);
        put(OTHER_BUCKET, "first.bin", content);

        assertThatThrownBy(() -> jdbc.update(
                "update storage_object set object_key = ? where bucket_name = ? and object_key = ?",
                "first.bin", DEFAULT_BUCKET, "second.bin"))
                .rootCause().isInstanceOfSatisfying(SQLiteException.class,
                        cause -> assertThat(cause.getResultCode()).isEqualTo(SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE));
        assertThat(provider.objectExists(DEFAULT_BUCKET, "second.bin")).isTrue();
        assertThat(provider.objectExists(OTHER_BUCKET, "first.bin")).isTrue();
    }

    @Test
    void deletingMissingFileDoesNotTrashSameNameVirtualDirectory() {
        put(DEFAULT_BUCKET, "reports/report.bin", payload(20, 52));

        provider.deleteObject(DEFAULT_BUCKET, "reports");

        assertThat(provider.objectExists(DEFAULT_BUCKET, "reports/report.bin")).isTrue();
        assertThat(objects.findAll()).allSatisfy(row -> assertThat(row.getStatus()).isEqualTo("ACTIVE"));
    }

    @Test
    void encryptsOnDiskAndReturnsPlaintextMetadataFullDownloadAndCrossChunkRange() throws IOException {
        byte[] content = payload(2 * CHUNK_SIZE + 19, 2);
        put(DEFAULT_BUCKET, "reports/report.bin", content);

        LocalEncryptedStorageProvider restarted = restartProvider();
        StorageObjectStat stat = restarted.statObject(DEFAULT_BUCKET, "reports/report.bin");
        assertThat(stat.objectName()).isEqualTo("reports/report.bin");
        assertThat(stat.size()).isEqualTo(content.length);
        assertThat(stat.contentType()).isEqualTo(CONTENT_TYPE);
        assertThat(stat.sha256()).isEqualTo(sha256(content));
        assertThat(stat.etag()).isEqualTo(sha256(content));
        assertThat(stat.lastModified()).isNotNull();
        assertThat(read(restarted, DEFAULT_BUCKET, stat.objectName(), null, null)).isEqualTo(content);
        assertThat(read(restarted, DEFAULT_BUCKET, stat.objectName(), CHUNK_SIZE - 5L, 13L))
                .isEqualTo(Arrays.copyOfRange(content, CHUNK_SIZE - 5, CHUNK_SIZE + 8));
        assertThat(read(restarted, DEFAULT_BUCKET, stat.objectName(), 2L * CHUNK_SIZE, null))
                .isEqualTo(Arrays.copyOfRange(content, 2 * CHUNK_SIZE, content.length));
        assertThatThrownBy(() -> read(restarted, DEFAULT_BUCKET, stat.objectName(), (long) content.length + 1, 1L))
                .isInstanceOf(StorageException.class);

        byte[] stored = readOnlyBlob();
        assertEncryptedHeader(stored);
        assertThat(stored).hasSize(HEADER_SIZE + content.length + 3 * GCM_TAG_SIZE);
        assertNoPlaintextMarker(regularFiles(storageRoot));
        StorageHealth health = restarted.healthCheck();
        assertThat(restarted.providerType()).isEqualTo("local");
        assertThat(health.providerType()).isEqualTo("local");
        assertThat(health.healthy()).isTrue();
        assertThat(health.encryptionEnabled()).isTrue();
        assertThat(health.totalSpaceBytes()).isPositive();
        assertThat(health.usableSpaceBytes()).isBetween(0L, health.totalSpaceBytes());
    }

    @Test
    void copiesShareOneBlobUntilTheSourceIsOverwritten() throws IOException {
        provider.createBucket(OTHER_BUCKET);
        byte[] original = payload(113, 3);
        byte[] replacement = payload(137, 4);
        put(DEFAULT_BUCKET, "source.bin", original);
        provider.copyObject(DEFAULT_BUCKET, "source.bin", OTHER_BUCKET, "copy.bin");

        String sourceBlob = activeBlob(DEFAULT_BUCKET, "source.bin");
        assertThat(sourceBlob).isNotBlank();
        assertThat(objects.findAll()).extracting(StorageObjectEntity::getBlobId).containsExactly(sourceBlob, sourceBlob);
        assertThat(blobFiles()).hasSize(1);
        put(DEFAULT_BUCKET, "source.bin", replacement);

        assertThat(activeBlob(DEFAULT_BUCKET, "source.bin")).isNotEqualTo(activeBlob(OTHER_BUCKET, "copy.bin"));
        assertThat(blobFiles()).hasSize(2);
        assertThat(read(provider, DEFAULT_BUCKET, "source.bin", null, null)).isEqualTo(replacement);
        assertThat(read(provider, OTHER_BUCKET, "copy.bin", null, null)).isEqualTo(original);
        provider.deleteObject(DEFAULT_BUCKET, "source.bin");
        assertThat(read(provider, OTHER_BUCKET, "copy.bin", null, null)).isEqualTo(original);
    }

    @Test
    void listsLiteralPrefixBoundariesAndCollapsesChildrenForNonRecursiveListing() {
        put(DEFAULT_BUCKET, "letters%_/direct.bin", payload(10, 1));
        put(DEFAULT_BUCKET, "letters%_/child/deep.bin", payload(10, 2));
        put(DEFAULT_BUCKET, "lettersXY/direct.bin", payload(10, 3));
        put(DEFAULT_BUCKET, "letters%_extra/direct.bin", payload(10, 4));
        put(DEFAULT_BUCKET, "Letters%_/direct.bin", payload(10, 5));

        assertThat(provider.listObjects(DEFAULT_BUCKET, "letters%_/", true))
                .extracting(StorageObjectSummary::objectName)
                .containsExactlyInAnyOrder("letters%_/direct.bin", "letters%_/child/deep.bin");
        assertThat(provider.listObjects(DEFAULT_BUCKET, "letters%_/", false)).hasSize(2)
                .anySatisfy(entry -> {
                    assertThat(entry.objectName()).isEqualTo("letters%_/child/");
                    assertThat(entry.dir()).isTrue();
                }).anySatisfy(entry -> {
                    assertThat(entry.objectName()).isEqualTo("letters%_/direct.bin");
                    assertThat(entry.dir()).isFalse();
                });
    }

    @Test
    void renamesThenMovesADirectoryWithoutRewritingBlobsOrTouchingItsPrefixNeighbor() throws IOException {
        assertThat(provider.supportsAtomicNamespaceOps()).isTrue();
        provider.createBucket(OTHER_BUCKET);
        byte[] first = payload(11, 1);
        byte[] second = payload(11, 2);
        put(DEFAULT_BUCKET, "dir/", new byte[0]);
        put(DEFAULT_BUCKET, "dir/a.bin", first);
        put(DEFAULT_BUCKET, "dir/child/b.bin", second);
        put(DEFAULT_BUCKET, "directory/c.bin", payload(11, 3));
        String nestedBlob = activeBlob(DEFAULT_BUCKET, "dir/child/b.bin");
        List<Path> blobs = blobFiles();

        provider.renameObject(DEFAULT_BUCKET, "dir/", "renamed/");
        assertThat(provider.listObjects(DEFAULT_BUCKET, "dir/", true)).isEmpty();
        assertThat(provider.listObjects(DEFAULT_BUCKET, "renamed/", true)).extracting(StorageObjectSummary::objectName)
                .containsExactlyInAnyOrder("renamed/", "renamed/a.bin", "renamed/child/b.bin");
        provider.moveObject(DEFAULT_BUCKET, "renamed/", OTHER_BUCKET, "moved/");

        LocalEncryptedStorageProvider restarted = restartProvider();
        assertThat(restarted.listObjects(DEFAULT_BUCKET, "", true)).extracting(StorageObjectSummary::objectName)
                .containsExactly("directory/c.bin");
        assertThat(restarted.listObjects(OTHER_BUCKET, "", true)).extracting(StorageObjectSummary::objectName)
                .containsExactlyInAnyOrder("moved/", "moved/a.bin", "moved/child/b.bin");
        assertThat(read(restarted, OTHER_BUCKET, "moved/a.bin", null, null)).isEqualTo(first);
        assertThat(read(restarted, OTHER_BUCKET, "moved/child/b.bin", null, null)).isEqualTo(second);
        assertThat(activeBlob(OTHER_BUCKET, "moved/child/b.bin")).isEqualTo(nestedBlob);
        assertThat(blobFiles()).containsExactlyElementsOf(blobs);
    }

    @Test
    void directoryRenameAndMoveConflictsDoNotPartiallyChangeCommittedRows() throws IOException {
        provider.createBucket(OTHER_BUCKET);
        put(DEFAULT_BUCKET, "source/a.bin", payload(11, 1));
        put(DEFAULT_BUCKET, "source/z.bin", payload(11, 2));
        put(DEFAULT_BUCKET, "target/z.bin", payload(11, 3));
        byte[] occupied = payload(11, 4);
        put(OTHER_BUCKET, "target/z.bin", occupied);
        Map<String, String> before = activeNamespace();
        List<Path> blobs = blobFiles();

        assertThatThrownBy(() -> provider.renameObject(DEFAULT_BUCKET, "source/", "target/"))
                .isInstanceOf(StorageException.class);
        assertThat(activeNamespace()).isEqualTo(before);
        assertThatThrownBy(() -> provider.moveObject(DEFAULT_BUCKET, "source/", OTHER_BUCKET, "target/"))
                .isInstanceOf(StorageException.class);
        assertThat(activeNamespace()).isEqualTo(before);
        assertThat(objects.count()).isEqualTo(before.size());
        assertThat(blobFiles()).containsExactlyElementsOf(blobs);
        assertThat(read(restartProvider(), OTHER_BUCKET, "target/z.bin", null, null)).isEqualTo(occupied);
    }

    @Test
    void rollsBackTheFirstRowWhenSqliteRejectsTheSecondDirectoryUpdate() {
        put(DEFAULT_BUCKET, "source/a.bin", payload(11, 1));
        put(DEFAULT_BUCKET, "source/b.bin", payload(11, 2));
        Map<String, String> before = activeNamespace();
        // Let one UPDATE succeed, then fail the next without undoing the transaction in the trigger itself.
        jdbc.execute("""
                CREATE TRIGGER reject_second_namespace_update BEFORE UPDATE OF object_key ON storage_object
                WHEN NEW.object_key LIKE 'target/%' AND EXISTS (
                    SELECT 1 FROM storage_object WHERE object_key LIKE 'target/%'
                )
                BEGIN
                    SELECT RAISE(ABORT, 'namespace update blocked by test trigger');
                END
                """);
        try {
            assertThatThrownBy(() -> provider.renameObject(DEFAULT_BUCKET, "source/", "target/"))
                    .isInstanceOf(StorageException.class).hasStackTraceContaining("namespace update blocked by test trigger");
            assertThat(activeNamespace()).isEqualTo(before);
        } finally {
            jdbc.execute("DROP TRIGGER reject_second_namespace_update");
        }
    }

    @Test
    void keepsDistinctTrashRowsAndExpiryForRepeatedDeletionsOfTheSameKey() throws IOException {
        assertThat(provider.supportsTrash()).isTrue();
        String name = "reports/repeated.bin";
        put(DEFAULT_BUCKET, name, payload(19, 1));
        provider.deleteObject(DEFAULT_BUCKET, name);
        assertThat(provider.objectExists(DEFAULT_BUCKET, name)).isFalse();
        assertThatThrownBy(() -> provider.statObject(DEFAULT_BUCKET, name))
                .isInstanceOf(StorageObjectNotFoundException.class);
        put(DEFAULT_BUCKET, name, payload(19, 2));
        provider.deleteObject(DEFAULT_BUCKET, name);
        assertThat(restartProvider().listObjects(DEFAULT_BUCKET, "reports/", true)).isEmpty();

        List<StorageObjectEntity> trash = objects.findAll();
        assertThat(trash).hasSize(2).extracting(StorageObjectEntity::getObjectKey).doesNotHaveDuplicates();
        assertThat(trash).extracting(StorageObjectEntity::getBlobId).doesNotHaveDuplicates();
        assertThat(trash).allSatisfy(row -> {
            assertThat(row.getStatus()).isEqualTo("TRASHED");
            assertThat(row.getOriginalKey()).isEqualTo(name);
            assertThat(row.getDeletedAt()).isNotNull();
            assertThat(row.getExpireAt()).isEqualTo(row.getDeletedAt() + Duration.ofDays(RETENTION_DAYS).toMillis());
        });
        assertThat(blobFiles()).hasSize(2);
    }

    @Test
    void exposesPersistedTrashMetadataAndSummarizesLogicalAndEncryptedSizesPerZone() {
        provider.createBucket(OTHER_BUCKET);
        put(DEFAULT_BUCKET, "old.bin", payload(13, 60));
        put(OTHER_BUCKET, "empty/", new byte[0]);
        provider.deleteObject(DEFAULT_BUCKET, "old.bin");
        provider.deleteObject(OTHER_BUCKET, "empty/");

        TrashCapableProvider trash = trashProvider(restartProvider());
        assertThat(trash.trashRetentionDays()).isEqualTo(RETENTION_DAYS);
        assertThat(trash.listTrash(DEFAULT_BUCKET)).singleElement().satisfies(entry -> {
            assertThat(entry.id()).isNotBlank();
            assertThat(entry.zoneName()).isEqualTo(DEFAULT_BUCKET);
            assertThat(entry.originalKey()).isEqualTo("old.bin");
            assertThat(entry.folder()).isFalse();
            assertThat(entry.size()).isEqualTo(13);
            assertThat(entry.storedSize()).isEqualTo(61);
            assertThat(entry.deletedBy()).isNull();
            assertThat(entry.deletedAt()).isPositive();
            assertThat(entry.expireAt() - entry.deletedAt()).isEqualTo(Duration.ofDays(3).toMillis());
        });
        assertThat(trash.listTrash(OTHER_BUCKET)).singleElement().satisfies(entry -> {
            assertThat(entry.originalKey()).isEqualTo("empty/");
            assertThat(entry.folder()).isTrue();
            assertThat(entry.storedSize()).isZero();
        });
        assertThat(trash.listTrash(null)).hasSize(2);
        assertThat(trash.summarizeTrash(null)).isEqualTo(new TrashSummary(2, 13, 61));
        assertThat(trash.summarizeTrash(DEFAULT_BUCKET)).isEqualTo(new TrashSummary(1, 13, 61));
        assertThat(trash.summarizeTrash("missing-zone")).isEqualTo(new TrashSummary(0, 0, 0));
    }

    @Test
    void askLeavesBothVersionsUnchangedAndRenameFindsAnUnusedNameBeforeTheExtension() throws IOException {
        String key = "reports/a.tar.gz";
        byte[] original = payload(19, 61);
        byte[] current = payload(21, 62);
        put(DEFAULT_BUCKET, key, original);
        put(DEFAULT_BUCKET, key, current);
        put(DEFAULT_BUCKET, "reports/a.tar_restored_2.gz", payload(23, 63));
        TrashCapableProvider trash = trashProvider(provider);
        TrashEntry entry = trashEntry(trash, DEFAULT_BUCKET, key);
        List<Path> stored = blobFiles();

        assertThat(trash.restoreTrash(entry.id(), TrashRestoreStrategy.ASK, "operator"))
                .isEqualTo(new TrashRestoreResult(false, key));
        assertThat(trash.listTrash(DEFAULT_BUCKET)).containsExactly(entry);
        assertThat(read(provider, DEFAULT_BUCKET, key, null, null)).isEqualTo(current);

        String renamed = "reports/a.tar_restored_3.gz";
        assertThat(trash.restoreTrash(entry.id(), TrashRestoreStrategy.RENAME, "operator"))
                .isEqualTo(new TrashRestoreResult(true, renamed));
        assertThat(read(provider, DEFAULT_BUCKET, renamed, null, null)).isEqualTo(original);
        assertThat(read(provider, DEFAULT_BUCKET, key, null, null)).isEqualTo(current);
        assertThat(trash.listTrash(DEFAULT_BUCKET)).isEmpty();
        assertThat(blobFiles()).containsExactlyElementsOf(stored);
        assertThatThrownBy(() -> trash.restoreTrash(entry.id(), TrashRestoreStrategy.ASK, "operator"))
                .isInstanceOf(StorageException.class);
    }

    @Test
    void overwriteRestoresTheOriginalAndTrashesTheDisplacedObjectWithTheExplicitActor() throws IOException {
        String key = "file.bin";
        byte[] original = payload(31, 64);
        byte[] current = payload(35, 65);
        put(DEFAULT_BUCKET, key, original);
        put(DEFAULT_BUCKET, key, current);
        TrashCapableProvider trash = trashProvider(provider);
        TrashEntry entry = trashEntry(trash, DEFAULT_BUCKET, key);
        String displacedBlob = activeBlob(DEFAULT_BUCKET, key);

        assertThat(trash.restoreTrash(entry.id(), TrashRestoreStrategy.OVERWRITE, "operator"))
                .isEqualTo(new TrashRestoreResult(true, key));
        assertThat(read(restartProvider(), DEFAULT_BUCKET, key, null, null)).isEqualTo(original);
        assertThat(trash.listTrash(null)).singleElement().satisfies(displaced -> {
            assertThat(displaced.id()).isNotEqualTo(entry.id());
            assertThat(displaced.deletedBy()).isEqualTo("operator");
            assertThat(displaced.originalKey()).isEqualTo(key);
            assertThat(displaced.size()).isEqualTo(current.length);
        });
        assertThat(objects.countByBlobId(displacedBlob)).isEqualTo(1);
        assertThat(blobFiles()).hasSize(2);
    }

    @Test
    void renamesOnlyTheSelectedDirectoryDeletionBatchAndRestoresDescendantRelativePaths() throws IOException {
        String dir = "reports/2026/";
        String child = dir + "nested/detail.bin";
        byte[] original = payload(17, 66);
        put(DEFAULT_BUCKET, child, payload(14, 67));
        provider.deleteObject(DEFAULT_BUCKET, child);
        TrashCapableProvider trash = trashProvider(provider);
        TrashEntry earlier = trashEntry(trash, DEFAULT_BUCKET, child);
        put(DEFAULT_BUCKET, child, original);
        provider.deleteObject(DEFAULT_BUCKET, dir);
        byte[] current = payload(20, 68);
        put(DEFAULT_BUCKET, dir + "new.bin", current);

        TrashEntry root = trashEntry(trash, DEFAULT_BUCKET, dir);
        assertThat(trash.restoreTrash(root.id(), TrashRestoreStrategy.ASK, null))
                .isEqualTo(new TrashRestoreResult(false, dir));
        String renamed = "reports/2026_restored_2/";
        assertThat(trash.restoreTrash(root.id(), TrashRestoreStrategy.RENAME, null))
                .isEqualTo(new TrashRestoreResult(true, renamed));
        assertThat(trash.listTrash(DEFAULT_BUCKET)).containsExactly(earlier);
        assertThat(read(provider, DEFAULT_BUCKET, renamed + "nested/detail.bin", null, null)).isEqualTo(original);
        assertThat(read(provider, DEFAULT_BUCKET, dir + "new.bin", null, null)).isEqualTo(current);
        assertThat(objects.findByBucketNameAndObjectKeyAndStatus(DEFAULT_BUCKET, renamed + "nested/", "ACTIVE"))
                .isPresent();
    }

    @Test
    void rollsBackTheWholeDirectoryRestoreIncludingOverwrittenRowsAndCreatedParents() throws IOException {
        put(DEFAULT_BUCKET, "dir/nested/a.bin", payload(12, 69));
        put(DEFAULT_BUCKET, "dir/nested/z.bin", payload(13, 70));
        provider.deleteObject(DEFAULT_BUCKET, "dir/");
        byte[] current = payload(16, 71);
        put(DEFAULT_BUCKET, "dir/current.bin", current);
        TrashCapableProvider trash = trashProvider(provider);
        List<TrashEntry> before = trash.listTrash(DEFAULT_BUCKET);
        List<Path> blobs = blobFiles();
        String root = trashEntry(trash, DEFAULT_BUCKET, "dir/").id();
        jdbc.execute("""
                CREATE TRIGGER reject_trash_restore BEFORE UPDATE OF status ON storage_object
                WHEN NEW.status = 'ACTIVE' AND NEW.object_key = 'dir/nested/z.bin'
                BEGIN
                    SELECT RAISE(ABORT, 'trash restore blocked by test trigger');
                END
                """);
        try {
            assertThatThrownBy(() -> trash.restoreTrash(root, TrashRestoreStrategy.OVERWRITE, "operator"))
                    .isInstanceOf(StorageException.class).hasStackTraceContaining("trash restore blocked by test trigger");
            assertThat(trash.listTrash(DEFAULT_BUCKET)).containsExactlyInAnyOrderElementsOf(before);
            assertThat(provider.listObjects(DEFAULT_BUCKET, "dir/", true)).extracting(StorageObjectSummary::objectName)
                    .containsExactly("dir/current.bin");
            assertThat(read(provider, DEFAULT_BUCKET, "dir/current.bin", null, null)).isEqualTo(current);
            assertThat(blobFiles()).containsExactlyElementsOf(blobs);
        } finally {
            jdbc.execute("DROP TRIGGER reject_trash_restore");
        }
    }

    @Test
    void purgesDirectoryBatchButKeepsCowsAndIndependentlyTrashedVersions() throws IOException {
        provider.createBucket(OTHER_BUCKET);
        put(DEFAULT_BUCKET, "dir/shared.bin", payload(9, 72));
        provider.deleteObject(DEFAULT_BUCKET, "dir/shared.bin");
        TrashCapableProvider trash = trashProvider(provider);
        TrashEntry earlier = trashEntry(trash, DEFAULT_BUCKET, "dir/shared.bin");
        byte[] shared = payload(11, 73);
        put(DEFAULT_BUCKET, "dir/shared.bin", shared);
        put(DEFAULT_BUCKET, "dir/unique.bin", payload(15, 74));
        provider.copyObject(DEFAULT_BUCKET, "dir/shared.bin", OTHER_BUCKET, "copy.bin");
        provider.deleteObject(DEFAULT_BUCKET, "dir/");
        String directory = trashEntry(trash, DEFAULT_BUCKET, "dir/").id();

        assertThat(trash.purgeTrash(directory)).isTrue();
        assertThat(trash.purgeTrash(directory)).isFalse();
        assertThat(trash.listTrash(null)).containsExactly(earlier);
        assertThat(blobFiles()).hasSize(2);
        assertThat(read(provider, OTHER_BUCKET, "copy.bin", null, null)).isEqualTo(shared);
    }

    @Test
    void emptiesOnlyAnExplicitZoneIncludingTrashOfADeletedBucket() {
        provider.createBucket(OTHER_BUCKET);
        put(DEFAULT_BUCKET, "folder/a.bin", payload(11, 75));
        put(OTHER_BUCKET, "other.bin", payload(17, 76));
        provider.deleteObject(DEFAULT_BUCKET, "folder/");
        provider.deleteObject(OTHER_BUCKET, "other.bin");
        provider.deleteBucket(DEFAULT_BUCKET);
        TrashCapableProvider trash = trashProvider(provider);
        assertThatThrownBy(() -> trash.emptyTrash(null)).isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> trash.emptyTrash(" ")).isInstanceOf(StorageException.class);
        assertThat(trash.listTrash(null)).hasSize(3);

        assertThat(trash.emptyTrash(DEFAULT_BUCKET)).isEqualTo(2);
        assertThat(trash.emptyTrash(DEFAULT_BUCKET)).isZero();
        assertThat(trash.listTrash(null)).extracting(TrashEntry::zoneName).containsExactly(OTHER_BUCKET);
    }

    @Test
    void collectsExpiredTrashAndPendingBlobIntentsWhilePreservingFreshOrActiveStaging() throws IOException {
        TrashCapableProvider trash = trashProvider(provider);
        put(DEFAULT_BUCKET, "expired.bin", payload(11, 77));
        put(DEFAULT_BUCKET, "retained.bin", payload(19, 78));
        put(DEFAULT_BUCKET, "orphan.bin", payload(21, 79));
        String orphan = activeBlob(DEFAULT_BUCKET, "orphan.bin");
        Path orphanPath = blobFiles().stream().filter(path -> path.getFileName().toString().equals(orphan + ".enc"))
                .findFirst().orElseThrow();
        Path pending = Files.createFile(storageRoot.resolve("staging/gc").resolve(orphanPath.getFileName()));
        jdbc.update("delete from storage_object where blob_id = ?", orphan);
        provider.deleteObject(DEFAULT_BUCKET, "expired.bin");
        provider.deleteObject(DEFAULT_BUCKET, "retained.bin");
        Instant now = Instant.ofEpochMilli(trashEntry(trash, DEFAULT_BUCKET, "expired.bin").expireAt());
        jdbc.update("update storage_object set expire_at = ? where original_key = 'retained.bin'", now.toEpochMilli() + 1);

        String live = provider.createMultipartUpload(DEFAULT_BUCKET, "live.bin", CONTENT_TYPE, 10, CHUNK_SIZE);
        String orphanUpload = provider.createMultipartUpload(DEFAULT_BUCKET, "abandoned.bin", CONTENT_TYPE, 10, CHUNK_SIZE);
        String freshUpload = provider.createMultipartUpload(DEFAULT_BUCKET, "fresh.bin", CONTENT_TYPE, 10, CHUNK_SIZE);
        FileTime old = FileTime.from(now.minus(Duration.ofHours(25)));
        FileTime fresh = FileTime.from(now.minus(Duration.ofHours(23)));
        for (String id : List.of(live, orphanUpload, freshUpload)) {
            Path directory = uploadDirectory(id);
            FileTime time = id.equals(freshUpload) ? fresh : old;
            for (Path member : regularFiles(directory)) {
                Files.setLastModifiedTime(member, time);
            }
            Files.setLastModifiedTime(directory, time);
        }
        Path oldTmp = Files.createFile(storageRoot.resolve("staging/tmp/00000000-0000-0000-0000-000000000001.tmp"));
        Path freshTmp = Files.createFile(storageRoot.resolve("staging/tmp/00000000-0000-0000-0000-000000000002.tmp"));
        Files.setLastModifiedTime(oldTmp, old);
        Files.setLastModifiedTime(freshTmp, fresh);

        trash.collectGarbage(now, live::equals);

        assertThat(trash.listTrash(null)).extracting(TrashEntry::originalKey).containsExactly("retained.bin");
        assertThat(blobFiles()).hasSize(1);
        assertThat(orphanPath).doesNotExist();
        assertThat(pending).doesNotExist();
        assertThat(uploadDirectory(live)).exists();
        assertThat(uploadDirectory(freshUpload)).exists();
        assertThat(uploadDirectory(orphanUpload)).doesNotExist();
        assertThat(oldTmp).doesNotExist();
        assertThat(freshTmp).exists();
    }

    @Test
    void stillCollectsStagingWhenExpiredTrashDeletionRollsBack() throws IOException {
        put(DEFAULT_BUCKET, "protected.bin", payload(7, 80));
        provider.deleteObject(DEFAULT_BUCKET, "protected.bin");
        TrashCapableProvider trash = trashProvider(provider);
        TrashEntry entry = trashEntry(trash, DEFAULT_BUCKET, "protected.bin");
        Instant now = Instant.ofEpochMilli(entry.expireAt());
        Path stale = Files.createFile(storageRoot.resolve("staging/tmp/00000000-0000-0000-0000-000000000003.tmp"));
        Files.setLastModifiedTime(stale, FileTime.from(now.minus(Duration.ofHours(25))));
        jdbc.execute("""
                CREATE TRIGGER reject_trash_delete BEFORE DELETE ON storage_object
                WHEN OLD.original_key = 'protected.bin'
                BEGIN
                    SELECT RAISE(ABORT, 'trash purge blocked by test trigger');
                END
                """);
        try {
            trash.collectGarbage(now, id -> false);

            assertThat(stale).doesNotExist();
            assertThat(trash.listTrash(null)).containsExactly(entry);
            assertThat(blobFiles()).hasSize(1);
        } finally {
            jdbc.execute("DROP TRIGGER reject_trash_delete");
        }
    }

    @Test
    void expiresAnOversizedDirectoryBatchAtomicallyAndContinuesToOtherExpiredBatches() throws IOException {
        put(DEFAULT_BUCKET, "batch/retained.bin", payload(11, 81));
        provider.deleteObject(DEFAULT_BUCKET, "batch/retained.bin");
        for (int i = 0; i < 248; i++) {
            put(DEFAULT_BUCKET, "batch/empty-" + i + "/", new byte[0]);
        }
        put(DEFAULT_BUCKET, "batch/a.bin", payload(12, 82));
        put(DEFAULT_BUCKET, "batch/b.bin", payload(13, 83));
        provider.deleteObject(DEFAULT_BUCKET, "batch/");
        put(DEFAULT_BUCKET, "other.bin", payload(15, 84));
        provider.deleteObject(DEFAULT_BUCKET, "other.bin");

        TrashCapableProvider trash = trashProvider(provider);
        long batchExpiry = trashEntry(trash, DEFAULT_BUCKET, "batch/").expireAt();
        jdbc.update("update storage_object set expire_at = ? where original_key = 'other.bin'", batchExpiry + 1);
        jdbc.update("update storage_object set expire_at = ? where original_key = 'batch/retained.bin'", batchExpiry + 2);
        Instant now = Instant.ofEpochMilli(batchExpiry + 1);
        List<TrashEntry> before = trash.listTrash(DEFAULT_BUCKET);
        List<TrashEntry> directory = before.stream().filter(entry -> entry.expireAt() == batchExpiry).toList();
        assertThat(directory).hasSize(251);
        List<Path> blobs = blobFiles();
        String lastId = directory.stream().map(TrashEntry::id).max(String::compareTo).orElseThrow();
        // The last directory member is outside the first 250 expiry candidates in ID order.
        jdbc.execute("""
                CREATE TRIGGER reject_last_batch_member BEFORE DELETE ON storage_object
                WHEN OLD.id = '%s'
                BEGIN
                    SELECT RAISE(ABORT, 'oversized trash batch blocked by test trigger');
                END
                """.formatted(lastId));
        try {
            trash.collectGarbage(now, id -> false);

            assertThat(trash.summarizeTrash(DEFAULT_BUCKET).itemCount()).isEqualTo(before.size());
            assertThat(trash.listTrash(DEFAULT_BUCKET)).isEqualTo(before);
            assertThat(blobFiles()).containsExactlyElementsOf(blobs);
        } finally {
            jdbc.execute("DROP TRIGGER reject_last_batch_member");
        }

        trash.collectGarbage(now, id -> false);

        assertThat(trash.listTrash(DEFAULT_BUCKET)).extracting(TrashEntry::originalKey)
                .containsExactly("batch/retained.bin");
        assertThat(blobFiles()).hasSize(1);
    }

    private static TrashCapableProvider trashProvider(ObjectStorageProvider storage) {
        assertThat(storage).isInstanceOf(TrashCapableProvider.class);
        return (TrashCapableProvider) storage;
    }

    private static TrashEntry trashEntry(TrashCapableProvider trash, String bucket, String key) {
        return trash.listTrash(bucket).stream().filter(entry -> key.equals(entry.originalKey())).findFirst().orElseThrow();
    }

    @Test
    void rejectsWritesWhenDiskThresholdCannotBeMet() throws IOException {
        StorageProperties.Local constrained = localProperties(true, Long.MAX_VALUE);
        LocalEncryptedStorageProvider lowDisk = newProvider(constrained, keyRing);
        StorageHealth health = lowDisk.healthCheck();
        assertThat(health.healthy()).isFalse();
        assertThat(health.usableSpaceBytes()).isLessThan(Long.MAX_VALUE);

        byte[] content = payload(23, 5);
        assertThatThrownBy(() -> lowDisk.putObject(DEFAULT_BUCKET, "blocked.bin", input(content), content.length, CONTENT_TYPE))
                .isInstanceOf(StorageException.class);
        assertThat(provider.objectExists(DEFAULT_BUCKET, "blocked.bin")).isFalse();
        assertThat(objects.count()).isZero();
        assertThat(blobFiles()).isEmpty();
    }

    @Test
    void storesPlaintextVerbatimOnlyWhenEncryptionIsDisabledAndSupportsRange() throws IOException {
        StorageProperties.Local plain = localProperties(false, 0);
        LocalEncryptedStorageProvider plaintextProvider = newProvider(plain, new MasterKeyRing(plain.getEncryption()));
        byte[] content = payload(CHUNK_SIZE + 17, 6);
        plaintextProvider.putObject(DEFAULT_BUCKET, "plain.bin", input(content), content.length, CONTENT_TYPE);

        assertThat(plaintextProvider.healthCheck().encryptionEnabled()).isFalse();
        assertThat(blobFiles().get(0).getFileName().toString()).endsWith(".dat");
        assertThat(readOnlyBlob()).isEqualTo(content);
        assertThat(read(plaintextProvider, DEFAULT_BUCKET, "plain.bin", null, null)).isEqualTo(content);
        assertThat(read(plaintextProvider, DEFAULT_BUCKET, "plain.bin", CHUNK_SIZE - 2L, 7L))
                .isEqualTo(Arrays.copyOfRange(content, CHUNK_SIZE - 2, CHUNK_SIZE + 5));
    }

    @Test
    void resumesAlignedMultipartOnAnotherProviderAndValidatesETagsBeforePublishing() throws IOException {
        String name = "aligned.bin";
        byte[] content = payload(CHUNK_SIZE + 137, 7);
        byte[] first = Arrays.copyOfRange(content, 0, CHUNK_SIZE);
        byte[] last = Arrays.copyOfRange(content, CHUNK_SIZE, content.length);
        String upload = provider.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, content.length, CHUNK_SIZE);
        byte[] sessionNonce = sessionNonce(upload);
        StorageMultipartPart firstPart = upload(provider, name, upload, 1, first);
        assertThat(firstPart.etag()).isEqualTo(sha256(first));
        byte[] firstCiphertext = Files.readAllBytes(uploadDirectory(upload).resolve("part-000001.tmp"));
        assertThat(firstCiphertext).hasSize(CHUNK_SIZE + GCM_TAG_SIZE);
        assertNoPlaintextMarker(regularFiles(uploadDirectory(upload)));

        LocalEncryptedStorageProvider restarted = restartProvider();
        assertThat(restarted.listParts(DEFAULT_BUCKET, name, upload)).containsExactly(firstPart);
        assertThat(restarted.objectExists(DEFAULT_BUCKET, name)).isFalse();
        StorageMultipartPart lastPart = upload(restarted, name, upload, 2, last);
        assertThat(lastPart.etag()).isEqualTo(sha256(last));
        assertThat(restarted.listParts(DEFAULT_BUCKET, name, upload)).containsExactly(firstPart, lastPart);
        StorageMultipartPart badPart = new StorageMultipartPart(2, "0".repeat(64), last.length);
        assertThatThrownBy(() -> restarted.completeMultipartUpload(DEFAULT_BUCKET, name, upload, List.of(firstPart, badPart)))
                .isInstanceOf(StorageException.class);
        assertThat(restarted.objectExists(DEFAULT_BUCKET, name)).isFalse();
        assertThat(objects.count()).isZero();
        assertThat(blobFiles()).isEmpty();
        assertThat(restarted.listParts(DEFAULT_BUCKET, name, upload)).containsExactly(firstPart, lastPart);

        assertThat(restarted.completeMultipartUpload(DEFAULT_BUCKET, name, upload, List.of(firstPart, lastPart)))
                .isEqualTo(sha256(content));
        assertThat(read(provider, DEFAULT_BUCKET, name, null, null)).isEqualTo(content);
        byte[] blob = readOnlyBlob();
        assertEncryptedHeader(blob);
        assertThat(blob).hasSize(HEADER_SIZE + content.length + 2 * GCM_TAG_SIZE);
        assertThat(headerNonce(blob)).isEqualTo(sessionNonce);
        assertThat(Arrays.copyOfRange(blob, HEADER_SIZE, HEADER_SIZE + firstCiphertext.length))
                .isEqualTo(firstCiphertext);
        assertThat(uploadDirectory(upload)).doesNotExist();
    }

    @Test
    void rejectsSameLengthCorruptionOfAPlaintextMultipartPart() throws IOException {
        StorageProperties.Local plain = localProperties(false, 0);
        LocalEncryptedStorageProvider plaintext = newProvider(plain, new MasterKeyRing(plain.getEncryption()));
        byte[] data = payload(30, 56);
        String name = "tampered-plain.bin";
        String uploadId = plaintext.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, data.length, data.length);
        StorageMultipartPart part = upload(plaintext, name, uploadId, 1, data);
        Path staged = uploadDirectory(uploadId).resolve("part-000001.tmp");
        byte[] tampered = Files.readAllBytes(staged);
        tampered[0] ^= 1;
        Files.write(staged, tampered);

        assertThatThrownBy(() -> plaintext.completeMultipartUpload(DEFAULT_BUCKET, name, uploadId, List.of(part)))
                .isInstanceOf(StorageException.class);
        assertThat(plaintext.objectExists(DEFAULT_BUCKET, name)).isFalse();
    }

    @Test
    void refusesToReplayAnUploadAfterItsFirstPublicationAttempt() {
        byte[] data = payload(21, 57);
        String name = "reserved-completion.bin";
        String uploadId = provider.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, data.length, CHUNK_SIZE);
        StorageMultipartPart part = upload(provider, name, uploadId, 1, data);
        jdbc.execute("""
                create trigger stop_upload_publication before insert on storage_object
                when new.object_key = 'reserved-completion.bin'
                begin
                    select raise(abort, 'multipart publication blocked');
                end
                """);
        try {
            assertThatThrownBy(() -> provider.completeMultipartUpload(DEFAULT_BUCKET, name, uploadId, List.of(part)))
                    .isInstanceOf(StorageException.class).hasStackTraceContaining("multipart publication blocked");
        } finally {
            jdbc.execute("drop trigger stop_upload_publication");
        }
        LocalEncryptedStorageProvider restarted = restartProvider();

        assertThatThrownBy(() -> restarted.completeMultipartUpload(DEFAULT_BUCKET, name, uploadId, List.of(part)))
                .isInstanceOf(StorageException.class);
        assertThat(restarted.objectExists(DEFAULT_BUCKET, name)).isFalse();
        restarted.abortMultipartUpload(DEFAULT_BUCKET, name, uploadId);
    }

    @Test
    void rejectsGraftingAnIndependentlyEncryptedPartAndItsSidecar() throws IOException {
        int partSize = CHUNK_SIZE + 11;
        int totalSize = partSize + 9;
        String name = "graft-target.bin";
        String donorName = "graft-donor.bin";
        String upload = provider.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, totalSize, partSize);
        String donor = provider.createMultipartUpload(DEFAULT_BUCKET, donorName, CONTENT_TYPE, totalSize, partSize);
        upload(provider, name, upload, 1, payload(partSize, 53));
        StorageMultipartPart finalPart = upload(provider, name, upload, 2, payload(9, 54));
        StorageMultipartPart donorPart = upload(provider, donorName, donor, 1, payload(partSize, 55));
        for (String file : List.of("part-000001.tmp", "part-000001.json")) {
            Files.copy(uploadDirectory(donor).resolve(file), uploadDirectory(upload).resolve(file),
                    StandardCopyOption.REPLACE_EXISTING);
        }

        assertThatThrownBy(() -> provider.completeMultipartUpload(DEFAULT_BUCKET, name, upload,
                List.of(donorPart, finalPart))).isInstanceOf(StorageException.class);
        assertThat(provider.objectExists(DEFAULT_BUCKET, name)).isFalse();
        assertThat(blobFiles()).isEmpty();
    }

    @Test
    void nonAlignedMultipartReencryptsWithFreshNonceAndSupportsCrossBoundaryRange() throws IOException {
        String name = "non-aligned.bin";
        byte[] content = payload(CHUNK_SIZE + 147, 8);
        int partSize = CHUNK_SIZE + 1;
        String upload = provider.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, content.length, partSize);
        byte[] sessionNonce = sessionNonce(upload);
        StorageMultipartPart first = upload(provider, name, upload, 1, Arrays.copyOfRange(content, 0, partSize));
        StorageMultipartPart last = upload(provider, name, upload, 2, Arrays.copyOfRange(content, partSize, content.length));
        Path directory = uploadDirectory(upload);
        byte[] firstCiphertext = Files.readAllBytes(directory.resolve("part-000001.tmp"));
        byte[] lastCiphertext = Files.readAllBytes(directory.resolve("part-000002.tmp"));
        assertEncryptedHeader(firstCiphertext);
        assertEncryptedHeader(lastCiphertext);
        assertNoPlaintextMarker(regularFiles(directory));

        assertThat(provider.completeMultipartUpload(DEFAULT_BUCKET, name, upload, List.of(first, last))).isEqualTo(sha256(content));
        byte[] blob = readOnlyBlob();
        assertEncryptedHeader(blob);
        assertThat(headerNonce(blob)).isNotEqualTo(sessionNonce)
                .isNotEqualTo(headerNonce(firstCiphertext)).isNotEqualTo(headerNonce(lastCiphertext));
        assertThat(read(provider, DEFAULT_BUCKET, name, null, null)).isEqualTo(content);
        assertThat(read(provider, DEFAULT_BUCKET, name, CHUNK_SIZE - 4L, 11L))
                .isEqualTo(Arrays.copyOfRange(content, CHUNK_SIZE - 4, CHUNK_SIZE + 7));
        assertThat(uploadDirectory(upload)).doesNotExist();
    }

    @Test
    void completedAlignedPartCanBeRetriedButNotReplacedUnderTheSameNonce() throws IOException {
        String name = "retry.bin";
        byte[] content = payload(CHUNK_SIZE, 9);
        byte[] different = content.clone();
        different[CHUNK_SIZE - 1] ^= 1;
        String upload = provider.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, content.length, CHUNK_SIZE);
        StorageMultipartPart first = upload(provider, name, upload, 1, content);
        Map<Path, String> committedFiles = diskDigests(uploadDirectory(upload));

        assertThat(upload(restartProvider(), name, upload, 1, content)).isEqualTo(first);
        assertThatThrownBy(() -> upload(restartProvider(), name, upload, 1, different)).isInstanceOf(StorageException.class);
        assertThat(diskDigests(uploadDirectory(upload))).isEqualTo(committedFiles);
        assertThat(provider.listParts(DEFAULT_BUCKET, name, upload)).containsExactly(first);

        provider.completeMultipartUpload(DEFAULT_BUCKET, name, upload, List.of(first));
        assertThat(read(provider, DEFAULT_BUCKET, name, null, null)).isEqualTo(content);
    }

    @Test
    void interruptedAlignedPartRequiresAbortAndANewNonceBeforeReplacement() throws IOException {
        String name = "interrupted.bin";
        byte[] content = payload(2 * CHUNK_SIZE, 10);
        String upload = provider.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, content.length, content.length);
        byte[] oldNonce = sessionNonce(upload);
        // The stream ends after one full chunk, so the writer may already have used the first block IV.
        byte[] truncated = Arrays.copyOf(content, CHUNK_SIZE);
        assertThatThrownBy(() -> provider.uploadPart(DEFAULT_BUCKET, name, upload, 1, input(truncated), content.length))
                .isInstanceOf(StorageException.class);
        LocalEncryptedStorageProvider restarted = restartProvider();
        assertThat(restarted.listParts(DEFAULT_BUCKET, name, upload)).isEmpty();
        Map<Path, String> interruptedFiles = diskDigests(uploadDirectory(upload));
        assertThatThrownBy(() -> upload(restarted, name, upload, 1, content)).isInstanceOf(StorageException.class);
        assertThat(diskDigests(uploadDirectory(upload))).isEqualTo(interruptedFiles);
        assertThat(restarted.objectExists(DEFAULT_BUCKET, name)).isFalse();
        assertThat(blobFiles()).isEmpty();

        restarted.abortMultipartUpload(DEFAULT_BUCKET, name, upload);
        assertThat(uploadDirectory(upload)).doesNotExist();
        assertThatThrownBy(() -> restarted.listParts(DEFAULT_BUCKET, name, upload))
                .isInstanceOf(StorageMultipartUploadNotFoundException.class);
        assertThatThrownBy(() -> upload(restarted, name, upload, 1, content))
                .isInstanceOf(StorageMultipartUploadNotFoundException.class);
        String replacement = restarted.createMultipartUpload(DEFAULT_BUCKET, name, CONTENT_TYPE, content.length, content.length);
        assertThat(replacement).isNotEqualTo(upload);
        StorageMultipartPart part = upload(restarted, name, replacement, 1, content);
        restarted.completeMultipartUpload(DEFAULT_BUCKET, name, replacement, List.of(part));
        assertThat(headerNonce(readOnlyBlob())).isNotEqualTo(oldNonce);
        assertThat(read(restarted, DEFAULT_BUCKET, name, null, null)).isEqualTo(content);
    }

    private StorageProperties.Local localProperties(boolean encrypted, long minFreeSpace) {
        StorageProperties.Local local = new StorageProperties.Local();
        local.setRootDir(storageRoot.toString());
        local.setChunkSizeBytes(CHUNK_SIZE);
        local.setMinFreeSpaceBytes(minFreeSpace);
        local.setTrashRetentionDays(RETENTION_DAYS);
        local.getEncryption().setEnabled(encrypted);
        local.getEncryption().setActiveKeyId("test-key");
        local.getEncryption().setMasterKey("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        return local;
    }

    private LocalEncryptedStorageProvider restartProvider() {
        return newProvider(properties, keyRing);
    }

    private LocalEncryptedStorageProvider newProvider(StorageProperties.Local local, MasterKeyRing ring) {
        return new LocalEncryptedStorageProvider(local, DEFAULT_BUCKET, ring, cipher, buckets, objects, tx, json);
    }

    private void put(String bucket, String name, byte[] content) {
        provider.putObject(bucket, name, input(content), content.length, CONTENT_TYPE);
    }

    private static byte[] read(ObjectStorageProvider storage, String bucket, String name, Long offset, Long length)
            throws IOException {
        try (InputStream body = storage.getObject(bucket, name, offset, length)) {
            return body.readAllBytes();
        }
    }

    private static StorageMultipartPart upload(ObjectStorageProvider storage, String name, String upload, int number, byte[] part) {
        return new StorageMultipartPart(number, storage.uploadPart(DEFAULT_BUCKET, name, upload, number, input(part), part.length),
                part.length);
    }

    private String activeBlob(String bucket, String key) {
        return objects.findByBucketNameAndObjectKeyAndStatus(bucket, key, "ACTIVE").orElseThrow().getBlobId();
    }

    private Map<String, String> activeNamespace() {
        return objects.findAll().stream().filter(row -> "ACTIVE".equals(row.getStatus()))
                .collect(Collectors.toMap(row -> row.getBucketName() + "/" + row.getObjectKey(), StorageObjectEntity::getBlobId));
    }

    private Path uploadDirectory(String upload) {
        return storageRoot.resolve("staging").resolve("uploads").resolve(upload);
    }

    private byte[] sessionNonce(String upload) throws IOException {
        String nonce = json.readTree(uploadDirectory(upload).resolve("meta.json").toFile()).path("baseNonce").asText();
        byte[] decoded = Base64.getDecoder().decode(nonce);
        assertThat(decoded).hasSize(8);
        return decoded;
    }

    private List<Path> blobFiles() throws IOException {
        return regularFiles(storageRoot.resolve("blobs"));
    }

    private byte[] readOnlyBlob() throws IOException {
        List<Path> blobs = blobFiles();
        assertThat(blobs).hasSize(1);
        return Files.readAllBytes(blobs.get(0));
    }

    private static List<Path> regularFiles(Path root) throws IOException {
        if (Files.notExists(root)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static Map<Path, String> diskDigests(Path directory) throws IOException {
        Map<Path, String> hashes = new TreeMap<>();
        for (Path file : regularFiles(directory)) {
            hashes.put(directory.relativize(file), sha256(Files.readAllBytes(file)));
        }
        return hashes;
    }

    private static void assertEncryptedHeader(byte[] stored) {
        assertThat(stored).startsWith("FMENC1".getBytes(StandardCharsets.US_ASCII));
        assertThat(stored[6]).isEqualTo((byte) 1);
        assertThat(ByteBuffer.wrap(stored, 8, Integer.BYTES).getInt()).isEqualTo(CHUNK_SIZE);
    }

    private static byte[] headerNonce(byte[] stored) {
        return Arrays.copyOfRange(stored, 12, 20);
    }

    private static void assertNoPlaintextMarker(List<Path> files) throws IOException {
        assertThat(files).isNotEmpty();
        for (Path file : files) {
            assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)).as("disk file %s", file)
                    .doesNotContain(PAYLOAD_MARKER);
        }
    }

    private static ByteArrayInputStream input(byte[] payload) {
        return new ByteArrayInputStream(payload);
    }

    private static byte[] payload(int size, long seed) {
        byte[] result = new byte[size];
        new Random(seed).nextBytes(result);
        byte[] marker = PAYLOAD_MARKER.getBytes(StandardCharsets.US_ASCII);
        if (size >= marker.length) {
            System.arraycopy(marker, 0, result, 0, marker.length);
        }
        return result;
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }
}
