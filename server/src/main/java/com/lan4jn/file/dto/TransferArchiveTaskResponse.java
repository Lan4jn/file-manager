package com.lan4jn.file.dto;

import com.lan4jn.file.entity.TransferArchiveTask;

public record TransferArchiveTaskResponse(Long id, String taskType, String scene, String status, String stage,
                                          String ownerUsername, String bucketName, Integer fileCountTotal,
                                          Integer fileCountProcessed, Long bytesWritten, String archiveFileName,
                                          String shareCode, Long createTime, Long finishTime, Long expireTime,
                                          String errorMessage, String downloadUrl) {
    public static TransferArchiveTaskResponse from(TransferArchiveTask task) {
        String message = task.getErrorMessage() != null || "FAILED".equals(task.getStatus()) ? "归档任务失败" : null;
        return new TransferArchiveTaskResponse(task.getId(), task.getTaskType(), task.getScene(), task.getStatus(),
                task.getStage(), task.getOwnerUsername(), task.getBucketName(), task.getFileCountTotal(),
                task.getFileCountProcessed(), task.getBytesWritten(), task.getArchiveFileName(), task.getShareCode(),
                task.getCreateTime(), task.getFinishTime(), task.getExpireTime(), message, task.getDownloadUrl());
    }
}
