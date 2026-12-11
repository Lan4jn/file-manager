package com.lan4jn.file.storage;

public class StorageException extends RuntimeException {
    private final boolean requestRejected;

    public StorageException(String message) {
        this(message, null);
    }

    public StorageException(String message, Throwable cause) {
        this(message, cause, false);
    }

    StorageException(String message, Throwable cause, boolean requestRejected) {
        super(message, cause);
        this.requestRejected = requestRejected;
    }

    public boolean isRequestRejected() {
        return requestRejected;
    }
}
