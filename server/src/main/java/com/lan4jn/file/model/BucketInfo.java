package com.lan4jn.file.model;

import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneEntity;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

public class BucketInfo {
    private String zoneId;
    private String displayName;
    private String physicalName;
    private String datasourceId;
    private String datasourceName;
    private String datasourceType;
    private boolean readOnly;
    private String description;
    private LocalDateTime creationDate;
    private Long objectCount;
    private Long totalSize;
    private Boolean compatible;
    private String statsStatus;
    private String statsErrorMessage;
    private LocalDateTime statsUpdatedAt;

    public static BucketInfo fromZone(StorageZoneEntity zone, StorageDatasourceEntity datasource) {
        BucketInfo info = new BucketInfo();
        info.setZoneId(zone.getId());
        info.setDisplayName(zone.getName());
        info.setPhysicalName(zone.getPhysicalName());
        info.setDescription(zone.getDescription());
        info.setDatasourceId(zone.getDatasourceId());
        if (datasource != null) {
            info.setDatasourceName(datasource.getName());
            info.setDatasourceType(datasource.getType());
        }
        info.setReadOnly(zone.isReadOnly() || (datasource != null && datasource.isReadOnly()));
        if (zone.getCreateTime() != null) {
            info.setCreationDate(LocalDateTime.ofInstant(Instant.ofEpochMilli(zone.getCreateTime()),
                    ZoneId.systemDefault()));
        }
        info.setCompatible(isS3CompatibleBucketName(zone.getPhysicalName()));
        info.setObjectCount(0L);
        info.setTotalSize(0L);
        return info;
    }

    public static boolean isS3CompatibleBucketName(String bucketName) {
        return bucketName != null && bucketName.length() >= 3 && bucketName.length() <= 63
                && bucketName.matches("^[a-z0-9][a-z0-9.-]*[a-z0-9]$") && !bucketName.contains("..")
                && !bucketName.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+$");
    }

    public String getName() {
        return zoneId;
    }

    public void setName(String name) {
        this.zoneId = name;
    }

    public String getZoneId() {
        return zoneId;
    }

    public void setZoneId(String zoneId) {
        this.zoneId = zoneId;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getPhysicalName() {
        return physicalName;
    }

    public void setPhysicalName(String physicalName) {
        this.physicalName = physicalName;
    }

    public String getDatasourceId() {
        return datasourceId;
    }

    public void setDatasourceId(String datasourceId) {
        this.datasourceId = datasourceId;
    }

    public String getDatasourceName() {
        return datasourceName;
    }

    public void setDatasourceName(String datasourceName) {
        this.datasourceName = datasourceName;
    }

    public String getDatasourceType() {
        return datasourceType;
    }

    public void setDatasourceType(String datasourceType) {
        this.datasourceType = datasourceType;
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public LocalDateTime getCreationDate() {
        return creationDate;
    }

    public void setCreationDate(LocalDateTime creationDate) {
        this.creationDate = creationDate;
    }

    public Long getObjectCount() {
        return objectCount;
    }

    public void setObjectCount(Long objectCount) {
        this.objectCount = objectCount;
    }

    public Long getTotalSize() {
        return totalSize;
    }

    public void setTotalSize(Long totalSize) {
        this.totalSize = totalSize;
    }

    public Boolean getCompatible() {
        return compatible;
    }

    public void setCompatible(Boolean compatible) {
        this.compatible = compatible;
    }

    public String getStatsStatus() {
        return statsStatus;
    }

    public void setStatsStatus(String statsStatus) {
        this.statsStatus = statsStatus;
    }

    public String getStatsErrorMessage() {
        return statsErrorMessage;
    }

    public void setStatsErrorMessage(String statsErrorMessage) {
        this.statsErrorMessage = statsErrorMessage;
    }

    public LocalDateTime getStatsUpdatedAt() {
        return statsUpdatedAt;
    }

    public void setStatsUpdatedAt(LocalDateTime statsUpdatedAt) {
        this.statsUpdatedAt = statsUpdatedAt;
    }
}
