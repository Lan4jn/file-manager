package com.lan4jn.file.controller;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.common.Result;
import com.lan4jn.file.dto.TrashEmptyRequest;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashPurgeRequest;
import com.lan4jn.file.dto.TrashRestoreRequest;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashStatusDTO;
import com.lan4jn.file.service.StorageTrashService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/trash")
public class TrashController {
    private final StorageTrashService trashService;

    public TrashController(StorageTrashService trashService) {
        this.trashService = trashService;
    }

    @GetMapping("/status")
    public Result<TrashStatusDTO> status() {
        return Result.success(trashService.getStatus());
    }

    @GetMapping("/list")
    public Result<PageResult<TrashItemDTO>> list(
            @RequestParam(value = "bucket", required = false) String bucket,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return Result.success(trashService.listItems(bucket, keyword, page, size));
    }

    @PostMapping("/restore")
    public Result<TrashRestoreResponse> restore(@RequestBody TrashRestoreRequest request) {
        return Result.success(trashService.restoreItems(request.ids(), request.conflictPolicy()));
    }

    @PostMapping("/purge")
    public Result<Map<String, Object>> purge(@RequestBody TrashPurgeRequest request) {
        return Result.success(trashService.purgeItems(request.ids()));
    }

    @PostMapping("/empty")
    public Result<Map<String, Object>> empty(@RequestBody TrashEmptyRequest request) {
        return Result.success(trashService.emptyTrash(request.bucket()));
    }
}
