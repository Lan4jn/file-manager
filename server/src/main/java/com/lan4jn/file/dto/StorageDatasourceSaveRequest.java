package com.lan4jn.file.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public class StorageDatasourceSaveRequest {
    private static final Set<String> CONFIG_FIELDS = Set.of(
            "rootDir", "minFreeSpaceBytes", "trashRetentionDays", "chunkSizeBytes", "encryptionEnabled",
            "activeKeyId", "masterKey", "masterKeyFile", "keyRing", "keys", "endpoint", "publicUrl",
            "accessKey", "secretKey", "connectTimeoutMs", "writeTimeoutMs", "readTimeoutMs");

    private String name;
    private String type;
    private Boolean readOnly;
    private Boolean enabled;
    private Boolean defaultSource;
    private String description;
    private Map<String, Object> config;
    private final Map<String, Object> flattenedConfig = new LinkedHashMap<>();

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public Boolean getReadOnly() {
        return readOnly;
    }

    public void setReadOnly(Boolean readOnly) {
        this.readOnly = readOnly;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Boolean getDefaultSource() {
        return defaultSource;
    }

    public void setDefaultSource(Boolean defaultSource) {
        this.defaultSource = defaultSource;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    public Map<String, Object> getConfig() {
        Map<String, Object> merged = new LinkedHashMap<>(flattenedConfig);
        if (config != null) {
            // 同名配置优先采用显式 config 内的值，与 JSON 属性顺序无关。
            merged.putAll(config);
        }
        return merged;
    }

    public void setConfig(Map<String, Object> config) {
        this.config = config == null ? null : new LinkedHashMap<>(config);
    }

    @JsonAnySetter
    private void captureConfigField(String name, Object value) {
        if (CONFIG_FIELDS.contains(name)) {
            flattenedConfig.put(name, value);
        }
    }
}
