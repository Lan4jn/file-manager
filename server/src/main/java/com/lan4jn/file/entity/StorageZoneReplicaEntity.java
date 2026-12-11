package com.lan4jn.file.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.ColumnDefault;

@Entity
@Table(name = "storage_zone_replica",
        uniqueConstraints = @UniqueConstraint(name = "uk_zone_replica_ds",
                columnNames = {"zone_id", "replica_datasource_id"}),
        indexes = @Index(name = "idx_zone_replica_zone", columnList = "zone_id, enabled, priority"))
public class StorageZoneReplicaEntity {

    public enum SyncMode {
        ASYNC, SYNC
    }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, length = 64)
    private String id;

    @Column(name = "zone_id", nullable = false, length = 128)
    private String zoneId;

    @Column(name = "replica_datasource_id", nullable = false, length = 64)
    private String replicaDatasourceId;

    @Column(name = "replica_physical_name", nullable = false, length = 255)
    private String replicaPhysicalName;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_mode", nullable = false, length = 16)
    private SyncMode syncMode;

    @ColumnDefault("100")
    @Column(name = "priority", nullable = false)
    private int priority = 100;

    @ColumnDefault("1")
    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @ColumnDefault("0")
    @Column(name = "recovery_incomplete", nullable = false)
    private boolean recoveryIncomplete;

    @Column(name = "last_synced_at")
    private Long lastSyncedAt;

    @Column(name = "last_verified_at")
    private Long lastVerifiedAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "create_time")
    private Long createTime;

    @Column(name = "update_time")
    private Long updateTime;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getZoneId() {
        return zoneId;
    }

    public void setZoneId(String zoneId) {
        this.zoneId = zoneId;
    }

    public String getReplicaDatasourceId() {
        return replicaDatasourceId;
    }

    public void setReplicaDatasourceId(String replicaDatasourceId) {
        this.replicaDatasourceId = replicaDatasourceId;
    }

    public String getReplicaPhysicalName() {
        return replicaPhysicalName;
    }

    public void setReplicaPhysicalName(String replicaPhysicalName) {
        this.replicaPhysicalName = replicaPhysicalName;
    }

    public SyncMode getSyncMode() {
        return syncMode;
    }

    public void setSyncMode(SyncMode syncMode) {
        this.syncMode = syncMode;
    }

    public int getPriority() {
        return priority;
    }

    public void setPriority(int priority) {
        this.priority = priority;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isRecoveryIncomplete() {
        return recoveryIncomplete;
    }

    public void setRecoveryIncomplete(boolean recoveryIncomplete) {
        this.recoveryIncomplete = recoveryIncomplete;
    }

    public Long getLastSyncedAt() {
        return lastSyncedAt;
    }

    public void setLastSyncedAt(Long lastSyncedAt) {
        this.lastSyncedAt = lastSyncedAt;
    }

    public Long getLastVerifiedAt() {
        return lastVerifiedAt;
    }

    public void setLastVerifiedAt(Long lastVerifiedAt) {
        this.lastVerifiedAt = lastVerifiedAt;
    }

    public String getLastError() {
        return lastError;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
    }

    public Long getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Long createTime) {
        this.createTime = createTime;
    }

    public Long getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(Long updateTime) {
        this.updateTime = updateTime;
    }
}
