package com.lan4jn.file.dto;

public record TrashStatusDTO(boolean supported, String providerType, int retentionDays,
                             long itemCount, long totalPlainSize, long totalStoredSize) {
}
