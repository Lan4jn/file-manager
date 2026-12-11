package com.lan4jn.file.dto;

import java.util.Map;

public record StorageDatasourceDTO(String id, String name, String type, boolean readOnly, boolean enabled,
                                   boolean defaultSource, String description, Long createTime, Long updateTime,
                                   long zoneCount, boolean healthy, Long usableSpaceBytes, Long totalSpaceBytes,
                                   String healthMessage, Map<String, Object> config) {
}
