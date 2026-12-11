package com.lan4jn.file.storage;

/** A rejected storage request, not evidence of an unavailable datasource. */
public class StorageRequestException extends StorageException {
    public StorageRequestException(String message) {
        this(message, null);
    }

    public StorageRequestException(String message, Throwable cause) {
        super(message, cause, true);
    }
}
