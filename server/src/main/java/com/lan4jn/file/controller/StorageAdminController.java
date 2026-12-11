package com.lan4jn.file.controller;

import com.lan4jn.file.common.Result;
import com.lan4jn.file.dto.StorageHealthResponse;
import com.lan4jn.file.rbac.PermissionCodes;
import com.lan4jn.file.service.PermissionAssertService;
import com.lan4jn.file.service.PermissionSnapshot;
import com.lan4jn.file.service.StorageHealthService;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/storage")
@PreAuthorize("hasRole('ADMIN')")
public class StorageAdminController {
    private static final Logger log = LogManager.getLogger(StorageAdminController.class);

    private final StorageHealthService health;
    private final PermissionAssertService permissions;

    public StorageAdminController(StorageHealthService health, PermissionAssertService permissions) {
        this.health = health;
        this.permissions = permissions;
    }

    @GetMapping("/health")
    public ResponseEntity<Result<StorageHealthResponse>> getHealth() {
        PermissionSnapshot actor = permissions.currentSnapshot();
        if (!actor.superAdmin() && !actor.apiPermissions().contains(PermissionCodes.API_CONFIG_MANAGE)
                && !actor.apiPermissions().contains(PermissionCodes.SYSTEM_CONFIG_ACCESS)) {
            return forbidden();
        }
        return ResponseEntity.ok(Result.success(StorageHealthResponse.from(health.getHealth())));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Result<StorageHealthResponse>> handleHealthRequestFailure(RuntimeException failure) {
        if (failure instanceof SecurityException || failure instanceof AccessDeniedException) {
            return forbidden();
        }
        log.warn("Storage health request failed ({})", failure.getClass().getSimpleName());
        return ResponseEntity.internalServerError().body(Result.error("存储健康诊断暂不可用"));
    }

    private static ResponseEntity<Result<StorageHealthResponse>> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Result.error(403, "缺少系统配置访问权限"));
    }
}
