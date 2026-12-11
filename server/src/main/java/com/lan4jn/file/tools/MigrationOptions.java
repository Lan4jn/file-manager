package com.lan4jn.file.tools;

import java.util.List;

/** Options for one migration pass. An empty bucket list selects all source buckets. */
public record MigrationOptions(boolean dryRun, boolean skipExisting, boolean verifyAfterCopy,
                               List<String> includeBuckets) {
    public MigrationOptions {
        includeBuckets = List.copyOf(includeBuckets).stream().map(String::trim).distinct().toList();
        if (includeBuckets.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("app.storage-migration.include-buckets 不能包含空桶名");
        }
    }
}
