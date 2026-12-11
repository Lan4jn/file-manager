package com.lan4jn.file.dto;

public record ZoneRecoverRequest(String replicaId, Boolean verifySha256) {
    public ZoneRecoverRequest {
        if (replicaId == null || replicaId.isBlank() || replicaId.length() > 64 || !replicaId.equals(replicaId.strip())) {
            throw new IllegalArgumentException("无效的副本 ID");
        }
        verifySha256 = verifySha256 == null || verifySha256;
    }
}
