package com.lan4jn.file.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record StorageHealthDTO(String providerType, boolean healthy, boolean encryptionEnabled, String activeKeyId,
                               Long usableSpaceBytes, Long totalSpaceBytes, Long minFreeSpaceBytes,
                               boolean supportsTrash, long trashItemCount, long trashPlainSizeBytes,
                               long trashStoredSizeBytes, long stagingFileCount, long stagingTotalBytes,
                               String message, List<DatasourceHealthDTO> datasources,
                               long replicaCount, long pendingTaskCount, long deadTaskCount) {
    public StorageHealthDTO(String providerType, boolean healthy, boolean encryptionEnabled, String activeKeyId,
                            Long usableSpaceBytes, Long totalSpaceBytes, Long minFreeSpaceBytes,
                            boolean supportsTrash, long trashItemCount, long trashPlainSizeBytes,
                            long trashStoredSizeBytes, long stagingFileCount, long stagingTotalBytes,
                            String message, List<DatasourceHealthDTO> datasources) {
        this(providerType, healthy, encryptionEnabled, activeKeyId, usableSpaceBytes, totalSpaceBytes, minFreeSpaceBytes,
                supportsTrash, trashItemCount, trashPlainSizeBytes, trashStoredSizeBytes, stagingFileCount,
                stagingTotalBytes, message, datasources, 0, 0, 0);
    }
    public StorageHealthDTO(String providerType, boolean healthy, boolean encryptionEnabled, String activeKeyId,
                            Long usableSpaceBytes, Long totalSpaceBytes, Long minFreeSpaceBytes,
                            boolean supportsTrash, long trashItemCount, long trashPlainSizeBytes,
                            long trashStoredSizeBytes, long stagingFileCount, long stagingTotalBytes, String message) {
        this(providerType, healthy, encryptionEnabled, activeKeyId, usableSpaceBytes, totalSpaceBytes, minFreeSpaceBytes,
                supportsTrash, trashItemCount, trashPlainSizeBytes, trashStoredSizeBytes, stagingFileCount,
                stagingTotalBytes, message, List.of());
    }
}
