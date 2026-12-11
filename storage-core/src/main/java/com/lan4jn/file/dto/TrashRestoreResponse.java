package com.lan4jn.file.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

public record TrashRestoreResponse(int restoredCount, List<TrashRestoreConflict> conflicts, List<String> restoredKeys,
                                   @JsonIgnore List<RestoredTarget> restoredTargets) {
    public TrashRestoreResponse(int restoredCount, List<TrashRestoreConflict> conflicts, List<String> restoredKeys) {
        this(restoredCount, conflicts, restoredKeys, List.of());
    }

    public record RestoredTarget(String bucketName, String targetKey) {
    }
}
