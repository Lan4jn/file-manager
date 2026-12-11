package com.lan4jn.file.dto;

/** Public diagnostics for a datasource, intentionally excluding configuration and credentials. */
public record DatasourceHealthDTO(String id, String name, String type, boolean enabled, boolean readOnly,
                                  boolean defaultSource, boolean healthy, boolean encryptionEnabled,
                                  Long usableSpaceBytes, Long totalSpaceBytes, long zoneCount, String message) {
}
