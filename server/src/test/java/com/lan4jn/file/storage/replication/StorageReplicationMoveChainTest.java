package com.lan4jn.file.storage.replication;

import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class StorageReplicationMoveChainTest extends ReplicationTestSupport {
    @TempDir static Path databaseDirectory;

    @DynamicPropertySource
    static void useIsolatedDatabase(DynamicPropertyRegistry registry) {
        isolatedSqlite(registry, databaseDirectory);
    }

    @Test
    void replicatesFinalTargetBeforeRemovingOnlyReplicaOfAContinuousMove() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("a.txt", "contents");
        drain();

        routing.moveObject(zone, "a.txt", zone, "b.txt");
        routing.renameObject(zone, "b.txt", "c.txt");

        assertThat(engine.runOne()).isTrue();
        assertThat(backup().objectExists(BACKUP_BUCKET, "c.txt")).isTrue();
        assertThat(text(backup(), BACKUP_BUCKET, "c.txt")).isEqualTo("contents");
        assertThat(backup().objectExists(BACKUP_BUCKET, "a.txt")).isFalse();
        drain();
        assertThat(backup().objectExists(BACKUP_BUCKET, "b.txt")).isFalse();
    }

    @Test
    void retainsOnlyBackupAndTombstoneWhenTheMoveTargetIsLaterDeleted() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("a.txt", "contents");
        put("unrelated.txt", "keeps the primary manifest nonempty");
        drain();

        routing.moveObject(zone, "a.txt", zone, "b.txt");
        routing.deleteObject(zone, "b.txt");
        drain();

        assertThat(text(backup(), BACKUP_BUCKET, "a.txt")).isEqualTo("contents");
        assertThat(tasks.findAll()).filteredOn(task -> task.getOperation() == Operation.MOVE)
                .singleElement().satisfies(task -> assertThat(task.getStatus()).isEqualTo(Status.DEAD));
        assertThat(tasks.findAll()).filteredOn(task -> task.getOperation() == Operation.DELETE)
                .singleElement().satisfies(task -> assertThat(task.getStatus()).isEqualTo(Status.COMPLETED));

        new StorageReconcileService(zones, replicas, tasks, registry, engine, properties).reconcileScheduledZones();
        assertThat(tasks.findAll()).noneMatch(task -> task.getOperation() == Operation.DELETE
                && "a.txt".equals(task.getObjectKey()));
        drain();
        assertThat(text(backup(), BACKUP_BUCKET, "a.txt")).isEqualTo("contents");
    }

    @Test
    void incompleteRecoveryKeepsQueuedDeletePausedAcrossEngineRestart() throws Exception {
        encryptedBackup();
        relation(SyncMode.ASYNC);
        put("protected.txt", "contents");
        drain();
        routing.deleteObject(zone, "protected.txt");

        engine.withReplicaMaintenance(zone, () -> {
            engine.setRecoveryIncomplete(zone, true);
            return null;
        });
        var restarted = newEngine();
        restarted.recover();
        assertThat(restarted.isRecoveryIncomplete(zone)).isTrue();
        assertThat(restarted.runOne()).isFalse();
        assertThat(text(backup(), BACKUP_BUCKET, "protected.txt")).isEqualTo("contents");

        restarted.setRecoveryIncomplete(zone, false);
        assertThat(restarted.runOne()).isTrue();
        assertThat(backup().objectExists(BACKUP_BUCKET, "protected.txt")).isFalse();
    }
}
