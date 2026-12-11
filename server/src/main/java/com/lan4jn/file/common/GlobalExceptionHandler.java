package com.lan4jn.file.common;

import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.utils.ClientDisconnectUtils;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.ClientAbortException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LogManager.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public Result<Void> handleIllegalArgumentException(IllegalArgumentException e) {
        if (isStorageFailure(e)) {
            return publicStorageFailure(e);
        }
        log.warn("Invalid request: {}", e.getMessage());
        return Result.error(400, e.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public Result<Void> handleIllegalStateException(IllegalStateException e, HttpServletResponse response) {
        if (ignoreClientAbort(e)) {
            return null;
        }
        if (isStorageFailure(e)) {
            return publicStorageFailure(e);
        }
        log.warn("Conflict request: {}", e.getMessage());
        return Result.error(409, e.getMessage());
    }

    @ExceptionHandler(SecurityException.class)
    public Result<Void> handleSecurityException(SecurityException e) {
        if (isStorageFailure(e)) {
            return publicStorageFailure(e);
        }
        log.warn("Forbidden request: {}", e.getMessage());
        return Result.error(403, e.getMessage());
    }

    @ExceptionHandler(RuntimeException.class)
    public Result<Void> handleRuntimeException(RuntimeException e, HttpServletResponse response) {
        if (ignoreClientAbort(e)) {
            return null;
        }
        if (isStorageFailure(e)) {
            return publicStorageFailure(e);
        }
        log.error("Runtime exception: {}", e.getMessage(), e);
        return Result.error(e.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> handleHttpMessageNotReadableException(HttpMessageNotReadableException e) {
        log.warn("Malformed request body: {}", e.getMessage());
        return Result.error(400, "请求体格式错误");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public Result<Void> handleMaxUploadSizeExceededException(MaxUploadSizeExceededException e) {
        log.error("File size exceeds limit: {}", e.getMessage());
        return Result.error(413, "文件大小超出限制");
    }

    @ExceptionHandler({ClientAbortException.class, AsyncRequestNotUsableException.class})
    public void handleClientAbort(Exception e, HttpServletResponse response) {
        // The response argument marks the request handled without going through a body converter.
        ignoreClientAbort(e);
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<Result<Void>> handleRouteNotFound() {
        return ResponseEntity.status(404).body(Result.error(404, "请求的资源不存在"));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(e.getStatusCode()).headers(e.getHeaders())
                .body(Result.error(405, "不支持此请求方法"));
    }

    @ExceptionHandler(Exception.class)
    public Result<Void> handleException(Exception e, HttpServletResponse response) {
        if (ignoreClientAbort(e)) {
            return null;
        }
        log.error("Unexpected error: {}", e.getMessage(), e);
        return Result.error("系统异常");
    }

    private static boolean isStorageFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof StorageException) {
                return true;
            }
        }
        return false;
    }

    private static Result<Void> publicStorageFailure(Throwable failure) {
        log.warn("Storage operation failed ({})", failure.getClass().getSimpleName());
        return Result.error("存储操作失败");
    }

    boolean isClientAbort(Throwable throwable) {
        return ClientDisconnectUtils.isClientAbort(throwable);
    }

    private boolean ignoreClientAbort(Throwable error) {
        if (!isClientAbort(error)) {
            return false;
        }
        log.debug("Client disconnected during response write ({})", error.getClass().getSimpleName());
        return true;
    }
}
