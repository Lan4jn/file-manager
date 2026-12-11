package com.lan4jn.file.dto;

import com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode;

public record ZoneReplicaDTO(String id, String zoneId, String replicaDatasourceId, String replicaDatasourceName,
                             String replicaDatasourceType, String replicaPhysicalName, SyncMode syncMode,
                             int priority, boolean enabled, Long lastSyncedAt, Long lastVerifiedAt, String lastError,
                             Long createTime, Long updateTime) {
}
