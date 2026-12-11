package com.lan4jn.file.storage.replication;

import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class ReplicationFailoverAndRecoveryTest extends ReplicationTestSupport {
    @TempDir static Path databaseDirectory;

    @DynamicPropertySource
    static void useIsolatedDatabase(DynamicPropertyRegistry registry) {
        isolatedSqlite(registry, databaseDirectory);
    }

    @Test
    void healthyPrimaryNotFoundDoesNotReadAStaleReplicaOrTripCircuit() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        // 模拟尚未对账的副本独有对象，没有队列 tombstone 能掩盖错误的 fallback。
        put(backup(), BACKUP_BUCKET, "only-on-backup.txt", "stale".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> routing.getObject(zone, "only-on-backup.txt", null, null))
                .isInstanceOf(StorageObjectNotFoundException.class);
        assertThatThrownBy(() -> routing.statObject(zone, "only-on-backup.txt"))
                .isInstanceOf(StorageObjectNotFoundException.class);
        assertThat(routing.objectExists(zone, "only-on-backup.txt")).isFalse();
        assertThat(routing.listObjects(zone, null, true)).isEmpty();
        assertThat(breaker.state(PRIMARY)).isEqualTo(PrimaryCircuitBreaker.State.CLOSED);
    }

    @Test
    void failedPrimaryFallsBackWithExactRangeAndAfterHalfOpenUsesPrimaryAgain() throws Exception {
        remoteBackup();
        relation(SyncMode.ASYNC);
        put("range.txt", "0123456789");
        drain();
        assertThat(backupRoot.resolve(BACKUP_BUCKET).resolve("range.txt")).hasContent("0123456789");

        Path offlineDisk = unmountPrimary();
        assertThat(new String(bytes(routing, zone, "range.txt", 3L, 4L), StandardCharsets.UTF_8)).isEqualTo("3456");
        assertThat(routing.statObject(zone, "range.txt").size()).isEqualTo(10L);
        assertThatThrownBy(() -> routing.confirmPrimaryUpload(zone, "range.txt", 10L))
                .isInstanceOf(StorageException.class);
        assertThat(breaker.state(PRIMARY)).isEqualTo(PrimaryCircuitBreaker.State.OPEN);
        Files.move(offlineDisk, primaryRoot);
        registry.reloadDatasource(PRIMARY);
        // 用不同内容证明半开时走的是已恢复的主端，而不是仍在读取备端。
        put(primary(), PRIMARY_BUCKET, "range.txt", "abcdefghij".getBytes(StandardCharsets.UTF_8));
        assertThat(text(routing, zone, "range.txt")).isEqualTo("0123456789");
        clock.advance(60_000);
        assertThat(breaker.state(PRIMARY)).isEqualTo(PrimaryCircuitBreaker.State.HALF_OPEN);
        assertThat(text(routing, zone, "range.txt")).isEqualTo("abcdefghij");
        assertThat(breaker.state(PRIMARY)).isEqualTo(PrimaryCircuitBreaker.State.CLOSED);
    }

    @Test
    void failoverHidesReplicaObjectsWithPendingOrDeadRemovalWithoutHidingSiblings() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("deleted.txt", "old deleted version");
        put("moved.txt", "old name");
        put("keep.txt", "still visible");
        drain();
        routing.deleteObject(zone, "deleted.txt");
        routing.moveObject(zone, "moved.txt", zone, "new.txt");
        var deletion = tasks.findAll().stream().filter(row -> row.getOperation() == Operation.DELETE
                && row.getStatus() == Status.PENDING && "deleted.txt".equals(row.getObjectKey())).findFirst().orElseThrow();
        deletion.setStatus(Status.DEAD);
        tasks.saveAndFlush(deletion);
        assertThat(backup().objectExists(BACKUP_BUCKET, "deleted.txt")).isTrue();
        assertThat(backup().objectExists(BACKUP_BUCKET, "moved.txt")).isTrue();

        unmountPrimary();
        assertThatThrownBy(() -> routing.getObject(zone, "deleted.txt", null, null))
                .isInstanceOf(StorageObjectNotFoundException.class);
        assertThat(routing.objectExists(zone, "moved.txt")).isFalse();
        assertThat(routing.listObjects(zone, null, true)).extracting(StorageObjectSummary::objectName)
                .containsExactly("keep.txt");
        assertThat(text(routing, zone, "keep.txt")).isEqualTo("still visible");
    }

    @Test
    void failedPrimaryListingNeverEnqueuesReplicaDeletion() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("keep.txt", "not safe to delete");
        drain();

        unmountPrimary();
        var report = reconcile().reconcileZone(zone);

        assertThat(report.failures()).isNotEmpty();
        assertThat(report.deleteTasksQueued()).isZero();
        assertThat(tasks.findAll()).noneMatch(row -> row.getOperation() == Operation.DELETE);
        assertThat(text(backup(), BACKUP_BUCKET, "keep.txt")).isEqualTo("not safe to delete");
    }

    @Test
    void reconciliationRepairsSameLengthTamperingAndRemovesReplicaOnlyObject() throws Exception {
        remoteBackup();
        relation(SyncMode.ASYNC);
        put("verify.txt", "intact");
        drain();
        Path mirrored = backupRoot.resolve(BACKUP_BUCKET).resolve("verify.txt");
        Files.writeString(mirrored, "broken");
        Files.writeString(backupRoot.resolve(BACKUP_BUCKET).resolve("leftover.txt"), "stale file");
        assertThat(mirrored).hasContent("broken");

        var report = reconcile().reconcileZone(zone);
        assertThat(report.failures()).isEmpty();
        assertThat(report.repairTasksQueued()).isEqualTo(1);
        assertThat(report.deleteTasksQueued()).isEqualTo(1);
        drain();

        assertThat(mirrored).hasContent("intact");
        assertThat(backupRoot.resolve(BACKUP_BUCKET).resolve("leftover.txt")).doesNotExist();
        assertThat(text(primary(), PRIMARY_BUCKET, "verify.txt")).isEqualTo("intact");
    }

    @Test
    void recoveryOnAnEmptyReplacementDiskVerifiesCopiesAndDoesNotResurrectUnpropagatedRemovals() throws Exception {
        encryptedBackup();
        var replica = relation(SyncMode.ASYNC);
        put("keep.txt", "restore this");
        put("deleted.txt", "deleted data");
        put("old.txt", "old name");
        drain();
        routing.deleteObject(zone, "deleted.txt");
        routing.moveObject(zone, "old.txt", zone, "new.txt");
        assertThat(backup().objectExists(BACKUP_BUCKET, "deleted.txt")).isTrue();
        assertThat(backup().objectExists(BACKUP_BUCKET, "old.txt")).isTrue();

        Path oldDisk = temp.resolve("disconnected-primary");
        Files.move(primaryRoot, oldDisk);
        Files.createDirectory(primaryRoot);
        registry.reloadDatasource(PRIMARY);
        assertThat(primary().bucketExists(PRIMARY_BUCKET)).isFalse();
        var report = reconcile().recoverPrimaryFromReplica(zone, replica.getId(), true);

        assertThat(report.failures()).isEmpty();
        assertThat(report.successCount()).isEqualTo(1);
        assertThat(report.skippedCount()).isEqualTo(2);
        assertThat(report.bytesCopied()).isEqualTo(12);
        assertThat(primaryRoot.resolve(PRIMARY_BUCKET).resolve("keep.txt")).hasContent("restore this");
        assertThat(primary().objectExists(PRIMARY_BUCKET, "deleted.txt")).isFalse();
        assertThat(primary().objectExists(PRIMARY_BUCKET, "old.txt")).isFalse();
        assertThat(oldDisk.resolve(PRIMARY_BUCKET).resolve("new.txt")).hasContent("old name");
        assertThat(text(routing, zone, "keep.txt")).isEqualTo("restore this");
    }

    @Test
    void reconciliationDoesNotDeleteAReplicaWhenPrimaryWasCreatedAfterManifest() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put(backup(), BACKUP_BUCKET, "racing.txt", "same content".getBytes(StandardCharsets.UTF_8));
        var observedPrimary = spy(primary());
        doAnswer(call -> {
            Object snapshot = call.callRealMethod();
            put(primary(), PRIMARY_BUCKET, "racing.txt", "same content".getBytes(StandardCharsets.UTF_8));
            return snapshot;
        }).when(observedPrimary).listObjects(PRIMARY_BUCKET, "", true);
        var observedRegistry = spy(registry);
        doReturn(observedPrimary).when(observedRegistry).getProvider(PRIMARY);

        var report = reconcile(observedRegistry).reconcileZone(zone);

        assertThat(report.failures()).isEmpty();
        assertThat(report.deleteTasksQueued()).isZero();
        assertThat(tasks.count()).isZero();
        assertThat(text(backup(), BACKUP_BUCKET, "racing.txt")).isEqualTo("same content");
    }

    @Test
    void reconciliationRestoresAnEmptyDirectoryAndRepairsUnreadableCiphertext() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("ciphertext.txt", "intact plaintext");
        drain();
        Path blob;
        try (var paths = Files.walk(backupRoot.resolve("blobs"))) {
            blob = paths.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
        byte[] encrypted = Files.readAllBytes(blob);
        encrypted[encrypted.length - 1] ^= 0x11;
        Files.write(blob, encrypted);
        assertThatThrownBy(() -> text(backup(), BACKUP_BUCKET, "ciphertext.txt")).isInstanceOf(Exception.class);
        put(primary(), PRIMARY_BUCKET, "empty/", new byte[0]);

        var report = reconcile().reconcileZone(zone);
        assertThat(report.failures()).isEmpty();
        assertThat(report.repairTasksQueued()).isEqualTo(2);
        drain();

        assertThat(backup().isDirectory(BACKUP_BUCKET, "empty/")).isTrue();
        assertThat(text(backup(), BACKUP_BUCKET, "ciphertext.txt")).isEqualTo("intact plaintext");
    }

    @Test
    void verifiedRecoveryRejectsAnExistingDifferentObjectWithoutOverwritingIt() throws Exception {
        encryptedBackup();
        var replica = relation(SyncMode.ASYNC);
        put(backup(), BACKUP_BUCKET, "collision.txt", "mirror".getBytes(StandardCharsets.UTF_8));
        put(primary(), PRIMARY_BUCKET, "collision.txt", "recent".getBytes(StandardCharsets.UTF_8));

        var report = reconcile().recoverPrimaryFromReplica(zone, replica.getId(), true);

        assertThat(report.failures()).extracting(RecoveryReport.Failure::objectKey).containsExactly("collision.txt");
        assertThat(report.successCount()).isZero();
        assertThat(report.skippedCount()).isZero();
        assertThat(text(primary(), PRIMARY_BUCKET, "collision.txt")).isEqualTo("recent");
    }

    @Test
    void verifiedRecoveryReportsWhenPrimaryPersistsDifferentBytesThanItReceived() throws Exception {
        encryptedBackup();
        var replica = relation(SyncMode.ASYNC);
        put(backup(), BACKUP_BUCKET, "read-back.txt", "intact".getBytes(StandardCharsets.UTF_8));
        engine.record(zone, Operation.PUT, "read-back.txt", null);
        var corruptingPrimary = spy(primary());
        doAnswer(call -> {
            call.callRealMethod();
            Files.writeString(primaryRoot.resolve(PRIMARY_BUCKET).resolve("read-back.txt"), "broken");
            return null;
        }).when(corruptingPrimary).putObject(eq(PRIMARY_BUCKET), eq("read-back.txt"), any(), anyLong(), any());
        var observedRegistry = spy(registry);
        doReturn(corruptingPrimary).when(observedRegistry).getProvider(PRIMARY);

        var report = reconcile(observedRegistry).recoverPrimaryFromReplica(zone, replica.getId(), true);

        assertThat(report.failures()).extracting(RecoveryReport.Failure::objectKey).containsExactly("read-back.txt");
        assertThat(report.successCount()).isZero();
        assertThat(report.bytesCopied()).isZero();
        assertThat(reconcile().reconcileZone(zone).failures()).isNotEmpty();
        assertThat(engine.runOne()).isFalse();
        assertThat(text(backup(), BACKUP_BUCKET, "read-back.txt")).isEqualTo("intact");

        assertThat(primary().objectExists(PRIMARY_BUCKET, "read-back.txt")).isFalse();
        var retried = reconcile().recoverPrimaryFromReplica(zone, replica.getId(), true);
        assertThat(retried.failures()).isEmpty();
        assertThat(retried.successCount()).isEqualTo(1);
        assertThat(engine.runOne()).isTrue();
        assertThat(text(primary(), PRIMARY_BUCKET, "read-back.txt")).isEqualTo("intact");
    }

    @Test
    void scheduledReconciliationDoesNotClearBackupWhenThePrimaryIsEmpty() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        properties.setReconcileIntervalMs(60_000);
        put(backup(), BACKUP_BUCKET, "last-copy.txt", "last surviving copy".getBytes(StandardCharsets.UTF_8));
        assertThat(primary().listObjects(PRIMARY_BUCKET, "", true)).isEmpty();

        reconcile().reconcileScheduledZones();
        drain();

        assertThat(tasks.findAll()).noneMatch(task -> task.getOperation() == Operation.DELETE);
        assertThat(text(backup(), BACKUP_BUCKET, "last-copy.txt")).isEqualTo("last surviving copy");
    }

    private Path unmountPrimary() throws Exception {
        Path offline = Files.move(primaryRoot, temp.resolve("offline-primary"));
        registry.reloadDatasource(PRIMARY);
        return offline;
    }

    private StorageReconcileService reconcile() {
        return reconcile(registry);
    }

    private StorageReconcileService reconcile(DynamicStorageRegistry routedRegistry) {
        return new StorageReconcileService(zones, replicas, tasks, routedRegistry, engine, properties);
    }
}
