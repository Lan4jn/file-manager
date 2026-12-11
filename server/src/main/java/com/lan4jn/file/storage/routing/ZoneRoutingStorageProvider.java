package com.lan4jn.file.storage.routing;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.dto.ImportZonesRequest.ImportZoneItem;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.dto.ZoneDatasourceOption;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.service.TransferMultipartUploadService.ExistingUpload;
import com.lan4jn.file.service.TransferSessionService.UploadTicket;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import com.lan4jn.file.storage.TrashSummary;
import com.lan4jn.file.storage.replication.ReplicationReadRouter;
import com.lan4jn.file.storage.replication.StorageReplicationEngine;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry.ManagedDatasource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** The application's bucket identifiers are zone IDs, never backend bucket names. */
public class ZoneRoutingStorageProvider implements TrashCapableProvider {
    private static final Logger log = LoggerFactory.getLogger(ZoneRoutingStorageProvider.class);
    private static final String ACTIVE = "ACTIVE";

    private final DynamicStorageRegistry registry;
    private final StorageZoneRepository zones;
    private final ZoneRoutingTrash trash;
    private final StorageReplicationEngine replication;
    private final ReplicationReadRouter reads;
    private final StorageZoneReplicaRepository replicas;

    public ZoneRoutingStorageProvider(DynamicStorageRegistry registry, StorageZoneRepository zones) {
        this(registry, zones, null, null);
    }

    public ZoneRoutingStorageProvider(DynamicStorageRegistry registry, StorageZoneRepository zones,
                                      StorageReplicationEngine replication, ReplicationReadRouter reads) {
        this(registry, zones, replication, reads, null);
    }

    public ZoneRoutingStorageProvider(DynamicStorageRegistry registry, StorageZoneRepository zones,
                                      StorageReplicationEngine replication, ReplicationReadRouter reads,
                                      StorageZoneReplicaRepository replicas) {
        this.registry = registry;
        this.zones = zones;
        this.replication = replication;
        this.reads = reads;
        this.replicas = replicas;
        this.trash = new ZoneRoutingTrash(this);
    }

    @Override
    public String providerType() {
        return "router";
    }

    @Override
    public List<StorageBucketInfo> listBuckets() {
        Map<String, Map<String, StorageBucketInfo>> available = new HashMap<>();
        List<StorageBucketInfo> result = new ArrayList<>();
        for (StorageZoneEntity zone : activeZones()) {
            Map<String, StorageBucketInfo> physical = available.computeIfAbsent(zone.getDatasourceId(), this::availableBuckets);
            StorageBucketInfo bucket = physical.get(zone.getPhysicalName());
            if (bucket != null) {
                result.add(new StorageBucketInfo(zone.getId(), bucket.creationDate()));
            }
        }
        result.sort(Comparator.comparing(StorageBucketInfo::name));
        return List.copyOf(result);
    }

    private Map<String, StorageBucketInfo> availableBuckets(String datasourceId) {
        try {
            ObjectStorageProvider provider = registry.getProvider(datasourceId);
            if (!provider.healthCheck().healthy()) {
                log.warn("跳过健康检查未通过的数据源 {}", datasourceId);
                return Map.of();
            }
            Map<String, StorageBucketInfo> result = new HashMap<>();
            provider.listBuckets().forEach(bucket -> result.put(bucket.name(), bucket));
            return result;
        } catch (RuntimeException e) {
            log.warn("跳过不可用的数据源 {}（{}）", datasourceId, e.getClass().getSimpleName());
            return Map.of();
        }
    }

    @Override
    public boolean bucketExists(String bucket) {
        registry.initialize();
        return zones.findById(requiredZoneId(bucket)).filter(ZoneRoutingStorageProvider::isActive)
                .map(this::registeredRoute).map(route -> route.provider().bucketExists(route.physicalName()))
                .orElse(false);
    }

    @Override
    public synchronized void createBucket(String bucket) {
        topologyChange(() -> {
            createLegacyBucket(bucket);
            return null;
        });
    }

    private void createLegacyBucket(String bucket) {
        requiredZoneId(bucket);
        ManagedDatasource source = defaultDatasource();
        Optional<StorageZoneEntity> found = zones.findById(bucket);
        if (found.isPresent()) {
            Route current = registeredRoute(found.get()).writable();
            if (!current.datasourceId().equals(source.entity().getId()) || !current.physicalName().equals(bucket)) {
                throw new StorageException("文件区 ID 已登记: " + bucket);
            }
            if (!current.provider().bucketExists(current.physicalName())) {
                current.provider().createBucket(current.physicalName());
            }
            return;
        }
        Route route = route(source, bucket, bucket, false).writable();
        checkUnregisteredPhysicalName(route.datasourceId(), bucket);
        if (!route.provider().bucketExists(bucket)) {
            route.provider().createBucket(bucket);
        }
        saveZone(newZone(bucket, route.datasourceId(), bucket, bucket, null, false));
    }

    public synchronized StorageZoneEntity createZone(String datasourceId, String name, String physicalName,
                                                     String description, boolean readOnly) {
        return topologyChange(() -> createRegisteredZone(datasourceId, name, physicalName, description, readOnly));
    }

    private StorageZoneEntity createRegisteredZone(String datasourceId, String name, String physicalName,
                                                    String description, boolean readOnly) {
        requireText(name, 128, "文件区名称");
        String zoneId = UUID.randomUUID().toString();
        String target = physicalName == null ? derivePhysicalName(name, zoneId) : physicalName;
        requireText(target, 255, "物理桶名称");
        ManagedDatasource source = datasourceId == null ? defaultDatasource() : registry.getManagedDatasource(datasourceId);
        Route route = route(source, name, target, false).writable();
        checkUnregisteredPhysicalName(route.datasourceId(), target);
        if (registeredZones(route.datasourceId()).stream().anyMatch(zone -> name.equals(zone.getName()))) {
            throw new StorageException("文件区名称已登记: " + name);
        }
        if (route.provider().bucketExists(target)) {
            throw new StorageException("物理桶已存在，请导入: " + target);
        }
        StorageZoneEntity zone = newZone(zoneId, route.datasourceId(), name, target, description, readOnly);
        route.provider().createBucket(target);
        return saveZone(zone);
    }

    public Optional<StorageZoneEntity> updateZone(String zoneId, String name, String description, boolean readOnly) {
        requiredZoneId(zoneId);
        requireText(name, 128, "文件区名称");
        requireDescription(description);
        // Read and commit under the same primary maintenance lock as recovery, without holding the router
        // monitor while waiting for recovery. The SQL update never writes the physical binding.
        Supplier<Optional<StorageZoneEntity>> update = () -> {
            synchronized (this) {
                var current = zones.findById(zoneId);
                if (current.isEmpty()) {
                    return Optional.empty();
                }
                if (zones.existsByDatasourceIdAndNameAndIdNot(current.get().getDatasourceId(), name, zoneId)) {
                    throw new StorageException("文件区名称已登记: " + name);
                }
                if (zones.updateMetadata(zoneId, name, description, readOnly, System.currentTimeMillis()) == 0) {
                    return Optional.empty();
                }
                return zones.findById(zoneId);
            }
        };
        return replication == null ? update.get() : replication.withPrimaryMaintenance(zoneId, update);
    }

    private static String derivePhysicalName(String displayName, String zoneId) {
        if (BucketInfo.isS3CompatibleBucketName(displayName)
                && !displayName.matches("(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\\..*)?")
                && !displayName.matches("(?:xn--|sthree-|amzn-s3-demo-).*")
                && !displayName.matches(".*(?:-s3alias|--ol-s3|\\.mrap|--x-s3|--table-s3)")) {
            return displayName;
        }
        // The prefix and UUID make the generated name portable and avoid collisions between normalized slugs.
        String slug = displayName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        slug = slug.substring(0, Math.min(slug.length(), 21)).replaceAll("^-|-$", "");
        return slug.isEmpty() ? "zone-" + zoneId : "zone-" + slug + "-" + zoneId;
    }

    public synchronized List<StorageZoneEntity> importZones(String datasourceId, List<ImportZoneItem> items) {
        return topologyChange(() -> importRegisteredZones(datasourceId, items));
    }

    private List<StorageZoneEntity> importRegisteredZones(String datasourceId, List<ImportZoneItem> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("请选择需要导入的物理桶");
        }
        ManagedDatasource source = registry.getManagedDatasource(datasourceId);
        ObjectStorageProvider provider = provider(source);
        // Compare the actual directory entry spelling, not a filesystem alias accepted by a path lookup.
        Set<String> scannedDirectories = StorageDatasourceType.FS.name().equals(source.entity().getType())
                ? Set.copyOf(registry.scanPhysicalNames(datasourceId, true)) : null;
        var names = new HashSet<String>();
        var physicalNames = new HashSet<String>();
        for (StorageZoneEntity zone : registeredZones(datasourceId)) {
            names.add(zone.getName());
            physicalNames.add(zone.getPhysicalName());
        }
        List<StorageZoneEntity> result = new ArrayList<>();
        for (ImportZoneItem item : items) {
            if (item == null) {
                throw new IllegalArgumentException("导入项不能为空");
            }
            String physical = item.physicalName();
            requireText(physical, 255, "导入的物理桶名称");
            requireNotReplica(datasourceId, physical);
            if (scannedDirectories != null && !scannedDirectories.contains(physical)) {
                throw new StorageException("物理目录不存在或名称不匹配，请使用扫描返回的物理名称");
            }
            String name = item.displayName() == null ? physical : item.displayName().strip();
            requireText(name, 128, "文件区名称");
            if (!physicalNames.add(physical)) {
                throw new StorageException("物理桶已登记或重复: " + physical);
            }
            if (!names.add(name)) {
                throw new StorageException("文件区名称已登记或重复: " + name);
            }
            boolean exists;
            try {
                exists = provider.bucketExists(physical);
            } catch (RuntimeException failure) {
                log.warn("检查数据源 {} 的物理名称失败（{}）", datasourceId, failure.getClass().getSimpleName());
                throw new StorageException("无法检查要导入的物理名称");
            }
            if (!exists) {
                throw new StorageException("物理桶不存在: " + physical);
            }
            result.add(newZone(UUID.randomUUID().toString(), datasourceId, name, physical,
                    item.description(), Boolean.TRUE.equals(item.readOnly())));
        }
        return List.copyOf(zones.saveAllAndFlush(result));
    }

    private List<StorageZoneEntity> registeredZones(String datasourceId) {
        return zones.findAllByDatasourceId(datasourceId);
    }

    public synchronized List<StorageZoneEntity> importExistingZones(String datasourceId, List<String> physicalNames) {
        return topologyChange(() -> importRegisteredPhysicalNames(datasourceId, physicalNames));
    }

    private List<StorageZoneEntity> importRegisteredPhysicalNames(String datasourceId, List<String> physicalNames) {
        if (physicalNames == null || physicalNames.isEmpty()) {
            throw new IllegalArgumentException("请选择需要导入的物理桶");
        }
        ManagedDatasource source = registry.getManagedDatasource(datasourceId);
        ObjectStorageProvider provider = provider(source);
        List<StorageZoneEntity> result = new ArrayList<>();
        for (String physical : new LinkedHashSet<>(physicalNames)) {
            requireText(physical, 128, "导入的物理桶名称");
            requireNotReplica(datasourceId, physical);
            if (!provider.bucketExists(physical)) {
                throw new StorageException("物理桶不存在: " + physical);
            }
            Optional<StorageZoneEntity> existing = zones.findByDatasourceIdAndPhysicalName(datasourceId, physical);
            if (existing.isPresent() && !isActive(existing.get())) {
                throw new StorageException("物理桶已登记为非启用状态: " + physical);
            }
            result.add(existing.orElseGet(() -> newZone(newZoneId(source, physical), datasourceId, physical,
                    physical, null, source.entity().isReadOnly())));
        }
        return List.copyOf(zones.saveAllAndFlush(result));
    }

    @Override
    public synchronized void deleteBucket(String bucket) {
        topologyChange(() -> {
            requireNoReplicas(bucket);
            deleteBucketData(bucket);
            return null;
        });
    }

    private void deleteBucketData(String bucket) {
        Route route = writableRoute(bucket);
        // Delete the metadata only after physical deletion succeeds. If the physical bucket is already gone,
        // a second request can finish removing the stale registration.
        if (route.provider().bucketExists(route.physicalName())) {
            route.provider().deleteBucket(route.physicalName());
        }
        if (zones.existsById(bucket)) {
            zones.deleteById(bucket);
        }
    }

    public synchronized void deleteZone(String zoneId, boolean keepPhysicalData) {
        topologyChange(() -> {
            requireNoReplicas(zoneId);
            deleteZoneData(zoneId, keepPhysicalData);
            return null;
        });
    }

    private void requireNoReplicas(String zoneId) {
        if (replicas != null && replicas.existsByZoneId(zoneId)) {
            throw new StorageException("该文件区仍有副本配置，请先移除副本");
        }
    }

    private void deleteZoneData(String zoneId, boolean keepPhysicalData) {
        if (keepPhysicalData) {
            StorageZoneEntity zone = findZone(zoneId);
            ManagedDatasource source = registry.getManagedDatasource(zone.getDatasourceId());
            // MinIO has no application trash. Check trash-capable backends even for read-only zones.
            if (StorageDatasourceType.parse(source.entity().getType()) != StorageDatasourceType.MINIO
                    && provider(source) instanceof TrashCapableProvider trashProvider
                    && !trashProvider.listTrash(zone.getPhysicalName()).isEmpty()) {
                throw new StorageException("文件区回收站仍有数据，请清理或恢复后再解除纳管: " + zoneId);
            }
            zones.deleteById(zoneId);
            return;
        }
        Route route = writableRoute(zoneId);
        if (route.provider().bucketExists(route.physicalName())) {
            // Delete descendants before directory markers; some backends delete whole trees for a marker.
            route.provider().listObjects(route.physicalName(), null, true).stream()
                    .sorted(Comparator.comparingInt((StorageObjectSummary item) -> item.objectName().length()).reversed())
                    .forEach(item -> route.provider().deleteObject(route.physicalName(), item.objectName()));
        }
        // FS trash is stored separately and can outlive a directory moved outside the application.
        if (route.hasTrash()) {
            ((TrashCapableProvider) route.provider()).emptyTrash(route.physicalName());
        }
        deleteBucketData(zoneId);
    }

    @Override
    public void putObject(String bucket, String objectName, InputStream stream, long size, String contentType) {
        mutate(bucket, () -> {
            Route route = writableRoute(bucket);
            route.provider().putObject(route.physicalName(), objectName, stream, size, contentType);
            record(bucket, Operation.PUT, objectName, null);
            return null;
        });
    }

    @Override
    public InputStream getObject(String bucket, String objectName, Long offset, Long length) {
        return read(bucket, objectName, (provider, physical) -> provider.getObject(physical, objectName, offset, length));
    }

    @Override
    public StorageObjectStat statObject(String bucket, String objectName) {
        return read(bucket, objectName, (provider, physical) -> provider.statObject(physical, objectName));
    }

    public StorageObjectStat statPrimaryObject(String bucket, String objectName) {
        Route route = resolve(bucket);
        return route.provider().statObject(route.physicalName(), objectName);
    }

    public StorageObjectStat confirmPrimaryUpload(String bucket, String objectName, Long expectedSize) {
        return confirmPrimaryUpload(bucket, objectName, expectedSize, null);
    }

    public StorageObjectStat confirmIssuedPrimaryUpload(UploadTicket ticket) {
        return confirmPrimaryUpload(ticket.getBucket(), ticket.getObjectName(), ticket.getSize(), ticket);
    }

    private StorageObjectStat confirmPrimaryUpload(String bucket, String objectName, Long expectedSize,
                                                   UploadTicket ticket) {
        return mutate(bucket, () -> {
            if (ticket != null && ticket.getExpireAt() <= System.currentTimeMillis()) {
                throw new IllegalArgumentException("上传确认票据已过期");
            }
            // A signed ticket may confirm the exact existing object; it never permits a new primary write.
            Route route = ticket == null ? writableRoute(bucket) : continuationRoute(bucket);
            StorageObjectStat stat = route.provider().statObject(route.physicalName(), objectName);
            if (expectedSize == null || expectedSize < 0 || stat.size() == expectedSize) {
                record(bucket, Operation.PUT, objectName, null);
            }
            return stat;
        });
    }

    @Override
    public boolean objectExists(String bucket, String objectName) {
        if (reads != null) {
            return reads.readExists(findActiveZone(bucket), objectName);
        }
        Route route = resolve(bucket);
        return route.provider().objectExists(route.physicalName(), objectName);
    }

    @Override
    public List<StorageObjectSummary> listObjects(String bucket, String prefix, boolean recursive) {
        if (reads != null) {
            return reads.readList(findActiveZone(bucket), prefix, recursive);
        }
        Route route = resolve(bucket);
        return route.provider().listObjects(route.physicalName(), prefix, recursive);
    }

    private <T> T read(String bucket, String key, BiFunction<ObjectStorageProvider, String, T> reader) {
        if (reads != null) {
            return reads.read(findActiveZone(bucket), key, reader);
        }
        Route route = resolve(bucket);
        return reader.apply(route.provider(), route.physicalName());
    }

    @Override
    public void copyObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        mutate(sourceBucket, destBucket, () -> {
            transfer(resolve(sourceBucket), sourceObjectName, writableRoute(destBucket), destObjectName, Operation.COPY);
            return null;
        });
    }

    @Override
    public void moveObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        mutate(sourceBucket, destBucket, () -> {
            transfer(writableRoute(sourceBucket), sourceObjectName, writableRoute(destBucket), destObjectName, Operation.MOVE);
            return null;
        });
    }

    @Override
    public void renameObject(String bucket, String sourceObjectName, String targetObjectName) {
        mutate(bucket, () -> {
            Route route = writableRoute(bucket);
            transfer(route, sourceObjectName, route, targetObjectName, Operation.RENAME);
            return null;
        });
    }

    @Override
    public boolean isDirectory(String bucket, String objectName) {
        return read(bucket, objectName, (provider, physical) -> provider.isDirectory(physical, objectName));
    }

    @Override
    public void deleteDirectoryIfUnchanged(String bucket, String prefix, List<StorageObjectSummary> expected) {
        mutate(bucket, () -> {
            Route route = writableRoute(bucket);
            route.provider().deleteDirectoryIfUnchanged(route.physicalName(), prefix, expected);
            record(bucket, Operation.DELETE, directoryPrefix(prefix), null);
            return null;
        });
    }

    @Override
    public void deleteObject(String bucket, String objectName) {
        mutate(bucket, () -> {
            Route route = writableRoute(bucket);
            String key = objectName;
            if (replication != null && !objectName.endsWith("/")) {
                try {
                    if (route.provider().isDirectory(route.physicalName(), objectName)) {
                        key = directoryPrefix(objectName);
                    }
                } catch (StorageObjectNotFoundException ignored) {
                    // Preserve the backend's missing-object delete semantics and queue the requested key.
                }
            }
            route.provider().deleteObject(route.physicalName(), objectName);
            record(bucket, Operation.DELETE, key, null);
            return null;
        });
    }

    private void transfer(Route source, String sourceKey, Route dest, String destKey, Operation operation) {
        requireObjectKey(sourceKey);
        requireObjectKey(destKey);
        boolean move = operation != Operation.COPY;
        boolean sameDatasource = source.datasourceId().equals(dest.datasourceId());
        boolean atomic = sameDatasource && dest.atomic() && (!move || source.atomic());
        boolean folder = (!atomic || replication != null)
                && source.provider().isDirectory(source.physicalName(), sourceKey);
        String original = folder ? directoryPrefix(sourceKey) : sourceKey;
        String target = folder ? directoryPrefix(destKey) : destKey;
        boolean sameZone = source.zoneId().equals(dest.zoneId());
        if (atomic) {
            if (operation == Operation.RENAME) {
                source.provider().renameObject(source.physicalName(), sourceKey, destKey);
            } else if (move) {
                source.provider().moveObject(source.physicalName(), sourceKey, dest.physicalName(), destKey);
            } else {
                source.provider().copyObject(source.physicalName(), sourceKey, dest.physicalName(), destKey);
            }
            if (!sameZone || !move || !original.equals(target)) {
                recordTransfer(source, original, dest, target, operation);
            }
            return;
        }
        if (!folder && destKey.endsWith("/")) {
            throw new StorageException("不能将文件移动或复制为目录");
        }
        if (sameDatasource && source.physicalName().equals(dest.physicalName())) {
            if (move && original.equals(target)) {
                return;
            }
            if (original.equals(target) || (folder && (target.startsWith(original) || original.startsWith(target)))) {
                throw new StorageException("目标路径与源路径重叠: " + target);
            }
        }
        if (!sameDatasource) {
            requireNewTarget(dest, target, folder);
        }
        TransferProgress progress = new TransferProgress();
        try {
            if (folder) {
                transferFolder(source, original, dest, target, sameDatasource, move, progress);
            } else if (sameDatasource) {
                source.provider().copyObject(source.physicalName(), sourceKey, dest.physicalName(), target);
                progress.destinationWritten = true;
                if (move) {
                    deleteTransferredObject(source, sourceKey, progress);
                }
            } else {
                StorageObjectStat copied = streamObject(source, sourceKey, dest, target, progress);
                if (move) {
                    if (!copied.equals(source.provider().statObject(source.physicalName(), sourceKey))) {
                        throw new StorageException("源对象在移动时发生变化，未删除: " + sourceKey);
                    }
                    deleteTransferredObject(source, sourceKey, progress);
                }
            }
        } catch (RuntimeException failure) {
            // A failed transfer can still have written the target or removed part of the source.
            if (progress.destinationWritten) {
                recordAfterFailure(failure, dest.zoneId(), Operation.PUT, target);
            }
            for (String deleted : progress.deletedKeys) {
                recordAfterFailure(failure, source.zoneId(), Operation.DELETE, deleted);
            }
            throw failure;
        }
        recordTransfer(source, original, dest, target, operation);
    }

    private void recordTransfer(Route source, String original, Route dest, String target, Operation operation) {
        if (source.zoneId().equals(dest.zoneId())) {
            record(source.zoneId(), operation, original, target);
            return;
        }
        try {
            record(dest.zoneId(), Operation.PUT, target, null);
        } catch (RuntimeException failure) {
            if (operation == Operation.MOVE) {
                recordAfterFailure(failure, source.zoneId(), Operation.DELETE, original);
            }
            throw failure;
        }
        if (operation == Operation.MOVE) {
            record(source.zoneId(), Operation.DELETE, original, null);
        }
    }

    private void recordAfterFailure(RuntimeException failure, String zoneId, Operation operation, String key) {
        try {
            record(zoneId, operation, key, null);
        } catch (RuntimeException enqueueFailure) {
            if (enqueueFailure != failure) {
                failure.addSuppressed(enqueueFailure);
            }
        }
    }

    private static String directoryPrefix(String key) {
        return key.endsWith("/") ? key : key + "/";
    }

    private static void requireNewTarget(Route dest, String target, boolean folder) {
        if (dest.provider().objectExists(dest.physicalName(), target)
                || (folder && !dest.provider().listObjects(dest.physicalName(), target, true).isEmpty())) {
            throw new StorageException("目标已存在: " + target);
        }
    }

    private static void transferFolder(Route source, String sourceKey, Route dest, String target,
                                       boolean sameSource, boolean move, TransferProgress progress) {
        List<StorageObjectSummary> snapshot = directorySnapshot(source, sourceKey);
        if (snapshot.isEmpty()) {
            throw new StorageObjectNotFoundException("源目录不存在: " + sourceKey);
        }
        if (snapshot.stream().noneMatch(item -> item.objectName().equals(sourceKey))) {
            putDirectory(dest, target);
            progress.destinationWritten = true;
        }
        for (StorageObjectSummary item : snapshot) {
            String key = item.objectName();
            String mapped = target + key.substring(sourceKey.length());
            if (sameSource) {
                source.provider().copyObject(source.physicalName(), key, dest.physicalName(), mapped);
            } else if (item.dir() || key.endsWith("/")) {
                if (item.size() != 0) {
                    throw new StorageException("无法将含数据的对象复制为目录: " + key);
                }
                putDirectory(dest, mapped);
            } else {
                streamObject(source, key, dest, mapped, progress);
            }
            progress.destinationWritten = true;
        }
        if (!move) {
            return;
        }
        // Never remove the source if any target write failed, or if the listed source changed during the copy.
        if (source.atomic()) {
            source.provider().deleteDirectoryIfUnchanged(source.physicalName(), sourceKey, snapshot);
        } else {
            if (!snapshot.equals(directorySnapshot(source, sourceKey))) {
                throw new StorageException("源目录在移动时发生变化，未删除: " + sourceKey);
            }
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                deleteTransferredObject(source, snapshot.get(i).objectName(), progress);
            }
        }
    }

    private static void deleteTransferredObject(Route source, String key, TransferProgress progress) {
        source.provider().deleteObject(source.physicalName(), key);
        progress.deletedKeys.add(key);
    }

    private static final class TransferProgress {
        private boolean destinationWritten;
        private final List<String> deletedKeys = new ArrayList<>();
    }

    private static List<StorageObjectSummary> directorySnapshot(Route source, String prefix) {
        return source.provider().listObjects(source.physicalName(), prefix, true).stream()
                .filter(item -> item.objectName().startsWith(prefix))
                .sorted(Comparator.comparing(StorageObjectSummary::objectName))
                .toList();
    }

    private static StorageObjectStat streamObject(Route source, String key, Route dest, String target,
                                                  TransferProgress progress) {
        StorageObjectStat stat = source.provider().statObject(source.physicalName(), key);
        try (InputStream input = source.provider().getObject(source.physicalName(), key, null, null)) {
            dest.provider().putObject(dest.physicalName(), target, input, stat.size(), stat.contentType());
            progress.destinationWritten = true;
        } catch (IOException e) {
            throw new StorageException("无法关闭对象流: " + key, e);
        }
        return stat;
    }

    private static void putDirectory(Route dest, String key) {
        dest.provider().putObject(dest.physicalName(), key, InputStream.nullInputStream(), 0, null);
    }

    @Override
    public boolean supportsAtomicNamespaceOps(String bucket) {
        return capability(bucket, Route::atomic);
    }

    @Override
    public boolean supportsPresignedUrl(String bucket) {
        return capability(bucket, route -> route.provider().supportsPresignedUrl(route.physicalName()));
    }

    @Override
    public boolean supportsTrash(String bucket) {
        return capability(bucket, Route::hasTrash);
    }

    @Override
    public boolean supportsTrash() {
        return trash.hasProvider();
    }

    @Override
    public String getPresignedDownloadUrl(String bucket, String objectName, String fileName, int expirySeconds) {
        Route route = presignable(resolve(bucket));
        return route.provider().getPresignedDownloadUrl(route.physicalName(), objectName, fileName, expirySeconds);
    }

    @Override
    public String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds) {
        Route route = presignable(writableRoute(bucket));
        return route.provider().getPresignedUploadUrl(route.physicalName(), objectName, expirySeconds);
    }

    @Override
    public String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds, long maxSize) {
        Route route = presignable(writableRoute(bucket));
        return route.provider().getPresignedUploadUrl(route.physicalName(), objectName, expirySeconds, maxSize);
    }

    public String getPublicObjectBase(String zoneId) {
        StorageZoneEntity zone = findActiveZone(zoneId);
        String base = registry.getPublicUrl(zone.getDatasourceId());
        if (base == null || base.isBlank()) {
            return "";
        }
        String physical = UriUtils.encodePathSegment(zone.getPhysicalName(), StandardCharsets.UTF_8);
        return (base.endsWith("/") ? base : base + "/") + physical + "/";
    }

    private static Route presignable(Route route) {
        if (!route.provider().supportsPresignedUrl(route.physicalName())) {
            throw new UnsupportedOperationException("文件区不支持预签名 URL: " + route.zoneId());
        }
        return route;
    }

    @Override
    public String createMultipartUpload(String bucket, String objectName, String contentType, long totalSize, long partSize) {
        Route route = writableRoute(bucket);
        return route.provider().createMultipartUpload(route.physicalName(), objectName, contentType, totalSize, partSize);
    }

    @Override
    public String uploadPart(String bucket, String objectName, String uploadId, int partNumber,
                             InputStream bodyStream, long contentLength) {
        Route route = writableRoute(bucket);
        return route.provider().uploadPart(route.physicalName(), objectName, uploadId, partNumber, bodyStream, contentLength);
    }

    @Override
    public List<StorageMultipartPart> listParts(String bucket, String objectName, String uploadId) {
        Route route = writableRoute(bucket);
        return route.provider().listParts(route.physicalName(), objectName, uploadId);
    }

    @Override
    public String completeMultipartUpload(String bucket, String objectName, String uploadId, List<StorageMultipartPart> parts) {
        return mutate(bucket, () -> completeMultipartUpload(writableRoute(bucket), objectName, uploadId, parts));
    }

    private String completeMultipartUpload(Route route, String objectName, String uploadId, List<StorageMultipartPart> parts) {
        String etag = route.provider().completeMultipartUpload(route.physicalName(), objectName, uploadId, parts);
        record(route.zoneId(), Operation.PUT, objectName, null);
        return etag;
    }

    @Override
    public void abortMultipartUpload(String bucket, String objectName, String uploadId) {
        Route route = writableRoute(bucket);
        route.provider().abortMultipartUpload(route.physicalName(), objectName, uploadId);
    }

    public String uploadExistingPart(ExistingUpload upload, int partNumber, InputStream body, long length) {
        return mutate(upload.zoneId(), () -> {
            upload.requireUnexpired();
            Route route = continuationRoute(upload.zoneId());
            return route.provider().uploadPart(route.physicalName(), upload.objectName(), upload.uploadId(),
                    partNumber, body, length);
        });
    }

    public List<StorageMultipartPart> listExistingParts(ExistingUpload upload) {
        return mutate(upload.zoneId(), () -> {
            upload.requireUnexpired();
            Route route = continuationRoute(upload.zoneId());
            return route.provider().listParts(route.physicalName(), upload.objectName(), upload.uploadId());
        });
    }

    public String completeExistingUpload(ExistingUpload upload, List<StorageMultipartPart> parts) {
        return mutate(upload.zoneId(), () -> {
            upload.requireUnexpired();
            return completeMultipartUpload(continuationRoute(upload.zoneId()), upload.objectName(), upload.uploadId(), parts);
        });
    }

    public void abortExistingUpload(ExistingUpload upload) {
        mutate(upload.zoneId(), () -> {
            // Owner cancellation and scheduled cleanup can discard an expired upload, but cannot publish it.
            Route route = continuationRoute(upload.zoneId());
            route.provider().abortMultipartUpload(route.physicalName(), upload.objectName(), upload.uploadId());
            return null;
        });
    }

    @Override
    public StorageHealth healthCheck() {
        try {
            return provider(defaultDatasource()).healthCheck();
        } catch (StorageException e) {
            return new StorageHealth(providerType(), false, false, "默认数据源不可用", null, null);
        }
    }

    @Override
    public int trashRetentionDays() {
        return trash.retentionDays();
    }

    @Override
    public List<TrashEntry> listTrash(String zoneId) {
        return trash.list(zoneId);
    }

    @Override
    public TrashSummary summarizeVisibleTrash(Predicate<String> visibleZone) {
        return trash.summarize(visibleZone);
    }

    @Override
    public PageResult<TrashItemDTO> listTrashPage(String zoneId, Predicate<String> visibleZone, String keyword,
                                                  int page, int pageSize) {
        return trash.page(zoneId, visibleZone, keyword, page, pageSize);
    }

    @Override
    public TrashRestoreResult restoreTrash(String trashId, TrashRestoreStrategy strategy, String actor) {
        return trash.restore(trashId, strategy, actor);
    }

    @Override
    public boolean purgeTrash(String trashId) {
        return trash.purge(trashId);
    }

    @Override
    public long emptyTrash(String zoneId) {
        return trash.empty(zoneId);
    }

    @Override
    public TrashRestoreResponse restoreTrashBatch(List<String> ids, TrashRestoreStrategy strategy, String actor,
                                                  Consumer<String> authorizeZone) {
        return trash.restoreBatch(ids, strategy, actor, authorizeZone);
    }

    @Override
    public int purgeTrashBatch(List<String> ids, Consumer<String> authorizeZone) {
        return trash.purgeBatch(ids, authorizeZone);
    }

    @Override
    public int emptyTrashZones(String zoneId, Predicate<String> authorizedZone) {
        return trash.emptyZones(zoneId, authorizedZone);
    }

    @Override
    public void collectGarbage(Instant now, Predicate<String> activeUpload) {
        trash.collect(now, activeUpload);
    }

    List<StorageZoneEntity> activeZones() {
        return allZones().stream().filter(ZoneRoutingStorageProvider::isActive).toList();
    }

    List<StorageZoneEntity> allZones() {
        registry.initialize();
        return zones.findAll();
    }

    List<ManagedDatasource> managedDatasources() {
        return registry.listManagedDatasources();
    }

    public List<ZoneDatasourceOption> listZoneDatasourceOptions() {
        return managedDatasources().stream()
                .map(ManagedDatasource::entity)
                .filter(source -> source.isEnabled() && !source.isReadOnly())
                .sorted(Comparator.comparing(StorageDatasourceEntity::getName))
                .map(source -> new ZoneDatasourceOption(source.getId(), source.getName(), source.getType(),
                        source.isEnabled(), source.isReadOnly(), source.isDefaultSource()))
                .toList();
    }

    public synchronized List<BucketInfo> describeRegisteredZones() {
        Map<String, StorageDatasourceEntity> sources = new HashMap<>();
        managedDatasources().forEach(source -> sources.put(source.entity().getId(), source.entity()));
        return allZones().stream().map(zone -> BucketInfo.fromZone(zone, sources.get(zone.getDatasourceId()))).toList();
    }

    public Map<String, BucketInfo> describeZones(Collection<String> zoneIds) {
        if (zoneIds.isEmpty()) {
            return Map.of();
        }
        Map<String, StorageDatasourceEntity> sources = new HashMap<>();
        managedDatasources().forEach(source -> sources.put(source.entity().getId(), source.entity()));
        Map<String, BucketInfo> result = new HashMap<>();
        for (StorageZoneEntity zone : zones.findAllById(zoneIds)) {
            if (isActive(zone)) {
                result.put(zone.getId(), BucketInfo.fromZone(zone, sources.get(zone.getDatasourceId())));
            }
        }
        return result;
    }

    public BucketInfo describeZone(StorageZoneEntity zone) {
        return BucketInfo.fromZone(zone, registry.getManagedDatasource(zone.getDatasourceId()).entity());
    }

    Route resolve(String zoneId) {
        return registeredRoute(findZone(zoneId));
    }

    private StorageZoneEntity findActiveZone(String zoneId) {
        return requireActive(findZone(zoneId));
    }

    private StorageZoneEntity findZone(String zoneId) {
        registry.initialize();
        return zones.findById(requiredZoneId(zoneId))
                .orElseThrow(() -> new StorageException("文件区未登记: " + zoneId));
    }

    private Route writableRoute(String zoneId) {
        return resolve(zoneId).writable();
    }

    private Route continuationRoute(String zoneId) {
        StorageZoneEntity zone = findActiveZone(zoneId);
        // Only the logical zone flag is ignored. The datasource and backend still enforce their own restrictions.
        // Multipart providers additionally bind (physical bucket, object key, backend upload ID) themselves.
        return route(registry.getManagedDatasource(zone.getDatasourceId()), zoneId, zone.getPhysicalName(), false)
                .writable();
    }

    Route registeredRoute(StorageZoneEntity zone) {
        requireActive(zone);
        return route(registry.getManagedDatasource(zone.getDatasourceId()), zone.getId(), zone.getPhysicalName(),
                zone.isReadOnly());
    }

    private static StorageZoneEntity requireActive(StorageZoneEntity zone) {
        if (!isActive(zone)) {
            throw new StorageException("文件区未启用: " + zone.getId());
        }
        return zone;
    }

    private <T> T topologyChange(Supplier<T> operation) {
        return replication == null ? operation.get() : replication.withTopologyChange(operation);
    }

    <T> T mutate(String zoneId, Supplier<T> mutation) {
        requiredZoneId(zoneId);
        return replication == null ? mutation.get() : replication.mutate(zoneId, mutation);
    }

    private <T> T mutate(String sourceZoneId, String destZoneId, Supplier<T> mutation) {
        requiredZoneId(sourceZoneId);
        requiredZoneId(destZoneId);
        return replication == null ? mutation.get() : replication.mutate(sourceZoneId, destZoneId, mutation);
    }

    <T> T mutate(Collection<String> zoneIds, Supplier<T> mutation) {
        return replication == null ? mutation.get() : replication.mutate(zoneIds, mutation);
    }

    void record(String zoneId, Operation operation, String key, String target) {
        if (replication != null) {
            replication.record(zoneId, operation, key, target);
        }
    }

    private ManagedDatasource defaultDatasource() {
        return managedDatasources().stream().filter(source -> source.entity().isDefaultSource()).findFirst()
                .orElseThrow(() -> new StorageException("没有默认数据源"));
    }

    private Route route(ManagedDatasource source, String zoneId, String physicalName, boolean readOnly) {
        return new Route(zoneId, source.entity().getId(), physicalName, provider(source),
                readOnly || source.entity().isReadOnly());
    }

    private ObjectStorageProvider provider(ManagedDatasource source) {
        return source.provider() != null && source.entity().isEnabled() ? source.provider()
                : registry.getProvider(source.entity().getId());
    }

    private boolean capability(String zoneId, Predicate<Route> test) {
        try {
            return test.test(resolve(zoneId));
        } catch (StorageException e) {
            return false;
        }
    }

    private void checkUnregisteredPhysicalName(String datasourceId, String physicalName) {
        requireNotReplica(datasourceId, physicalName);
        if (zones.findByDatasourceIdAndPhysicalName(datasourceId, physicalName).isPresent()) {
            throw new StorageException("物理桶已登记: " + physicalName);
        }
    }

    private void requireNotReplica(String datasourceId, String physicalName) {
        if (replicas != null && replicas.findByReplicaDatasourceId(datasourceId).stream()
                .anyMatch(replica -> physicalName.equalsIgnoreCase(replica.getReplicaPhysicalName()))) {
            throw new StorageException("物理桶已绑定为副本: " + physicalName);
        }
    }

    private String newZoneId(ManagedDatasource source, String physicalName) {
        if (source.entity().isDefaultSource() && physicalName.length() <= 128 && !zones.existsById(physicalName)) {
            return physicalName;
        }
        return UUID.randomUUID().toString();
    }

    private static StorageZoneEntity newZone(String id, String datasourceId, String name, String physicalName,
                                             String description, boolean readOnly) {
        requireDescription(description);
        StorageZoneEntity zone = new StorageZoneEntity();
        zone.setId(id);
        zone.setDatasourceId(datasourceId);
        zone.setName(name);
        zone.setPhysicalName(physicalName);
        zone.setDescription(description);
        zone.setReadOnly(readOnly);
        zone.setStatus(ACTIVE);
        long now = System.currentTimeMillis();
        zone.setCreateTime(now);
        zone.setUpdateTime(now);
        return zone;
    }

    private StorageZoneEntity saveZone(StorageZoneEntity zone) {
        try {
            return zones.saveAndFlush(zone);
        } catch (RuntimeException e) {
            // Keep the physical bucket recoverable via import rather than deleting potentially written data.
            log.warn("物理桶 {} / {} 已可用，但文件区登记失败", zone.getDatasourceId(), zone.getPhysicalName(), e);
            throw e;
        }
    }

    private static boolean isActive(StorageZoneEntity zone) {
        return ACTIVE.equals(zone.getStatus());
    }

    private static String requiredZoneId(String zoneId) {
        requireText(zoneId, 128, "文件区 ID");
        return zoneId;
    }

    private static void requireText(String value, int maxLength, String label) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException("无效的" + label);
        }
    }

    private static void requireDescription(String description) {
        if (description != null && description.length() > 500) {
            throw new IllegalArgumentException("文件区描述超过长度限制");
        }
    }

    private static void requireObjectKey(String key) {
        if (Objects.requireNonNull(key, "对象路径不能为空").isEmpty()) {
            throw new IllegalArgumentException("对象路径不能为空");
        }
    }

    record Route(String zoneId, String datasourceId, String physicalName, ObjectStorageProvider provider, boolean readOnly) {
        Route writable() {
            if (readOnly) {
                throw new StorageException("文件区为只读: " + zoneId);
            }
            return this;
        }

        boolean atomic() {
            return !readOnly && provider.supportsAtomicNamespaceOps(physicalName);
        }

        boolean hasTrash() {
            return !readOnly && provider instanceof TrashCapableProvider && provider.supportsTrash(physicalName);
        }
    }
}
