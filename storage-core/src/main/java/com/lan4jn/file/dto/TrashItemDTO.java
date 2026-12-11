package com.lan4jn.file.dto;

import java.time.Instant;

public record TrashItemDTO(String id, String bucketName, String originalKey, String fileName, boolean folder,
                           long plainSize, long storedSize, String sha256, Instant deletedAt,
                           Instant expireAt, String deletedBy, String zoneName, String datasourceId,
                           String datasourceName) {
    public TrashItemDTO(String id, String bucketName, String originalKey, String fileName, boolean folder,
                        long plainSize, long storedSize, String sha256, Instant deletedAt,
                        Instant expireAt, String deletedBy) {
        this(id, bucketName, originalKey, fileName, folder, plainSize, storedSize, sha256, deletedAt, expireAt,
                deletedBy, bucketName, null, null);
    }

    public TrashItemDTO withZoneMetadata(String zoneName, String datasourceId, String datasourceName) {
        return new TrashItemDTO(id, bucketName, originalKey, fileName, folder, plainSize, storedSize, sha256,
                deletedAt, expireAt, deletedBy, zoneName, datasourceId, datasourceName);
    }
}
