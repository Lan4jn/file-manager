package com.lan4jn.file.dto;

import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;

public record ReplicationTaskDTO(String id, String zoneId, String replicaId, Operation operation, String objectKey,
                                 String targetKey, Long expectedSize, String expectedSha256, Status status,
                                 int retryCount, int maxRetries, Long nextRetryAt, String lastError, Long createTime,
                                 Long updateTime) {
}
