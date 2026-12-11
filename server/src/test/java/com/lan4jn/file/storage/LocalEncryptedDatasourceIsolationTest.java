package com.lan4jn.file.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.dto.TrashRestoreStrategy;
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
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(showSql = false)
@ContextConfiguration(classes = LocalEncryptedStorageProviderTest.JpaConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext
@Execution(ExecutionMode.SAME_THREAD)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LocalEncryptedDatasourceIsolationTest {
    private static final String BUCKET = "same-bucket";
    private static final String OBJECT = "same-object";

    @TempDir
    static Path databaseDirectory;

    @TempDir
    Path storageDirectory;

    @Autowired
    private StorageBucketRepository buckets;
    @Autowired
    private StorageObjectRepository objects;
    @Autowired
    private PlatformTransactionManager tx;

    private final ObjectMapper json = new ObjectMapper();
    private final ChunkedAesGcmCipher cipher = new ChunkedAesGcmCipher();
    private LocalEncryptedStorageProvider legacy;
    private LocalEncryptedStorageProvider first;
    private LocalEncryptedStorageProvider second;

    @DynamicPropertySource
    static void useTemporarySqlite(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + databaseDirectory.resolve("scope.db"));
        registry.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        registry.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @BeforeEach
    void createProviders() {
        objects.deleteAllInBatch();
        buckets.deleteAllInBatch();
        StorageProperties.Local local = properties("legacy");
        legacy = new LocalEncryptedStorageProvider(local, BUCKET, new MasterKeyRing(local.getEncryption()),
                cipher, buckets, objects, tx, json);
        first = scoped("first");
        second = scoped("second");
    }

    @Test
    void samePhysicalNamesAreIsolatedAndReopenWithTheirOriginalDatasource() throws IOException {
        assertThat(first.listBuckets()).isEmpty();
        assertThat(first.bucketExists(BUCKET)).isFalse();
        first.createBucket(BUCKET);
        assertThat(second.bucketExists(BUCKET)).isFalse();
        second.createBucket(BUCKET);
        first.createBucket("first-only");
        assertThat(first.listBuckets()).extracting(StorageBucketInfo::name).containsExactly("first-only", BUCKET);
        assertThat(second.listBuckets()).extracting(StorageBucketInfo::name).containsExactly(BUCKET);
        assertThat(legacy.listBuckets()).extracting(StorageBucketInfo::name).containsExactly(BUCKET);

        put(legacy, 1);
        put(first, 2);
        put(second, 3);

        LocalEncryptedStorageProvider restarted = scoped("first");
        restarted.copyObject(BUCKET, OBJECT, "first-only", "copied");
        assertThat(restarted.listObjects("first-only", "", true)).extracting(StorageObjectSummary::objectName)
                .containsExactly("copied");
        assertThat(restarted.statObject(BUCKET, OBJECT).size()).isEqualTo(1);
        assertThat(read(restarted)).isEqualTo(2);
        assertThat(read(second)).isEqualTo(3);
        assertThat(read(legacy)).isEqualTo(1);
        assertThat(objects.findByBucketNameAndObjectKeyAndStatus(BUCKET, OBJECT, "ACTIVE")).isPresent();
        assertThatThrownBy(() -> legacy.createBucket(objects.findAll().stream()
                .map(row -> row.getBucketName()).filter(key -> !BUCKET.equals(key)).findFirst().orElseThrow()))
                .isInstanceOf(StorageException.class);
    }

    @Test
    void trashLookupAndExpiryRespectDatasourceEvenWhenPhysicalBucketsWereDeleted() throws IOException {
        first.createBucket(BUCKET);
        second.createBucket(BUCKET);
        put(legacy, 1);
        put(first, 2);
        put(second, 3);
        legacy.deleteObject(BUCKET, OBJECT);
        first.deleteObject(BUCKET, OBJECT);
        second.deleteObject(BUCKET, OBJECT);

        assertThat(first.listTrash(null)).singleElement().extracting(TrashEntry::zoneName).isEqualTo(BUCKET);
        assertThat(first.summarizeTrash(null).itemCount()).isEqualTo(1);
        assertThat(first.summarizeTrash(BUCKET).itemCount()).isEqualTo(1);
        String secondTrash = second.listTrash(BUCKET).get(0).id();
        String legacyTrash = legacy.listTrash(BUCKET).get(0).id();
        assertThat(first.purgeTrash(secondTrash)).isFalse();
        assertThat(legacy.purgeTrash(secondTrash)).isFalse();
        assertThat(first.purgeTrash(legacyTrash)).isFalse();
        assertThatThrownBy(() -> first.restoreTrash(secondTrash, TrashRestoreStrategy.ASK, null))
                .isInstanceOf(StorageObjectNotFoundException.class);

        first.deleteBucket(BUCKET);
        assertThat(first.listTrash(null)).hasSize(1);
        first.collectGarbage(Instant.now().plus(2, ChronoUnit.DAYS), upload -> false);
        assertThat(first.listTrash(null)).isEmpty();
        assertThat(second.listTrash(null)).extracting(TrashEntry::id).containsExactly(secondTrash);
        assertThat(legacy.listTrash(null)).extracting(TrashEntry::id).containsExactly(legacyTrash);
        assertThat(blobCount("first")).isZero();
        assertThat(blobCount("second")).isEqualTo(1);
        assertThat(blobCount("legacy")).isEqualTo(1);
        assertThat(second.restoreTrash(secondTrash, TrashRestoreStrategy.ASK, "actor").restored()).isTrue();
        assertThat(read(second)).isEqualTo(3);
    }

    @Test
    void readOnlyDatasourceReadsWithoutStagingOrWriteSpaceAndDoesNotCollect() throws IOException {
        first.createBucket(BUCKET);
        put(first, 2);
        first.putObject(BUCKET, "expired", new ByteArrayInputStream(new byte[]{5}), 1, null);
        first.deleteObject(BUCKET, "expired");

        Path staging = storageDirectory.resolve("first/staging");
        for (String child : new String[]{"tmp", "uploads", "gc"}) {
            Files.delete(staging.resolve(child));
        }
        Files.delete(staging);
        StorageProperties.Local local = properties("first");
        local.setMinFreeSpaceBytes(Long.MAX_VALUE);
        LocalEncryptedStorageProvider reader = new LocalEncryptedStorageProvider(local,
                new MasterKeyRing(local.getEncryption()), cipher, buckets, objects, tx, json, "first", true);

        assertThat(reader.healthCheck().healthy()).isTrue();
        assertThat(read(reader)).isEqualTo(2);
        assertThatThrownBy(() -> put(reader, 7)).isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> reader.createBucket("not-created")).isInstanceOf(StorageException.class);
        reader.collectGarbage(Instant.now().plus(2, ChronoUnit.DAYS), upload -> false);
        assertThat(reader.listTrash(null)).hasSize(1);
        assertThat(staging).doesNotExist();
    }

    private LocalEncryptedStorageProvider scoped(String datasourceId) {
        StorageProperties.Local local = properties(datasourceId);
        return new LocalEncryptedStorageProvider(local, new MasterKeyRing(local.getEncryption()), cipher,
                buckets, objects, tx, json, datasourceId);
    }

    private StorageProperties.Local properties(String rootName) {
        StorageProperties.Local local = new StorageProperties.Local();
        local.setRootDir(storageDirectory.resolve(rootName).toString());
        local.setChunkSizeBytes(StorageProperties.Local.MIN_CHUNK_SIZE_BYTES);
        local.setMinFreeSpaceBytes(0L);
        local.setTrashRetentionDays(1);
        local.getEncryption().setEnabled(true);
        local.getEncryption().setActiveKeyId("test-key");
        local.getEncryption().setMasterKey("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        return local;
    }

    private long blobCount(String rootName) throws IOException {
        try (Stream<Path> paths = Files.walk(storageDirectory.resolve(rootName).resolve("blobs"))) {
            return paths.filter(Files::isRegularFile).count();
        }
    }

    private static void put(LocalEncryptedStorageProvider provider, int value) {
        provider.putObject(BUCKET, OBJECT, new ByteArrayInputStream(new byte[]{(byte) value}), 1,
                "application/octet-stream");
    }

    private static int read(LocalEncryptedStorageProvider provider) throws IOException {
        try (InputStream data = provider.getObject(BUCKET, OBJECT, null, null)) {
            return data.read();
        }
    }
}
