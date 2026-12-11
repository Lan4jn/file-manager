package com.lan4jn.file.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

@Entity
@Table(name = "storage_object",
        uniqueConstraints = @UniqueConstraint(name = "uk_storage_object_bucket_key",
                columnNames = {"bucket_name", "object_key"}),
        indexes = {
                @Index(name = "idx_storage_object_parent", columnList = "bucket_name, status, parent_prefix"),
                @Index(name = "idx_storage_object_expire", columnList = "status, expire_at"),
                @Index(name = "idx_storage_object_blob", columnList = "blob_id"),
                @Index(name = "idx_storage_object_trash_batch", columnList = "trash_batch_id, bucket_name, status"),
                @Index(name = "idx_storage_object_trash_bucket", columnList = "status, bucket_name, deleted_at")
        })
public class StorageObjectEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, length = 64)
    private String id;

    @Column(name = "bucket_name", nullable = false, length = 128)
    private String bucketName;

    @Column(name = "object_key", nullable = false, length = 1000)
    private String objectKey;

    @Column(name = "original_key", length = 1000)
    private String originalKey;

    @Column(name = "parent_prefix", length = 1000)
    private String parentPrefix;

    @Column(name = "folder")
    private Boolean folder;

    @Column(name = "blob_id", length = 64)
    private String blobId;

    @Column(name = "plain_size")
    private Long plainSize;

    @Column(name = "stored_size")
    private Long storedSize;

    @Column(name = "content_type", length = 255)
    private String contentType;

    @Column(name = "sha256", length = 64)
    private String sha256;

    @Column(name = "etag", length = 128)
    private String etag;

    @Column(name = "encryption_version")
    private Integer encryptionVersion;

    @Column(name = "kek_id", length = 64)
    private String kekId;

    @Column(name = "encrypted_dek", length = 512)
    private String encryptedDek;

    @Column(name = "status", length = 32)
    private String status;

    @Column(name = "deleted_at")
    private Long deletedAt;

    @Column(name = "deleted_by", length = 128)
    private String deletedBy;

    @Column(name = "expire_at")
    private Long expireAt;

    @Column(name = "trash_batch_id", length = 64)
    private String trashBatchId;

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

    public String getBucketName() {
        return bucketName;
    }

    public void setBucketName(String bucketName) {
        this.bucketName = bucketName;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public String getOriginalKey() {
        return originalKey;
    }

    public void setOriginalKey(String originalKey) {
        this.originalKey = originalKey;
    }

    public String getParentPrefix() {
        return parentPrefix;
    }

    public void setParentPrefix(String parentPrefix) {
        this.parentPrefix = parentPrefix;
    }

    public Boolean getFolder() {
        return folder;
    }

    public void setFolder(Boolean folder) {
        this.folder = folder;
    }

    public String getBlobId() {
        return blobId;
    }

    public void setBlobId(String blobId) {
        this.blobId = blobId;
    }

    public Long getPlainSize() {
        return plainSize;
    }

    public void setPlainSize(Long plainSize) {
        this.plainSize = plainSize;
    }

    public Long getStoredSize() {
        return storedSize;
    }

    public void setStoredSize(Long storedSize) {
        this.storedSize = storedSize;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public String getSha256() {
        return sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    public Integer getEncryptionVersion() {
        return encryptionVersion;
    }

    public void setEncryptionVersion(Integer encryptionVersion) {
        this.encryptionVersion = encryptionVersion;
    }

    public String getKekId() {
        return kekId;
    }

    public void setKekId(String kekId) {
        this.kekId = kekId;
    }

    public String getEncryptedDek() {
        return encryptedDek;
    }

    public void setEncryptedDek(String encryptedDek) {
        this.encryptedDek = encryptedDek;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Long deletedAt) {
        this.deletedAt = deletedAt;
    }

    public String getDeletedBy() {
        return deletedBy;
    }

    public void setDeletedBy(String deletedBy) {
        this.deletedBy = deletedBy;
    }

    public Long getExpireAt() {
        return expireAt;
    }

    public void setExpireAt(Long expireAt) {
        this.expireAt = expireAt;
    }

    public String getTrashBatchId() {
        return trashBatchId;
    }

    public void setTrashBatchId(String trashBatchId) {
        this.trashBatchId = trashBatchId;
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
