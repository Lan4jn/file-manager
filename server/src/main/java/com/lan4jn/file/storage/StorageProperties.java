package com.lan4jn.file.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

@ConfigurationProperties(prefix = "storage")
public class StorageProperties {

    private String type = "minio";
    private String defaultBucket = "";
    private final Local local = new Local();

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getDefaultBucket() {
        return defaultBucket;
    }

    public void setDefaultBucket(String defaultBucket) {
        this.defaultBucket = defaultBucket;
    }

    public Local getLocal() {
        return local;
    }

    public String resolveDefaultBucket(String legacyDefaultBucket) {
        return defaultBucket == null || defaultBucket.isBlank() ? legacyDefaultBucket : defaultBucket.trim();
    }

    public static class Local {

        public static final int MIN_CHUNK_SIZE_BYTES = 65_536;
        public static final int MAX_CHUNK_SIZE_BYTES = 4_194_304;

        private String rootDir = "./data/storage";
        private long minFreeSpaceBytes = 536_870_912L;
        private int chunkSizeBytes = 1_048_576;
        private int trashRetentionDays = 7;
        private final Encryption encryption = new Encryption();

        public String getRootDir() {
            return rootDir;
        }

        public void setRootDir(String rootDir) {
            this.rootDir = rootDir;
        }

        public long getMinFreeSpaceBytes() {
            return minFreeSpaceBytes;
        }

        public void setMinFreeSpaceBytes(long minFreeSpaceBytes) {
            this.minFreeSpaceBytes = minFreeSpaceBytes;
        }

        public int getChunkSizeBytes() {
            return chunkSizeBytes;
        }

        public void setChunkSizeBytes(int chunkSizeBytes) {
            if (chunkSizeBytes < MIN_CHUNK_SIZE_BYTES || chunkSizeBytes > MAX_CHUNK_SIZE_BYTES) {
                throw new IllegalArgumentException("storage.local.chunk-size-bytes 必须介于 65536 和 4194304 之间");
            }
            this.chunkSizeBytes = chunkSizeBytes;
        }

        public int getTrashRetentionDays() {
            return trashRetentionDays;
        }

        public void setTrashRetentionDays(int trashRetentionDays) {
            if (trashRetentionDays < 0) {
                throw new IllegalArgumentException("storage.local.trash-retention-days 不能小于 0");
            }
            this.trashRetentionDays = trashRetentionDays;
        }

        public Encryption getEncryption() {
            return encryption;
        }

        public static class Encryption {

            private boolean enabled = true;
            private String activeKeyId = "v1";
            private String masterKey;
            private String masterKeyFile;
            private Map<String, String> keyRing = new LinkedHashMap<>();

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public String getActiveKeyId() {
                return activeKeyId;
            }

            public void setActiveKeyId(String activeKeyId) {
                this.activeKeyId = activeKeyId;
            }

            public String getMasterKey() {
                return masterKey;
            }

            public void setMasterKey(String masterKey) {
                this.masterKey = masterKey;
            }

            public String getMasterKeyFile() {
                return masterKeyFile;
            }

            public void setMasterKeyFile(String masterKeyFile) {
                this.masterKeyFile = masterKeyFile;
            }

            public Map<String, String> getKeyRing() {
                return keyRing;
            }

            public void setKeyRing(Map<String, String> keyRing) {
                this.keyRing = keyRing == null ? new LinkedHashMap<>() : new LinkedHashMap<>(keyRing);
            }
        }
    }
}
