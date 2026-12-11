package com.lan4jn.file.storage;

import java.time.LocalDateTime;

public record StorageObjectStat(String objectName, long size, String contentType, String etag,
                                LocalDateTime lastModified, String sha256) {
}
