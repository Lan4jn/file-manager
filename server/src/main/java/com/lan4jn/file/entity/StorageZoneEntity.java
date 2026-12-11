package com.lan4jn.file.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

@Entity
@Table(name = "storage_zone",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_storage_zone_ds_physical", columnNames = {"datasource_id", "physical_name"}),
                @UniqueConstraint(name = "uk_storage_zone_ds_name", columnNames = {"datasource_id", "name"})
        },
        indexes = @Index(name = "idx_storage_zone_datasource", columnList = "datasource_id, status"))
public class StorageZoneEntity {

    @Id
    @Column(name = "id", nullable = false, length = 128)
    private String id;

    @Column(name = "datasource_id", nullable = false, length = 64)
    private String datasourceId;

    @Column(name = "name", nullable = false, length = 128)
    private String name;

    @Column(name = "physical_name", nullable = false, length = 255)
    private String physicalName;

    @Column(name = "description", length = 500)
    private String description;

    @Column(name = "read_only", nullable = false)
    private boolean readOnly;

    // ACTIVE or DISABLED.
    @Column(name = "status", nullable = false, length = 32)
    private String status;

    @Column(name = "create_time")
    private Long createTime;

    @Column(name = "update_time")
    private Long updateTime;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDatasourceId() {
        return datasourceId;
    }

    public void setDatasourceId(String datasourceId) {
        this.datasourceId = datasourceId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPhysicalName() {
        return physicalName;
    }

    public void setPhysicalName(String physicalName) {
        this.physicalName = physicalName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Long createTime) {
        this.createTime = createTime;
    }

    public Long getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(Long updateTime) {
        this.updateTime = updateTime;
    }
}
