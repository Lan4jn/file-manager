package com.lan4jn.file.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record StorageHealthResponse(String providerType, boolean healthy, boolean encryptionEnabled,
                                    Long usableSpaceBytes, Long totalSpaceBytes, Long minFreeSpaceBytes,
                                    boolean supportsTrash, long trashItemCount, long trashPlainSizeBytes,
                                    long trashStoredSizeBytes, long stagingFileCount, long stagingTotalBytes,
                                    String message, List<Datasource> datasources) {
    public static StorageHealthResponse from(StorageHealthDTO health) {
        return new StorageHealthResponse(health.providerType(), health.healthy(), health.encryptionEnabled(),
                health.usableSpaceBytes(), health.totalSpaceBytes(), health.minFreeSpaceBytes(), health.supportsTrash(),
                health.trashItemCount(), health.trashPlainSizeBytes(), health.trashStoredSizeBytes(),
                health.stagingFileCount(), health.stagingTotalBytes(), health.healthy() ? "OK" : "存储健康诊断异常",
                health.datasources().stream().map(Datasource::from).toList());
    }

    public record Datasource(String id, String name, String type, boolean enabled, boolean readOnly,
                             boolean defaultSource, boolean healthy, boolean encryptionEnabled, Long usableSpaceBytes,
                             Long totalSpaceBytes, long zoneCount, String message) {
        private static Datasource from(DatasourceHealthDTO source) {
            String message = !source.enabled() ? "数据源已禁用" : source.healthy() ? "OK" : "数据源不可用";
            return new Datasource(source.id(), source.name(), source.type(), source.enabled(), source.readOnly(),
                    source.defaultSource(), source.healthy(), source.encryptionEnabled(), source.usableSpaceBytes(),
                    source.totalSpaceBytes(), source.zoneCount(), message);
        }
    }
}
