package com.lan4jn.file.storage.routing;

import com.lan4jn.file.storage.StorageProperties;

import java.nio.file.Path;

/** 已解析的类型化数据源配置。通过编解码器处理持久化配置中的凭据。 */
public sealed interface StorageDatasourceConfig
        permits StorageDatasourceConfig.Fs, StorageDatasourceConfig.Minio, StorageDatasourceConfig.LocalEncrypted,
                StorageDatasourceConfig.RemoteAgent {

    record Fs(Path rootDir, long minFreeSpaceBytes, int trashRetentionDays) implements StorageDatasourceConfig {
    }

    record Minio(String endpoint, String accessKey, String secretKey, String publicUrl,
                 long connectTimeoutMs, long writeTimeoutMs, long readTimeoutMs) implements StorageDatasourceConfig {
        @Override
        public String toString() {
            return "Minio[credentials=******]";
        }
    }

    record RemoteAgent(String endpoint, String certSha256, String dataToken, String publicUrl,
                       long connectTimeoutMs, long writeTimeoutMs, long readTimeoutMs) implements StorageDatasourceConfig {
        @Override
        public String toString() {
            return "RemoteAgent[credentials=******]";
        }
    }

    record LocalEncrypted(StorageProperties.Local properties) implements StorageDatasourceConfig {
    }

    record LocalDiagnostics(boolean encryptionEnabled, String activeKeyId, long minFreeSpaceBytes) {
    }
}
