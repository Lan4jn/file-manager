package com.lan4jn.file.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreConflict;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashStatusDTO;
import com.lan4jn.file.entity.StorageObjectEntity;
import com.lan4jn.file.entity.TransferUploadSession;
import com.lan4jn.file.rbac.BucketAction;
import com.lan4jn.file.rbac.PermissionCodes;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.repository.OperationLogRepository;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.TransferUploadSessionRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false)
@ContextConfiguration(classes = StorageTrashServiceTest.JpaConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StorageTrashServiceTest {
    private static final String PUBLIC = "public-bucket";
    private static final String PRIVATE = "private-bucket";

    @TempDir static Path database;
    @TempDir Path root;
    @Autowired private StorageBucketRepository buckets;
    @Autowired private StorageObjectRepository objects;
    @Autowired private TransferUploadSessionRepository sessions;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private OperationLogRepository auditLogs;
    @Autowired private JdbcTemplate jdbc;

    private LocalEncryptedStorageProvider provider;
    private StorageTrashService trash;
    private PermissionResolverService resolver;

    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = {StorageObjectEntity.class, OperationLog.class})
    @EnableJpaRepositories(basePackageClasses = StorageObjectRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {StorageBucketRepository.class, StorageObjectRepository.class,
                            TransferUploadSessionRepository.class, OperationLogRepository.class}))
    static class JpaConfig {
    }

    @DynamicPropertySource
    static void configureSqlite(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + database.resolve("trash.db"));
        registry.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        registry.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @BeforeEach
    void setUp() {
        auditLogs.deleteAllInBatch();
        sessions.deleteAllInBatch();
        objects.deleteAllInBatch();
        buckets.deleteAllInBatch();
        provider = newProvider();
        provider.createBucket(PRIVATE);
        resolver = mock(PermissionResolverService.class);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("alice", ""));
        permissions(Map.of(BucketAction.ALL_BUCKETS, Set.of(BucketAction.ALL_ACTIONS)));
        trash = service(provider);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void unsupportedProviderStatusAndListReturnZeroWithoutQueryingLocalTrash() {
        StorageObjectEntity expired = deleteFile(PUBLIC, "local.txt", "abc");
        expired.setExpireAt(1L);
        objects.saveAndFlush(expired);
        ObjectStorageProvider storage = mock(ObjectStorageProvider.class);
        when(storage.providerType()).thenReturn("minio");
        StorageTrashService minio = service(storage);

        var authentication = SecurityContextHolder.getContext().getAuthentication();
        SecurityContextHolder.clearContext();
        assertThat(minio.getStatus()).isEqualTo(new TrashStatusDTO(false, "minio", 0, 0, 0, 0));
        minio.collectGarbage();
        assertThat(objects.findById(expired.getId())).isPresent();
        assertThat(blobPath(expired)).exists();

        SecurityContextHolder.getContext().setAuthentication(authentication);
        PageResult<TrashItemDTO> result = minio.listItems(null, null, 1, 10);
        assertThat(result.getItems()).isEmpty();
        assertThat(result.getTotal()).isZero();
    }

    @Test
    void statusAndPagingUseProviderEntriesAndLogicalZonePermissions() {
        TrashCapableProvider routed = mock(TrashCapableProvider.class, Answers.CALLS_REAL_METHODS);
        when(routed.providerType()).thenReturn("routing");
        when(routed.trashRetentionDays()).thenReturn(7);
        when(routed.listTrash(null)).thenReturn(List.of(
                new TrashEntry("public::current", PUBLIC, "docs/REPORT_%.txt", false, 3, 4, "alice", 5, 6),
                new TrashEntry("private::secret", PRIVATE, "secret/REPORT_%.txt", false, 10, 11, "bob", 15, 16)));
        permissions(Map.of(PUBLIC, Set.of(BucketAction.LIST_FILE)));
        StorageTrashService routedTrash = service(routed);

        assertThat(routedTrash.getStatus()).isEqualTo(new TrashStatusDTO(true, "routing", 7, 1, 3, 4));
        PageResult<TrashItemDTO> result = routedTrash.listItems(null, "report_%", 1, 10);
        assertThat(result.getTotal()).isEqualTo(1);
        assertThat(result.getItems()).extracting(TrashItemDTO::id).containsExactly("public::current");
    }

    @Test
    void askDoesNotPartiallyRestoreACapabilityBatchWhenAnotherTargetAlreadyExists() {
        TrashCapableProvider routed = mock(TrashCapableProvider.class, Answers.CALLS_REAL_METHODS);
        when(routed.listTrash(null)).thenReturn(List.of(
                new TrashEntry("public::free", PUBLIC, "free.txt", false, 3, 4, "alice", 5, 6),
                new TrashEntry("public::busy", PUBLIC, "busy.txt", false, 10, 11, "bob", 15, 16)));
        when(routed.bucketExists(PUBLIC)).thenReturn(true);
        when(routed.objectExists(PUBLIC, "busy.txt")).thenReturn(true);
        List<String> restored = new ArrayList<>();
        when(routed.restoreTrash(any(), any(), any())).thenAnswer(call -> {
            restored.add(call.getArgument(0));
            return new TrashRestoreResult(true, "free.txt");
        });

        TrashRestoreResponse response = service(routed).restoreItems(List.of("public::free", "public::busy"), "ASK");

        assertThat(response.restoredCount()).isZero();
        assertThat(response.conflicts()).containsExactly(new TrashRestoreConflict("public::busy", PUBLIC, "busy.txt"));
        assertThat(restored).isEmpty();
    }

    @Test
    void listAppliesBucketOverridesLiteralCaseInsensitiveSubstringAndDescendingPagination() {
        deletedAt(deleteFile(PUBLIC, "new/REPORT_%.txt", "abc"), 3000L);
        deletedAt(deleteFile(PUBLIC, "old/report_%.txt", "xx"), 1000L);
        deletedAt(deleteFile(PUBLIC, "report_x.txt", "a"), 4000L);
        deletedAt(deleteFile(PRIVATE, "private/REPORT_%.txt", "secret"), 5000L);
        permissions(Map.of(BucketAction.ALL_BUCKETS, Set.of(BucketAction.LIST_FILE),
                PRIVATE, Set.of(BucketAction.UPLOAD)));

        PageResult<TrashItemDTO> first = trash.listItems(null, "rePort_%", 1, 1);
        PageResult<TrashItemDTO> second = trash.listItems(null, "rePort_%", 2, 1);
        assertThat(first.getTotal()).isEqualTo(2);
        assertThat(first.getItems()).extracting(TrashItemDTO::originalKey).containsExactly("new/REPORT_%.txt");
        assertThat(first.getItems()).extracting(TrashItemDTO::deletedBy).containsExactly("alice");
        assertThat(second.getItems()).extracting(TrashItemDTO::originalKey).containsExactly("old/report_%.txt");
        assertThat(trash.getStatus()).isEqualTo(new TrashStatusDTO(true, "local", 7, 3, 6, 6));
        assertThatThrownBy(() -> trash.listItems(PRIVATE, null, 1, 10)).isInstanceOf(SecurityException.class);
    }

    @Test
    void healthTotalsIncludeAllTrashedBucketsButExcludeActiveObjects() {
        assertThat(trash.getHealthTotals()).isEqualTo(new StorageTrashService.TrashTotals(0, 0, 0));
        deleteFile(PUBLIC, "discard.txt", "abc");
        deleteFile(PRIVATE, "discard.txt", "secret");
        put(PUBLIC, "active.txt", "not trash");
        permissions(Map.of(PUBLIC, Set.of(BucketAction.LIST_FILE)));

        assertThat(trash.getStatus().itemCount()).isOne();
        assertThat(trash.getHealthTotals()).isEqualTo(new StorageTrashService.TrashTotals(2, 9, 9));
    }

    @Test
    void listRequiresBrowseApiPermissionEvenWithBucketAccess() {
        when(resolver.resolveByUsername("alice")).thenReturn(new PermissionSnapshot(1L, "alice", false,
                Set.of(), Set.of(), Set.of(), Map.of(PUBLIC, Set.of(BucketAction.LIST_FILE))));
        assertThatThrownBy(() -> trash.listItems(PUBLIC, null, 1, 10)).isInstanceOf(SecurityException.class);
    }

    @Test
    void askReportsConflictsAndDoesNotRestoreOtherMembersOfBatch() throws IOException {
        StorageObjectEntity free = deleteFile(PUBLIC, "free.txt", "free");
        StorageObjectEntity conflict = deleteFile(PUBLIC, "same.txt", "old");
        put(PUBLIC, "same.txt", "live");

        TrashRestoreResponse result = trash.restoreItems(List.of(free.getId(), conflict.getId()), "ASK");

        assertThat(result.restoredCount()).isZero();
        assertThat(result.conflicts()).containsExactly(new TrashRestoreConflict(conflict.getId(), PUBLIC, "same.txt"));
        assertThat(provider.objectExists(PUBLIC, "free.txt")).isFalse();
        assertThat(contents(PUBLIC, "same.txt")).isEqualTo("live");
    }

    @Test
    void renameChoosesNextAvailableNameBeforeExtension() throws IOException {
        StorageObjectEntity source = deleteFile(PUBLIC, "docs/a.txt", "old");
        put(PUBLIC, "docs/a.txt", "live");
        put(PUBLIC, "docs/a_restored.txt", "live");

        assertThat(trash.restoreItems(List.of(source.getId()), "RENAME").restoredCount()).isEqualTo(1);
        assertThat(contents(PUBLIC, "docs/a_restored_2.txt")).isEqualTo("old");
        StorageObjectEntity restored = objects.findById(source.getId()).orElseThrow();
        assertThat(restored.getParentPrefix()).isEqualTo("docs/");
        assertThat(restored.getOriginalKey()).isNull();
        assertThat(restored.getDeletedAt()).isNull();
        assertThat(restored.getDeletedBy()).isNull();
        assertThat(restored.getExpireAt()).isNull();
    }

    @Test
    void renameDoesNotUseAnotherSelectedItemsOriginalKey() throws IOException {
        StorageObjectEntity first = deleteFile(PUBLIC, "report.txt", "first version");
        StorageObjectEntity second = deleteFile(PUBLIC, "report.txt", "second version");
        StorageObjectEntity suffix = deleteFile(PUBLIC, "report_restored_2.txt", "selected suffix");

        TrashRestoreResponse result = trash.restoreItems(List.of(first.getId(), second.getId(), suffix.getId()), "RENAME");

        assertThat(result.restoredKeys()).containsExactly("report.txt", "report_restored_3.txt", "report_restored_2.txt");
        assertThat(contents(PUBLIC, "report.txt")).isEqualTo("first version");
        assertThat(contents(PUBLIC, "report_restored_3.txt")).isEqualTo("second version");
        assertThat(contents(PUBLIC, "report_restored_2.txt")).isEqualTo("selected suffix");
    }

    @Test
    void restoreDoesNotRecreateABucketThatWasDeleted() {
        StorageObjectEntity row = deleteFile(PRIVATE, "lost.txt", "will stay in trash");
        provider.deleteBucket(PRIVATE);

        assertThatThrownBy(() -> trash.restoreItems(List.of(row.getId()), "ASK"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(provider.bucketExists(PRIVATE)).isFalse();
        assertThat(objects.findById(row.getId()).orElseThrow().getStatus()).isEqualTo("TRASHED");
    }

    @Test
    void overwriteSoftDeletesLiveObjectAndRestoresDeletedVersion() throws IOException {
        StorageObjectEntity source = deleteFile(PUBLIC, "same.txt", "old");
        put(PUBLIC, "same.txt", "live");
        String liveId = active(PUBLIC, "same.txt").getId();

        assertThat(trash.restoreItems(List.of(source.getId()), "OVERWRITE").restoredCount()).isEqualTo(1);

        assertThat(contents(PUBLIC, "same.txt")).isEqualTo("old");
        StorageObjectEntity displaced = objects.findById(liveId).orElseThrow();
        assertThat(displaced.getStatus()).isEqualTo("TRASHED");
        assertThat(displaced.getOriginalKey()).isEqualTo("same.txt");
        assertThat(displaced.getDeletedBy()).isEqualTo("alice");
    }

    @Test
    void restoringRenamedImplicitDirectoryMovesOnlyItsDeletionBatchAndFixesParentPaths() throws IOException {
        StorageObjectEntity unrelated = deleteFile(PUBLIC, "parent/dir/old.txt", "previous deletion");
        put(PUBLIC, "parent/dir/sub/kept.txt", "newer deletion");
        provider.deleteObject(PUBLIC, "parent/dir/");
        StorageObjectEntity folder = trashed(PUBLIC, "parent/dir/");
        put(PUBLIC, "parent/dir/live.txt", "live");
        put(PUBLIC, "parent/dir_restored/in-use.txt", "another conflict");

        trash.restoreItems(List.of(folder.getId()), "RENAME");

        assertThat(contents(PUBLIC, "parent/dir_restored_2/sub/kept.txt")).isEqualTo("newer deletion");
        assertThat(active(PUBLIC, "parent/dir_restored_2/sub/kept.txt").getParentPrefix())
                .isEqualTo("parent/dir_restored_2/sub/");
        assertThat(active(PUBLIC, "parent/dir_restored_2/").getParentPrefix()).isEqualTo("parent/");
        assertThat(objects.findById(unrelated.getId()).orElseThrow().getStatus()).isEqualTo("TRASHED");
        assertThat(provider.objectExists(PUBLIC, "parent/dir_restored_2/old.txt")).isFalse();
    }

    @Test
    void restoreAllowsEitherUploadOrDeleteButRejectsUnauthorizedBatchBeforeWrites() {
        StorageObjectEntity a = deleteFile(PUBLIC, "a.txt", "a");
        StorageObjectEntity b = deleteFile(PRIVATE, "b.txt", "b");
        permissions(Map.of(PUBLIC, Set.of(BucketAction.UPLOAD), PRIVATE, Set.of(BucketAction.LIST_FILE)));
        assertThatThrownBy(() -> trash.restoreItems(List.of(a.getId(), b.getId()), "ASK"))
                .isInstanceOf(SecurityException.class);
        assertThat(provider.objectExists(PUBLIC, "a.txt")).isFalse();
        permissions(Map.of(PUBLIC, Set.of(BucketAction.UPLOAD), PRIVATE, Set.of(BucketAction.DELETE)));
        assertThat(trash.restoreItems(List.of(a.getId(), b.getId()), "ASK").restoredCount()).isEqualTo(2);
    }

    @Test
    void purgeRejectsUnauthorizedBatchButUnscopedEmptyOnlyPurgesAuthorizedBuckets() {
        StorageObjectEntity a = deleteFile(PUBLIC, "a.txt", "a");
        StorageObjectEntity b = deleteFile(PRIVATE, "b.txt", "b");
        permissions(Map.of(PUBLIC, Set.of(BucketAction.DELETE), PRIVATE, Set.of(BucketAction.UPLOAD)));

        assertThatThrownBy(() -> trash.purgeItems(List.of(a.getId(), b.getId()))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> trash.emptyTrash(PRIVATE)).isInstanceOf(SecurityException.class);
        assertThat(objects.findAllById(List.of(a.getId(), b.getId()))).hasSize(2);
        assertThat(blobPath(a)).exists();
        assertThat(blobPath(b)).exists();
        assertThat(trash.emptyTrash(null)).containsEntry("purgedCount", 1);
        assertThat(objects.findById(a.getId())).isEmpty();
        assertThat(blobPath(a)).doesNotExist();
        assertThat(objects.findById(b.getId())).isPresent();
        assertThat(blobPath(b)).exists();
    }

    @Test
    void restoreCreatesMissingAncestorsAsFolderMarkers() {
        StorageObjectEntity row = deleteFile(PUBLIC, "missing/sub/document.txt", "data");
        assertThat(provider.objectExists(PUBLIC, "missing/")).isFalse();

        assertThat(trash.restoreItems(List.of(row.getId()), "ASK").restoredCount()).isEqualTo(1);

        assertThat(active(PUBLIC, "missing/").getFolder()).isTrue();
        assertThat(active(PUBLIC, "missing/sub/").getParentPrefix()).isEqualTo("missing/");
        assertThat(active(PUBLIC, "missing/sub/document.txt").getParentPrefix()).isEqualTo("missing/sub/");
    }

    @Test
    void purgeKeepsCowBlobWhileAnyMetadataRowStillReferencesIt() throws IOException {
        put(PUBLIC, "original.txt", "shared");
        provider.copyObject(PUBLIC, "original.txt", PRIVATE, "copy.txt");
        provider.deleteObject(PUBLIC, "original.txt");
        StorageObjectEntity original = trashed(PUBLIC, "original.txt");

        assertThat(trash.purgeItems(List.of(original.getId()))).containsEntry("purgedCount", 1);
        assertThat(objects.findById(original.getId())).isEmpty();
        assertThat(contents(PRIVATE, "copy.txt")).isEqualTo("shared");
        provider.deleteObject(PRIVATE, "copy.txt");
        assertThat(trash.emptyTrash(PRIVATE)).containsEntry("purgedCount", 1);
        assertThat(blobPath(original)).doesNotExist();
    }

    @Test
    void failedPhysicalPurgeIsRetriedAfterProviderRestart() throws IOException {
        StorageObjectEntity row = deleteFile(PUBLIC, "retry.txt", "retry data");
        Path blob = blobPath(row);
        Path backup = root.resolve("retry-blob-backup.dat");
        Files.move(blob, backup);
        Files.createDirectory(blob);
        Path obstruction = Files.writeString(blob.resolve("obstruction"), "simulate a transient deletion error");

        assertThat(trash.purgeItems(List.of(row.getId()))).containsEntry("purgedCount", 1);
        assertThat(objects.findById(row.getId())).isEmpty();
        assertThat(obstruction).exists();

        Files.delete(obstruction);
        Files.delete(blob);
        Files.move(backup, blob);
        service(newProvider()).collectGarbage();

        assertThat(blob).doesNotExist();
    }

    @Test
    void scheduledRetryOfCommittedIntentDoesNotDependOnNewExpiryBatch() throws IOException {
        StorageObjectEntity committed = deleteFile(PUBLIC, "committed.txt", "old pending deletion");
        Path committedBlob = blobPath(committed);
        Path backup = root.resolve("committed-backup.dat");
        Files.move(committedBlob, backup);
        Files.createDirectory(committedBlob);
        Path busy = Files.writeString(committedBlob.resolve("busy"), "temporarily prevents unlink");
        assertThat(trash.purgeItems(List.of(committed.getId()))).containsEntry("purgedCount", 1);
        Files.delete(busy);
        Files.delete(committedBlob);
        Files.move(backup, committedBlob);

        StorageObjectEntity expired = deleteFile(PUBLIC, "expired.txt", "new candidate");
        expired.setExpireAt(1L);
        objects.saveAndFlush(expired);
        Files.createDirectory(root.resolve("staging/gc").resolve(blobPath(expired).getFileName()));

        service(newProvider()).collectGarbage();

        assertThat(committedBlob).doesNotExist();
        assertThat(objects.findById(expired.getId())).isPresent();
        assertThat(blobPath(expired)).exists();
    }

    @Test
    void pendingIntentFromFailedCommitDoesNotDeleteBlobOnRestart() {
        StorageObjectEntity row = deleteFile(PUBLIC, "commit-failed.txt", "keep me");
        Path blob = blobPath(row);

        assertThatThrownBy(() -> provider.purgeTrashRows(() -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    assertThat(objects.findById(row.getId())).isEmpty();
                    assertThat(blob).exists();
                    assertThat(root.resolve("staging/gc").resolve(blob.getFileName())).exists();
                    throw new IllegalStateException("commit blocked after metadata flush");
                }
            });
            return objects.findAllById(List.of(row.getId()));
        })).isInstanceOf(IllegalStateException.class).hasMessage("commit blocked after metadata flush");

        service(newProvider()).collectGarbage();

        assertThat(objects.findById(row.getId())).isPresent();
        assertThat(blob).exists();
        assertThat(root.resolve("staging/gc").resolve(blob.getFileName())).doesNotExist();
    }

    @Test
    void databaseRollbackDoesNotRemoveAnyPurgedBlob() {
        StorageObjectEntity first = deleteFile(PUBLIC, "first.txt", "first");
        StorageObjectEntity second = deleteFile(PUBLIC, "second.txt", "second");
        jdbc.execute("CREATE TRIGGER reject_purge BEFORE DELETE ON storage_object "
                + "WHEN OLD.original_key = 'second.txt' BEGIN SELECT RAISE(ABORT, 'purge blocked'); END");
        try {
            assertThatThrownBy(() -> trash.purgeItems(List.of(first.getId(), second.getId())))
                    .isInstanceOf(StorageException.class).hasStackTraceContaining("purge blocked");
            assertThat(objects.findAllById(List.of(first.getId(), second.getId()))).hasSize(2);
            assertThat(blobPath(first)).exists();
            assertThat(blobPath(second)).exists();
        } finally {
            jdbc.execute("DROP TRIGGER reject_purge");
        }
    }

    @Test
    void purgeDirectoryDoesNotCollectAnOlderDeletionBelowItsPrefix() {
        StorageObjectEntity older = deleteFile(PUBLIC, "dir/older.txt", "older");
        put(PUBLIC, "dir/newer.txt", "newer");
        provider.deleteObject(PUBLIC, "dir/");
        StorageObjectEntity dir = trashed(PUBLIC, "dir/");
        StorageObjectEntity child = trashed(PUBLIC, "dir/newer.txt");

        assertThat(trash.purgeItems(List.of(dir.getId(), child.getId()))).containsEntry("purgedCount", 2);
        assertThat(objects.findById(older.getId())).isPresent();
        assertThat(blobPath(older)).exists();
        assertThat(blobPath(child)).doesNotExist();
    }

    @Test
    void garbageCollectorRemovesExpiredTrashAndOnlyStaleUnownedStaging() throws IOException {
        StorageObjectEntity expired = deleteFile(PUBLIC, "expired.txt", "expired");
        StorageObjectEntity keep = deleteFile(PUBLIC, "keep.txt", "keep");
        expired.setExpireAt(1L);
        objects.saveAndFlush(expired);
        Path tmp = root.resolve("staging/tmp");
        Path uploads = root.resolve("staging/uploads");
        FileTime old = FileTime.fromMillis(System.currentTimeMillis() - Duration.ofHours(25).toMillis());
        Path staleTmp = Files.writeString(tmp.resolve(UUID.randomUUID() + ".tmp"), "temp");
        Path freshTmp = Files.writeString(tmp.resolve(UUID.randomUUID() + ".tmp"), "temp");
        Files.setLastModifiedTime(staleTmp, old);
        String orphanId = provider.createMultipartUpload(PUBLIC, "orphan.txt", "text/plain", 10, 10);
        String ownedId = provider.createMultipartUpload(PUBLIC, "owned.txt", "text/plain", 10, 10);
        Path orphan = uploads.resolve(orphanId);
        Path owned = uploads.resolve(ownedId);
        setTreeTime(orphan, old);
        setTreeTime(owned, old);
        saveOwnedUpload(ownedId);

        trash.collectGarbage();

        assertThat(objects.findById(expired.getId())).isEmpty();
        assertThat(blobPath(expired)).doesNotExist();
        assertThat(blobPath(keep)).exists();
        assertThat(staleTmp).doesNotExist();
        assertThat(freshTmp).exists();
        assertThat(orphan).doesNotExist();
        assertThat(owned).exists();
    }

    @Test
    void garbageCollectorDelegatesToOtherTrashProvidersAndKeepsActiveUploads() {
        TrashCapableProvider storage = mock(TrashCapableProvider.class);
        when(storage.supportsTrash()).thenReturn(true);
        String owned = UUID.randomUUID().toString();
        saveOwnedUpload(owned);
        Instant started = Instant.now();
        doAnswer(invocation -> {
            Instant now = invocation.getArgument(0);
            Predicate<String> active = invocation.getArgument(1);
            assertThat(now.toEpochMilli()).isGreaterThanOrEqualTo(started.toEpochMilli());
            assertThat(active.test(owned)).isTrue();
            assertThat(active.test("missing")).isFalse();
            return null;
        }).when(storage).collectGarbage(any(), any());

        service(storage).collectGarbage();

        verify(storage).collectGarbage(any(), any());
    }

    @Test
    void successfulRestorePurgeAndEmptyRecordAuditForCurrentActor() {
        StorageObjectEntity restored = deleteFile(PUBLIC, "restore.txt", "r");
        StorageObjectEntity purged = deleteFile(PUBLIC, "purge.txt", "p");
        deleteFile(PUBLIC, "empty.txt", "e");

        trash.restoreItems(List.of(restored.getId()), null);
        trash.purgeItems(List.of(purged.getId()));
        trash.emptyTrash(PUBLIC);

        assertThat(auditLogs.findAll()).hasSize(3).allSatisfy(log -> {
            assertThat(log.getOperatorUsername()).isEqualTo("alice");
            assertThat(log.getSuccess()).isTrue();
        }).extracting(com.lan4jn.file.model.OperationLog::getAction)
                .containsExactlyInAnyOrder("RESTORE", "PURGE", "EMPTY");
    }

    private void saveOwnedUpload(String uploadId) {
        long now = System.currentTimeMillis();
        TransferUploadSession session = new TransferUploadSession();
        session.setId(UUID.randomUUID().toString());
        session.setFileName("owned.txt");
        session.setTotalParts(1);
        session.setOwnerUsername("alice");
        session.setFileFingerprint("test-fingerprint");
        session.setBucketName(PUBLIC);
        session.setObjectName("owned.txt");
        session.setMinioUploadId(uploadId);
        session.setTotalSize(10L);
        session.setPartSize(10L);
        session.setStatus("UPLOADING");
        session.setCreateTime(now);
        session.setUpdateTime(now);
        session.setExpireTime(now + Duration.ofDays(1).toMillis());
        sessions.saveAndFlush(session);
    }

    private static void setTreeTime(Path directory, FileTime time) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.toList()) {
                Files.setLastModifiedTime(path, time);
            }
        }
    }

    private LocalEncryptedStorageProvider newProvider() {
        StorageProperties.Local local = new StorageProperties.Local();
        local.setRootDir(root.toString());
        local.setMinFreeSpaceBytes(0);
        local.setTrashRetentionDays(7);
        local.getEncryption().setEnabled(false);
        return new LocalEncryptedStorageProvider(local, PUBLIC, new MasterKeyRing(local.getEncryption()),
                new ChunkedAesGcmCipher(), buckets, objects, transactions, new ObjectMapper());
    }

    private StorageTrashService service(ObjectStorageProvider storage) {
        return new StorageTrashService(storage, objects, sessions, new PermissionAssertService(resolver),
                new OperationLogService(auditLogs));
    }

    private void permissions(Map<String, Set<String>> bucketActions) {
        when(resolver.resolveByUsername("alice")).thenReturn(new PermissionSnapshot(1L, "alice", false,
                Set.of(), Set.of(), Set.of(PermissionCodes.API_FILE_BROWSE, PermissionCodes.API_FILE_OPERATE), bucketActions));
    }

    private void put(String bucket, String key, String content) {
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        provider.putObject(bucket, key, new ByteArrayInputStream(data), data.length, "text/plain");
    }

    private StorageObjectEntity deleteFile(String bucket, String key, String content) {
        put(bucket, key, content);
        String current = active(bucket, key).getId();
        provider.deleteObject(bucket, key);
        return objects.findById(current).orElseThrow();
    }

    private StorageObjectEntity trashed(String bucket, String key) {
        return objects.findAllByBucketNameAndStatus(bucket, "TRASHED").stream()
                .filter(row -> key.equals(row.getOriginalKey())).findFirst().orElseThrow();
    }

    private StorageObjectEntity active(String bucket, String key) {
        return objects.findByBucketNameAndObjectKeyAndStatus(bucket, key, "ACTIVE").orElseThrow();
    }

    private void deletedAt(StorageObjectEntity row, long time) {
        row.setDeletedAt(time);
        objects.saveAndFlush(row);
    }

    private String contents(String bucket, String key) throws IOException {
        try (InputStream in = provider.getObject(bucket, key, null, null)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Path blobPath(StorageObjectEntity row) {
        String blob = row.getBlobId();
        return root.resolve("blobs").resolve(blob.substring(0, 2)).resolve(blob.substring(2, 4)).resolve(blob + ".dat");
    }
}
