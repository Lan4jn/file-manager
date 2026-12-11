package com.lan4jn.file.storage.routing;

import com.lan4jn.file.storage.StorageException;

import java.util.Locale;

public enum StorageDatasourceType {
    FS, MINIO, LOCAL_ENCRYPTED, REMOTE_AGENT;

    public static StorageDatasourceType parse(String value) {
        if (value != null) {
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // 不回显未经验证的配置值。
            }
        }
        throw new StorageException("不支持的存储数据源类型");
    }
}
