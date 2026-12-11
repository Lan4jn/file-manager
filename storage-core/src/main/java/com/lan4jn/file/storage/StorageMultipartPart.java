package com.lan4jn.file.storage;

public record StorageMultipartPart(int partNumber, String etag, long size) {
}
