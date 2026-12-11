package com.lan4jn.file.storage;

/** Per-entry totals. Stored bytes are not deduplicated when entries share a blob. */
public record TrashSummary(long itemCount, long size, long storedSize) {
}
