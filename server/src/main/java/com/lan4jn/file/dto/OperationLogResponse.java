package com.lan4jn.file.dto;

import com.lan4jn.file.model.OperationLog;

import java.time.LocalDateTime;

public record OperationLogResponse(Long id, Long operatorUserId, String operatorUsername, String module, String action,
                                   String targetType, String targetId, String targetName, Boolean success,
                                   String errorMessage, String bucketName, String objectName, String requestMethod,
                                   String requestPath, String clientIp, String detailJson, LocalDateTime createTime) {
    public static OperationLogResponse from(OperationLog row) {
        return new OperationLogResponse(row.getId(), row.getOperatorUserId(), row.getOperatorUsername(),
                row.getModule(), row.getAction(), row.getTargetType(), row.getTargetId(), row.getTargetName(),
                row.getSuccess(), publicErrorMessage(row), row.getBucketName(), row.getObjectName(),
                row.getRequestMethod(), row.getRequestPath(), row.getClientIp(), row.getDetailJson(), row.getCreateTime());
    }

    private static String publicErrorMessage(OperationLog row) {
        String message = row.getErrorMessage();
        if (message == null || row.getModule() == null) {
            return message;
        }
        return switch (row.getModule()) {
            case "FILE" -> "CREATE_FOLDER".equals(row.getAction()) ? "创建文件夹失败" : "文件操作失败";
            case "SHARE" -> "分享操作失败";
            case "TRASH" -> "回收站操作失败";
            default -> message;
        };
    }
}
