package com.lan4jn.file.storage.replication;

import java.util.List;

public record ReconcileReport(String zoneId, int checkedReplicaCount, long comparedObjectCount,
                              long repairTasksQueued, long deleteTasksQueued, List<Failure> failures) {
    public ReconcileReport {
        failures = List.copyOf(failures);
    }

    public record Failure(String replicaId, String objectKey, String message) {
    }
}
