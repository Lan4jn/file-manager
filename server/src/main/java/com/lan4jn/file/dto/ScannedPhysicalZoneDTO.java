package com.lan4jn.file.dto;

public record ScannedPhysicalZoneDTO(String physicalName, boolean alreadyImported, String existingZoneId,
                                     String suggestedName) {
}
