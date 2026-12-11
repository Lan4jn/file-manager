package com.lan4jn.file.storage;

/** One recoverable item. Timestamps are Unix epoch milliseconds. */
public record TrashEntry(String id, String zoneName, String originalKey, boolean folder, long size,
                         long storedSize, String deletedBy, long deletedAt, long expireAt) {
}
