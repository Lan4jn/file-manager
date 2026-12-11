package com.lan4jn.file.storage;

import java.time.LocalDateTime;

public record StorageObjectSummary(String objectName, long size, boolean dir, LocalDateTime lastModified, String etag) {
}
