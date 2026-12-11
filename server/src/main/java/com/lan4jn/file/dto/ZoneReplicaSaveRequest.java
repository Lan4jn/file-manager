package com.lan4jn.file.dto;

import com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode;

public record ZoneReplicaSaveRequest(String replicaDatasourceId, String replicaPhysicalName, SyncMode syncMode,
                                     Integer priority, Boolean enabled) {
    public ZoneReplicaSaveRequest {
        if (replicaDatasourceId == null || replicaDatasourceId.isBlank() || replicaDatasourceId.length() > 64
                || !replicaDatasourceId.equals(replicaDatasourceId.strip())) {
            throw new IllegalArgumentException("无效的副本数据源 ID");
        }
        if (replicaPhysicalName == null || replicaPhysicalName.isBlank() || replicaPhysicalName.length() > 255
                || !replicaPhysicalName.equals(replicaPhysicalName.strip())) {
            throw new IllegalArgumentException("无效的副本物理区名称");
        }
        if (priority != null && priority < 0) {
            throw new IllegalArgumentException("副本优先级不能为负数");
        }
        syncMode = syncMode == null ? SyncMode.ASYNC : syncMode;
        priority = priority == null ? 100 : priority;
        enabled = enabled == null || enabled;
    }
}
