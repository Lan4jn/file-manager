package com.lan4jn.file.storage.replication;

import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class StorageReplicationEngineTest extends ReplicationTestSupport {
    @TempDir static Path databaseDirectory;

    @DynamicPropertySource
    static void useIsolatedDatabase(DynamicPropertyRegistry registry) {
        isolatedSqlite(registry, databaseDirectory);
    }

    @BeforeEach
    void isolateRetryScheduleFromCircuitBreaker() {
        properties.setCircuitFailureThreshold(20);
    }

    @Test
    void asyncWritesPrimaryImmediatelyAndDurablyCoalescesPendingPuts() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);

        put("report.txt", "old");
        put("report.txt", "current");

        assertThat(text(primary(), PRIMARY_BUCKET, "report.txt")).isEqualTo("current");
        assertThat(backup().objectExists(BACKUP_BUCKET, "report.txt")).isFalse();
        assertThat(tasks.findAll()).singleElement().satisfies(task -> {
            assertThat(task.getOperation()).isEqualTo(Operation.PUT);
            assertThat(task.getObjectKey()).isEqualTo("report.txt");
            assertThat(task.getStatus()).isEqualTo(Status.PENDING);
        });

        assertThat(engine.runOne()).isTrue();
        assertThat(text(backup(), BACKUP_BUCKET, "report.txt")).isEqualTo("current");
        assertThat(onlyTask().getStatus()).isEqualTo(Status.COMPLETED);
        assertThat(engine.runOne()).isFalse();
    }

    @Test
    void syncWritesToRealRemoteAgentBeforeReturning() throws Exception {
        remoteBackup();
        relation(SyncMode.SYNC);

        put("synced.txt", "同步内容");

        assertThat(text(primary(), PRIMARY_BUCKET, "synced.txt")).isEqualTo("同步内容");
        assertThat(backupRoot.resolve(BACKUP_BUCKET).resolve("synced.txt")).hasContent("同步内容");
        assertThat(onlyTask().getStatus()).isEqualTo(Status.COMPLETED);
    }

    @Test
    void syncFailureLeavesSuccessfulPrimaryWriteAndPersistsRetry() throws Exception {
        encryptedBackup();
        relation(SyncMode.SYNC);
        enableSource(BACKUP, false);

        put("report.txt", "primary acknowledged");

        assertThat(text(primary(), PRIMARY_BUCKET, "report.txt")).isEqualTo("primary acknowledged");
        var failed = onlyTask();
        assertThat(failed.getStatus()).isEqualTo(Status.FAILED);
        assertThat(failed.getRetryCount()).isEqualTo(1);
        assertThat(failed.getNextRetryAt()).isEqualTo(clock.millis() + 5_000);
        assertThat(failed.getLastError()).isNotBlank();
        enableSource(BACKUP, true);
        assertThat(engine.runOne()).isFalse();
        clock.advance(5_000);
        assertThat(engine.runOne()).isTrue();
        assertThat(onlyTask().getStatus()).isEqualTo(Status.COMPLETED);
        assertThat(text(backup(), BACKUP_BUCKET, "report.txt")).isEqualTo("primary acknowledged");
    }

    @Test
    void restartRecoversDurableRunningWork() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("interrupted.txt", "after restart");
        var interrupted = onlyTask();
        interrupted.setStatus(Status.RUNNING);
        tasks.saveAndFlush(interrupted);

        var restarted = newEngine();
        restarted.recover();

        assertThat(restarted.runOne()).isTrue();
        assertThat(tasks.findById(interrupted.getId()).orElseThrow().getStatus()).isEqualTo(Status.COMPLETED);
        assertThat(text(backup(), BACKUP_BUCKET, "interrupted.txt")).isEqualTo("after restart");
    }

    @Test
    void backoffEventuallyDeadLettersAndRequiresExplicitRetry() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("repair-me.txt", "recoverable");
        enableSource(BACKUP, false);
        long[] delays = {5_000, 15_000, 45_000, 135_000, 405_000, 900_000, 900_000};
        for (int i = 0; i < delays.length; i++) {
            assertThat(engine.runOne()).isTrue();
            var failed = onlyTask();
            assertThat(failed.getStatus()).isEqualTo(Status.FAILED);
            assertThat(failed.getRetryCount()).isEqualTo(i + 1);
            assertThat(failed.getNextRetryAt()).isEqualTo(clock.millis() + delays[i]);
            clock.advance(delays[i] - 1);
            assertThat(engine.runOne()).isFalse();
            clock.advance(1);
        }
        assertThat(engine.runOne()).isTrue();
        var dead = onlyTask();
        assertThat(dead.getStatus()).isEqualTo(Status.DEAD);
        assertThat(dead.getRetryCount()).isEqualTo(8);

        enableSource(BACKUP, true);
        clock.advance(900_000);
        assertThat(engine.runOne()).isFalse();
        assertThat(backup().objectExists(BACKUP_BUCKET, "repair-me.txt")).isFalse();
        assertThat(engine.retry(dead.getId())).isTrue();
        assertThat(engine.runOne()).isTrue();
        assertThat(text(backup(), BACKUP_BUCKET, "repair-me.txt")).isEqualTo("recoverable");
        assertThat(onlyTask().getStatus()).isEqualTo(Status.COMPLETED);
    }

    @Test
    void deleteFollowedByRecreateDoesNotEraseLatestVersion() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("same.txt", "before");
        drain();

        routing.deleteObject(zone, "same.txt");
        put("same.txt", "after");
        drain();

        assertThat(text(backup(), BACKUP_BUCKET, "same.txt")).isEqualTo("after");
    }

    @Test
    void copyPreservesSourceAndQueuedMoveAndRenameNeverResurrectOldNames() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("source.txt", "contents");
        drain();

        routing.copyObject(zone, "source.txt", zone, "copy.txt");
        drain();
        assertThat(text(backup(), BACKUP_BUCKET, "source.txt")).isEqualTo("contents");
        assertThat(text(backup(), BACKUP_BUCKET, "copy.txt")).isEqualTo("contents");

        routing.moveObject(zone, "source.txt", zone, "moved.txt");
        routing.renameObject(zone, "moved.txt", "renamed.txt");
        drain();
        assertThat(backup().objectExists(BACKUP_BUCKET, "source.txt")).isFalse();
        assertThat(backup().objectExists(BACKUP_BUCKET, "moved.txt")).isFalse();
        assertThat(text(backup(), BACKUP_BUCKET, "renamed.txt")).isEqualTo("contents");
        assertThat(text(backup(), BACKUP_BUCKET, "copy.txt")).isEqualTo("contents");
    }

    @Test
    void completeMultipartPublishesAndReplicatesOnlyAfterCompletion() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        properties.setMultipartThresholdBytes(64 * 1024);
        properties.setMultipartPartSizeBytes(5 * 1024 * 1024);
        int partSize = 5 * 1024 * 1024;
        byte[] first = new byte[partSize];
        new Random(15).nextBytes(first);
        byte[] second = {41, 57, 93, 14};
        long size = first.length + second.length;
        String key = "multipart.bin";
        String upload = routing.createMultipartUpload(zone, key, CONTENT_TYPE, size, partSize);
        String tag1 = routing.uploadPart(zone, key, upload, 1, new ByteArrayInputStream(first), first.length);
        String tag2 = routing.uploadPart(zone, key, upload, 2, new ByteArrayInputStream(second), second.length);
        assertThat(tasks.count()).isZero();
        assertThat(backup().objectExists(BACKUP_BUCKET, key)).isFalse();

        routing.completeMultipartUpload(zone, key, upload,
                List.of(new StorageMultipartPart(1, tag1, first.length), new StorageMultipartPart(2, tag2, second.length)));
        // 所有分片仍实际写入加密存储；透传 spy 只验证备端传输了两段而非单次 PUT。
        var multipartBackup = spy(backup());
        var observedRegistry = spy(registry);
        doReturn(multipartBackup).when(observedRegistry).getProvider(BACKUP);
        var worker = new StorageReplicationEngine(properties, replicas, tasks, zones, observedRegistry,
                transactionManager, clock);
        assertThat(worker.runOne()).isTrue();
        assertThat(onlyTask().getStatus()).isEqualTo(Status.COMPLETED);
        verify(multipartBackup).uploadPart(eq(BACKUP_BUCKET), eq(key), anyString(), eq(1), any(), eq((long) first.length));
        verify(multipartBackup).uploadPart(eq(BACKUP_BUCKET), eq(key), anyString(), eq(2), any(), eq((long) second.length));

        assertThat(backup().statObject(BACKUP_BUCKET, key).size()).isEqualTo(size);
        byte[] all = bytes(backup(), BACKUP_BUCKET, key, null, null);
        assertThat(Arrays.copyOfRange(all, 0, partSize)).isEqualTo(first);
        assertThat(Arrays.copyOfRange(all, partSize, all.length)).isEqualTo(second);
    }

    @Test
    void trashRestorePublishesTheRestoredObjectAgain() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("recover.txt", "restore me");
        drain();
        routing.deleteObject(zone, "recover.txt");
        drain();
        assertThat(backup().objectExists(BACKUP_BUCKET, "recover.txt")).isFalse();
        String id = routing.listTrash(zone).get(0).id();

        assertThat(routing.restoreTrash(id, TrashRestoreStrategy.ASK, "test").restored()).isTrue();
        drain();

        assertThat(text(backup(), BACKUP_BUCKET, "recover.txt")).isEqualTo("restore me");
    }

    private StorageReplicationTaskEntity onlyTask() {
        var rows = tasks.findAll();
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }
}
