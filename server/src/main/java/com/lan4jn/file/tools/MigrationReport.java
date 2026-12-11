package com.lan4jn.file.tools;

import java.util.List;

/** Result of one migration pass. Counts exclude failed objects from successful copies. */
public record MigrationReport(boolean dryRun, int bucketsScanned, int bucketsCreated, long copied, long copiedBytes,
                              long skipped, long plannedCopies, long plannedBytes, List<Failure> failures) {
    public MigrationReport {
        failures = List.copyOf(failures);
    }

    /** Bucket/key are null when the failure occurred before reaching that scope. */
    public record Failure(String bucket, String key, String reason) {
    }
}
