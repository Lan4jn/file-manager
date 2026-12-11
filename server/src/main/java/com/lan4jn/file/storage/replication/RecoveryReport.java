package com.lan4jn.file.storage.replication;

import java.util.List;

public record RecoveryReport(String zoneId, String replicaId, long successCount, long skippedCount,
                             long bytesCopied, List<Failure> failures) {
    public RecoveryReport {
        failures = List.copyOf(failures);
    }

    public record Failure(String objectKey, String message) {
    }
}
