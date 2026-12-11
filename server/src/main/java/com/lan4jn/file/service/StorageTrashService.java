package com.lan4jn.file.service;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.dto.TrashStatusDTO;
import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.rbac.BucketAction;
import com.lan4jn.file.rbac.PermissionCodes;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.TransferUploadSessionRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashSummary;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@Service
public class StorageTrashService {
    private static final Logger log = LoggerFactory.getLogger(StorageTrashService.class);

    private final ObjectStorageProvider storage;
    private final StorageObjectRepository objects;
    private final TransferUploadSessionRepository uploads;
    private final PermissionAssertService permissions;
    private final OperationLogService audit;
    private volatile boolean applicationReady;

    public StorageTrashService(ObjectStorageProvider storage, StorageObjectRepository objects,
                               TransferUploadSessionRepository uploads, PermissionAssertService permissions,
                               OperationLogService audit) {
        this.storage = storage;
        this.objects = objects;
        this.uploads = uploads;
        this.permissions = permissions;
        this.audit = audit;
    }

    public TrashStatusDTO getStatus() {
        TrashCapableProvider provider = trashProvider();
        if (provider == null) {
            return new TrashStatusDTO(false, storage.providerType(), 0, 0, 0, 0);
        }
        PermissionSnapshot actor = permissions.currentSnapshot();
        TrashTotals totals = hasApi(actor, PermissionCodes.API_FILE_BROWSE)
                ? TrashTotals.fromSummary(provider.summarizeVisibleTrash(zone -> hasBucket(actor, zone, BucketAction.LIST_FILE)))
                : TrashTotals.EMPTY;
        return new TrashStatusDTO(true, storage.providerType(), provider.trashRetentionDays(),
                totals.itemCount(), totals.plainSize(), totals.storedSize());
    }

    // Global totals for the separately authorized storage admin diagnostics; not a user trash status.
    TrashTotals getHealthTotals() {
        if (!storage.supportsTrash()) {
            return TrashTotals.EMPTY;
        }
        if (storage instanceof TrashCapableProvider provider) {
            return TrashTotals.fromSummary(provider.summarizeTrash(null));
        }
        // Compatibility for the legacy health probe, which only declares the supportsTrash flag.
        Object[] totals = objects.trashTotals("TRASHED").get(0);
        return new TrashTotals(((Number) totals[0]).longValue(), ((Number) totals[1]).longValue(),
                ((Number) totals[2]).longValue());
    }

    record TrashTotals(long itemCount, long plainSize, long storedSize) {
        static final TrashTotals EMPTY = new TrashTotals(0, 0, 0);

        private static TrashTotals fromSummary(TrashSummary totals) {
            return new TrashTotals(totals.itemCount(), totals.size(), totals.storedSize());
        }
    }

    public PageResult<TrashItemDTO> listItems(String bucket, String keyword, int page, int pageSize) {
        int normalizedPage = Math.max(1, page);
        int normalizedSize = pageSize <= 0 ? 20 : Math.min(pageSize, 200);
        PermissionSnapshot actor = permissions.currentSnapshot();
        requireApi(actor, PermissionCodes.API_FILE_BROWSE);
        TrashCapableProvider provider = trashProvider();
        if (provider == null) {
            return new PageResult<>(List.of(), 0, normalizedPage, normalizedSize);
        }
        String scope = optionalText(bucket);
        if (scope != null) {
            requireBucket(actor, scope, BucketAction.LIST_FILE);
        }
        PageResult<TrashItemDTO> result = provider.listTrashPage(scope, zone -> hasBucket(actor, zone, BucketAction.LIST_FILE),
                optionalText(keyword), normalizedPage, normalizedSize);
        if (storage instanceof ZoneRoutingStorageProvider routing && !result.getItems().isEmpty()) {
            Map<String, BucketInfo> metadata = routing.describeZones(result.getItems().stream()
                    .map(TrashItemDTO::bucketName).distinct().toList());
            result.setItems(result.getItems().stream().map(item -> {
                BucketInfo zone = metadata.get(item.bucketName());
                return zone == null ? item : item.withZoneMetadata(zone.getDisplayName(), zone.getDatasourceId(),
                        zone.getDatasourceName());
            }).toList());
        }
        return result;
    }

    public TrashRestoreResponse restoreItems(List<String> ids, String conflictPolicy) {
        return audited("RESTORE", null, actor -> {
            TrashCapableProvider provider = requireTrashProvider();
            TrashRestoreStrategy strategy = strategy(conflictPolicy);
            requireIds(ids);
            return provider.restoreTrashBatch(ids, strategy, actor.username(), zone -> {
                if (!hasBucket(actor, zone, BucketAction.UPLOAD)) {
                    requireBucket(actor, zone, BucketAction.DELETE);
                }
            });
        });
    }

    public Map<String, Object> purgeItems(List<String> ids) {
        return audited("PURGE", null, actor -> {
            TrashCapableProvider provider = requireTrashProvider();
            requireIds(ids);
            int count = provider.purgeTrashBatch(ids, zone -> requireBucket(actor, zone, BucketAction.DELETE));
            return Map.of("purgedCount", count);
        });
    }

    public Map<String, Object> emptyTrash(String bucket) {
        return audited("EMPTY", bucket, actor -> {
            if (bucket != null && bucket.isBlank()) {
                throw new IllegalArgumentException("无效的存储桶名称");
            }
            String scope = optionalText(bucket);
            if (scope != null) {
                requireBucket(actor, scope, BucketAction.DELETE);
            }
            int count = requireTrashProvider().emptyTrashZones(scope, zone -> hasBucket(actor, zone, BucketAction.DELETE));
            return Map.of("purgedCount", count);
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    void enableScheduledGarbageCollection() {
        applicationReady = true;
    }

    @Scheduled(fixedDelayString = "${storage.local.gc-interval-ms:3600000}")
    void collectGarbageOnSchedule() {
        if (applicationReady) {
            collectGarbage();
        }
    }

    public void collectGarbage() {
        TrashCapableProvider provider = trashProvider();
        if (provider == null) {
            return;
        }
        Instant now = Instant.now();
        try {
            provider.collectGarbage(now, id -> uploads.existsByMinioUploadIdAndStatusAndExpireTimeGreaterThan(
                    id, "UPLOADING", now.toEpochMilli()));
        } catch (RuntimeException e) {
            log.warn("Could not collect garbage for storage provider {}", provider.providerType(), e);
        }
    }

    private static boolean hasApi(PermissionSnapshot actor, String permission) {
        return actor.superAdmin() || actor.apiPermissions().contains(permission);
    }

    private static void requireApi(PermissionSnapshot actor, String permission) {
        if (!hasApi(actor, permission)) {
            throw new SecurityException("缺少接口权限: " + permission);
        }
    }

    private static boolean hasBucket(PermissionSnapshot actor, String bucket, String action) {
        if (actor.superAdmin()) {
            return true;
        }
        Set<String> actions = actor.bucketPermissions().getOrDefault(bucket, Set.of());
        if (actions.isEmpty()) {
            actions = actor.bucketPermissions().getOrDefault(BucketAction.ALL_BUCKETS, Set.of());
        }
        return actions.contains(action) || actions.contains(BucketAction.ALL_ACTIONS);
    }

    private static void requireBucket(PermissionSnapshot actor, String bucket, String action) {
        if (!hasBucket(actor, bucket, action)) {
            throw new SecurityException("缺少桶权限: bucket=" + bucket + ", action=" + action);
        }
    }

    private <T> T audited(String action, String bucket, Function<PermissionSnapshot, T> operation) {
        PermissionSnapshot actor = permissions.currentSnapshot();
        try {
            requireApi(actor, PermissionCodes.API_FILE_OPERATE);
            T result = operation.apply(actor);
            audit.safeRecord(actor.username(), "TRASH", action, "TRASH", null, null, true, null, bucket, null, null);
            return result;
        } catch (RuntimeException e) {
            audit.safeRecord(actor.username(), "TRASH", action, "TRASH", null, null, false,
                    e.getClass().getSimpleName(), bucket, null, null);
            throw e;
        }
    }

    private TrashCapableProvider trashProvider() {
        return storage.supportsTrash() && storage instanceof TrashCapableProvider provider ? provider : null;
    }

    private TrashCapableProvider requireTrashProvider() {
        TrashCapableProvider provider = trashProvider();
        if (provider == null) {
            throw new UnsupportedOperationException("当前存储不支持回收站");
        }
        return provider;
    }

    private static void requireIds(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("请选择有效的回收站项目");
        }
    }

    private static TrashRestoreStrategy strategy(String conflictPolicy) {
        String value = optionalText(conflictPolicy);
        return value == null ? TrashRestoreStrategy.ASK : TrashRestoreStrategy.valueOf(value.toUpperCase(Locale.ROOT));
    }

    private static String optionalText(String input) {
        return input == null || input.isBlank() ? null : input.trim();
    }
}
