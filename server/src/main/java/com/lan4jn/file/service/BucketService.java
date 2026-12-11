package com.lan4jn.file.service;

import com.lan4jn.file.dto.ZoneDatasourceOption;
import com.lan4jn.file.entity.BucketStatsSnapshot;
import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.repository.BucketStatsSnapshotRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
final class BucketService {

    private static final Logger log = LoggerFactory.getLogger(BucketService.class);

    private final ObjectStorageProvider storageProvider;
    private final BucketStatsSnapshotRepository snapshotRepository;

    BucketService(ObjectStorageProvider storageProvider) {
        this(storageProvider, null);
    }

    @Autowired
    BucketService(ObjectStorageProvider storageProvider, BucketStatsSnapshotRepository snapshotRepository) {
        this.storageProvider = storageProvider;
        this.snapshotRepository = snapshotRepository;
    }

    List<BucketInfo> listBuckets(String sortBy, String order) {
        return listBucketsWithoutStats(sortBy, order);
    }

    List<BucketInfo> listBucketsWithoutStats(String sortBy, String order) {
        try {
            List<StorageBucketInfo> buckets = storageProvider.listBuckets();
            return sortBuckets(describeBuckets(buckets.stream().map(StorageBucketInfo::name).toList(), buckets),
                    sortBy, order);
        } catch (Exception e) {
            log.error("Failed to list buckets", e);
            throw new RuntimeException("获取Bucket列表失败: " + e.getMessage(), e);
        }
    }

    List<BucketInfo> listBuckets(List<String> bucketNames, String sortBy, String order) {
        return listBucketsWithoutStats(bucketNames, sortBy, order);
    }

    List<BucketInfo> listBucketsWithoutStats(List<String> bucketNames, String sortBy, String order) {
        try {
            return sortBuckets(describeBuckets(normalizeBucketNames(bucketNames), storageProvider.listBuckets()),
                    sortBy, order);
        } catch (Exception e) {
            log.error("Failed to list authorized buckets", e);
            throw new RuntimeException("获取Bucket列表失败: " + e.getMessage(), e);
        }
    }

    boolean usesZoneRouting() {
        return storageProvider instanceof ZoneRoutingStorageProvider;
    }

    List<BucketInfo> listManagedZones() {
        if (!(storageProvider instanceof ZoneRoutingStorageProvider routing)) {
            throw new IllegalStateException("当前部署未启用文件区路由");
        }
        synchronized (routing) {
            List<BucketInfo> zones = new ArrayList<>(routing.describeRegisteredZones());
            Map<String, BucketStatsSnapshot> snapshots = loadSnapshots(zones.stream().map(BucketInfo::getZoneId).toList());
            zones.forEach(zone -> applySnapshot(zone, snapshots.get(zone.getZoneId())));
            return sortBuckets(zones, "name", "asc");
        }
    }

    List<String> listAllBucketNames() {
        try {
            return storageProvider.listBuckets().stream()
                    .map(StorageBucketInfo::name)
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("Failed to list bucket names", e);
            throw new RuntimeException("获取Bucket列表失败: " + e.getMessage(), e);
        }
    }

    List<ZoneDatasourceOption> listZoneDatasourceOptions() {
        return storageProvider instanceof ZoneRoutingStorageProvider routing
                ? routing.listZoneDatasourceOptions() : List.of();
    }

    BucketInfo createBucket(String bucketName) {
        return createBucket(null, bucketName, bucketName, null, false);
    }

    BucketInfo createBucket(String datasourceId, String name, String physicalName, String description, boolean readOnly) {
        BucketInfo info;
        if (storageProvider instanceof ZoneRoutingStorageProvider routing) {
            synchronized (routing) {
                info = routing.describeZone(routing.createZone(datasourceId, name, physicalName, description, readOnly));
                initializeSnapshot(info.getZoneId());
            }
        } else {
            String target = physicalName == null ? name : physicalName;
            if (datasourceId != null || !name.equals(target) || description != null || readOnly) {
                throw new IllegalArgumentException("当前部署未启用文件区路由，不能配置文件区元数据");
            }
            if (storageProvider.bucketExists(target)) {
                throw new IllegalStateException("Bucket已存在: " + target);
            }
            storageProvider.createBucket(target);
            info = standaloneBucket(target);
            info.setCreationDate(LocalDateTime.now());
            applySnapshot(info, null);
            initializeSnapshot(info.getZoneId());
        }
        log.info("Bucket created: {}", info.getZoneId());
        return info;
    }

    Optional<BucketInfo> updateBucket(String zoneId, String name, String description, boolean readOnly) {
        if (!(storageProvider instanceof ZoneRoutingStorageProvider routing)) {
            throw new IllegalStateException("当前部署未启用文件区路由");
        }
        return routing.updateZone(zoneId, name, description, readOnly).map(zone -> {
            BucketInfo info = routing.describeZone(zone);
            applySnapshot(info, loadSnapshots(List.of(zoneId)).get(zoneId));
            return info;
        });
    }

    void deleteBucket(String bucketName) {
        deleteBucket(bucketName, false);
    }

    void deleteBucket(String bucketName, boolean keepPhysicalData) {
        if (storageProvider instanceof ZoneRoutingStorageProvider routing) {
            synchronized (routing) {
                routing.deleteZone(bucketName, keepPhysicalData);
                deleteSnapshot(bucketName);
            }
            log.info("Bucket removed from management: {}, keepPhysicalData: {}", bucketName, keepPhysicalData);
            return;
        }
        if (keepPhysicalData) {
            throw new UnsupportedOperationException("当前部署未启用文件区路由，不能仅解除纳管");
        }
        try {
            for (StorageObjectSummary object : storageProvider.listObjects(bucketName, null, true)) {
                storageProvider.deleteObject(bucketName, object.objectName());
            }
            storageProvider.deleteBucket(bucketName);
            deleteSnapshot(bucketName);
            log.info("Bucket deleted: {}", bucketName);
        } catch (Exception e) {
            log.error("Failed to delete bucket: {}", bucketName, e);
            throw new RuntimeException("删除Bucket失败: " + e.getMessage(), e);
        }
    }

    private long valueOf(Long value) {
        return value != null ? value : 0L;
    }

    private LocalDateTime valueOf(LocalDateTime value) {
        return value != null ? value : LocalDateTime.MIN;
    }

    private String valueOf(String value) {
        return value != null ? value : "";
    }

    private List<BucketInfo> describeBuckets(List<String> targets, List<StorageBucketInfo> physicalBuckets) {
        boolean routed = storageProvider instanceof ZoneRoutingStorageProvider;
        Map<String, BucketInfo> zoneMetadata = routed
                ? ((ZoneRoutingStorageProvider) storageProvider).describeZones(targets) : Map.of();
        Map<String, StorageBucketInfo> physicalById = physicalBuckets.stream()
                .collect(Collectors.toMap(StorageBucketInfo::name, Function.identity()));
        Map<String, BucketStatsSnapshot> snapshots = loadSnapshots(targets);
        List<BucketInfo> result = new ArrayList<>();
        for (String zoneId : targets) {
            BucketInfo info = routed ? zoneMetadata.get(zoneId) : standaloneBucket(zoneId);
            if (info == null) {
                continue;
            }
            StorageBucketInfo physical = physicalById.get(zoneId);
            if (physical != null && physical.creationDate() != null) {
                info.setCreationDate(physical.creationDate());
            }
            applySnapshot(info, snapshots.get(zoneId));
            result.add(info);
        }
        return result;
    }

    private static BucketInfo standaloneBucket(String bucketName) {
        BucketInfo info = new BucketInfo();
        info.setZoneId(bucketName);
        info.setDisplayName(bucketName);
        info.setPhysicalName(bucketName);
        info.setCompatible(BucketInfo.isS3CompatibleBucketName(bucketName));
        return info;
    }

    private void applySnapshot(BucketInfo info, BucketStatsSnapshot snapshot) {
        info.setObjectCount(snapshot != null ? valueOf(snapshot.getObjectCount()) : 0L);
        info.setTotalSize(snapshot != null ? valueOf(snapshot.getTotalSize()) : 0L);
        if (snapshot != null) {
            info.setStatsStatus(snapshot.getStatus());
            info.setStatsErrorMessage(snapshot.getErrorMessage());
            info.setStatsUpdatedAt(snapshot.getUpdatedAt());
        }
    }

    private List<String> normalizeBucketNames(List<String> bucketNames) {
        if (bucketNames == null || bucketNames.isEmpty()) {
            return List.of();
        }
        List<String> targets = new ArrayList<>();
        for (String bucketName : new LinkedHashSet<>(bucketNames)) {
            if (bucketName != null && !bucketName.isBlank()) {
                targets.add(bucketName);
            }
        }
        return targets;
    }

    private Map<String, BucketStatsSnapshot> loadSnapshots(List<String> bucketNames) {
        if (snapshotRepository == null || bucketNames == null || bucketNames.isEmpty()) {
            return Map.of();
        }
        return snapshotRepository.findByBucketNameIn(bucketNames).stream()
                .collect(Collectors.toMap(BucketStatsSnapshot::getBucketName, Function.identity()));
    }

    private void initializeSnapshot(String bucketName) {
        if (snapshotRepository == null) {
            return;
        }
        BucketStatsSnapshot snapshot = new BucketStatsSnapshot();
        snapshot.setBucketName(bucketName);
        snapshot.setObjectCount(0L);
        snapshot.setTotalSize(0L);
        snapshot.setStatus("NOT_CALCULATED");
        snapshot.setUpdatedAt(LocalDateTime.now());
        snapshotRepository.save(snapshot);
    }

    private void deleteSnapshot(String bucketName) {
        if (snapshotRepository == null) {
            return;
        }
        snapshotRepository.deleteByBucketName(bucketName);
    }

    private List<BucketInfo> sortBuckets(List<BucketInfo> buckets, String sortBy, String order) {
        buckets.sort((b1, b2) -> {
            int resultVal;
            switch (sortBy) {
                case "size":
                    resultVal = Long.compare(valueOf(b1.getTotalSize()), valueOf(b2.getTotalSize()));
                    break;
                case "time":
                    resultVal = valueOf(b1.getCreationDate()).compareTo(valueOf(b2.getCreationDate()));
                    break;
                default:
                    resultVal = valueOf(b1.getName()).compareTo(valueOf(b2.getName()));
            }
            return "desc".equalsIgnoreCase(order) ? -resultVal : resultVal;
        });
        return buckets;
    }
}
