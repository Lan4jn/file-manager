package com.lan4jn.file.dto;

import java.util.List;

public record ImportZonesRequest(List<ImportZoneItem> items) {
    public record ImportZoneItem(String physicalName, String displayName, String description, Boolean readOnly) {
    }
}
