package com.lan4jn.file.storage;

public record StorageHealth(String providerType, boolean healthy, boolean encryptionEnabled, String message,
                            Long usableSpaceBytes, Long totalSpaceBytes, long stagingFileCount, long stagingTotalBytes) {
    public StorageHealth(String providerType, boolean healthy, boolean encryptionEnabled, String message,
                         Long usableSpaceBytes, Long totalSpaceBytes) {
        this(providerType, healthy, encryptionEnabled, message, usableSpaceBytes, totalSpaceBytes, 0, 0);
    }
}
