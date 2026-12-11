package com.lan4jn.file.storage.replication;

import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry.ManagedDatasource;
import com.lan4jn.file.storage.replication.StorageReplicaTransfer.Fingerprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name = "storage.routing.enabled", havingValue = "true", matchIfMissing = true)
public class StorageReconcileService {
    private static final Logger log = LoggerFactory.getLogger(StorageReconcileService.class);
    private static final Set<Status> OUTSTANDING = Set.copyOf(EnumSet.complementOf(EnumSet.of(Status.COMPLETED)));

    private final StorageZoneRepository zones;
    private final StorageZoneReplicaRepository replicas;
    private final StorageReplicationTaskRepository tasks;
    private final DynamicStorageRegistry registry;
    private final StorageReplicationEngine engine;
    private final StorageReplicationProperties properties;

    public StorageReconcileService(StorageZoneRepository zones, StorageZoneReplicaRepository replicas,
                                   StorageReplicationTaskRepository tasks, DynamicStorageRegistry registry,
                                   StorageReplicationEngine engine, StorageReplicationProperties properties) {
        this.zones = zones;
        this.replicas = replicas;
        this.tasks = tasks;
        this.registry = registry;
        this.engine = engine;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "#{@storageReplicationProperties.reconcileIntervalMs > 0 ? @storageReplicationProperties.reconcileIntervalMs : 3600000}",
            initialDelayString = "#{@storageReplicationProperties.reconcileIntervalMs > 0 ? @storageReplicationProperties.reconcileIntervalMs : 3600000}")
    public void reconcileScheduledZones() {
        if (!properties.isEnabled() || properties.getReconcileIntervalMs() <= 0) {
            return;
        }
        replicas.findAll().stream().filter(StorageZoneReplicaEntity::isEnabled)
                .map(StorageZoneReplicaEntity::getZoneId).distinct().forEach(zoneId -> {
                    try {
                        ReconcileReport report = reconcileZone(zoneId, true);
                        if (!report.failures().isEmpty()) {
                            log.warn("区 {} 对账有 {} 项失败", zoneId, report.failures().size());
                        }
                    } catch (RuntimeException failure) {
                        log.warn("区 {} 对账未完成 ({})", zoneId, failure.getClass().getSimpleName());
                    }
                });
    }

    public ReconcileReport reconcileZone(String zoneId) {
        return reconcileZone(zoneId, false);
    }

    private ReconcileReport reconcileZone(String zoneId, boolean scheduled) {
        validateZoneId(zoneId);
        return engine.withReplicaMaintenance(zoneId, () -> reconcile(requireZone(zoneId), scheduled));
    }

    private ReconcileReport reconcile(StorageZoneEntity zone, boolean scheduled) {
        String zoneId = zone.getId();
        List<ReconcileReport.Failure> failures = new ArrayList<>();
        if (engine.isRecoveryIncomplete(zoneId)) {
            return new ReconcileReport(zoneId, 0, 0, 0, 0,
                    List.of(new ReconcileReport.Failure(null, null, "主端回迁尚未完成，暂不对账")));
        }
        if (!properties.isEnabled()) {
            return new ReconcileReport(zoneId, 0, 0, 0, 0,
                    List.of(new ReconcileReport.Failure(null, null, "存储复制未启用")));
        }
        List<StorageZoneReplicaEntity> selected = replicas.findByZoneIdAndEnabledTrueOrderByPriorityAsc(zoneId);
        if (selected.isEmpty()) {
            return new ReconcileReport(zoneId, 0, 0, 0, 0, failures);
        }
        ObjectStorageProvider primary;
        Map<String, StorageObjectSummary> primaryObjects;
        try {
            primary = registry.getProvider(zone.getDatasourceId());
            String bucket = zone.getPhysicalName();
            if (!primary.bucketExists(bucket)) {
                throw new IllegalStateException("主文件区不存在");
            }
            primaryObjects = manifest(primary, bucket);
        } catch (RuntimeException failure) {
            // A failed or missing primary manifest is not an empty authoritative listing.
            log.warn("区 {} 主端清单读取失败 ({})", zoneId, failure.getClass().getSimpleName());
            return new ReconcileReport(zoneId, 0, 0, 0, 0,
                    List.of(new ReconcileReport.Failure(null, null, "无法读取主文件区清单，未投递对账任务")));
        }
        Tombstones protectedMoves = scheduled ? pendingRemovals(zoneId, Set.of(Operation.MOVE, Operation.RENAME))
                : new Tombstones(Set.of(), Set.of());
        long compared = 0;
        long repairs = 0;
        long deletes = 0;
        int checked = 0;
        for (StorageZoneReplicaEntity replica : selected) {
            String replicaId = replica.getId();
            String replicaBucket = replica.getReplicaPhysicalName();
            int failuresBefore = failures.size();
            try {
                ManagedDatasource managed = replicaDatasource(zone, replica);
                if (managed.entity().isReadOnly()) {
                    throw new IllegalStateException("副本数据源只读");
                }
                ObjectStorageProvider backup = managed.provider();
                Map<String, StorageObjectSummary> backupObjects = backup.bucketExists(replicaBucket)
                        ? manifest(backup, replicaBucket) : Map.of();
                if (scheduled && primaryObjects.isEmpty() && !backupObjects.isEmpty()) {
                    failures.add(new ReconcileReport.Failure(replicaId, null, "主端清单为空而副本非空，自动对账未清理副本"));
                    continue;
                }
                for (String key : primaryObjects.keySet()) {
                    try {
                        StorageObjectSummary target = backupObjects.get(key);
                        if (key.endsWith("/")) {
                            if (primary.statObject(zone.getPhysicalName(), key).size() != 0) {
                                throw new IllegalStateException("主端目录标记不是空对象");
                            }
                            if (target == null || target.size() != 0 || !directoryExists(backup, replicaBucket, key)) {
                                engine.enqueue(replicaId, Operation.REPAIR, key, null, 0L, null);
                                repairs++;
                            }
                        } else {
                            Fingerprint source = StorageReplicaTransfer.fingerprint(primary, zone.getPhysicalName(), key);
                            if (!matchesReplica(backup, replicaBucket, key, target, source)) {
                                engine.enqueue(replicaId, Operation.REPAIR, key, null, source.size(), source.sha256());
                                repairs++;
                            }
                        }
                        compared++;
                    } catch (RuntimeException failure) {
                        failures.add(new ReconcileReport.Failure(replicaId, key, "比较对象或投递修复失败"));
                    }
                }
                Set<String> foldedNames = StorageReplicationService.caseInsensitive(managed.entity())
                        ? primaryObjects.keySet().stream().map(name -> name.toLowerCase(Locale.ROOT))
                                .collect(Collectors.toSet()) : Set.of();
                for (String key : backupObjects.keySet()) {
                    if (primaryObjects.containsKey(key) || foldedNames.contains(key.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    if (protectedMoves.protects(key)) {
                        failures.add(new ReconcileReport.Failure(replicaId, key, "移动目标尚未验证，自动对账保留旧副本"));
                        continue;
                    }
                    try {
                        if (engine.withPrimaryMaintenance(zoneId, () -> queueOrphanDelete(zone, primary, replicaId, key))) {
                            deletes++;
                        }
                    } catch (RuntimeException failure) {
                        failures.add(new ReconcileReport.Failure(replicaId, key, "复核主端对象或投递清理失败"));
                    }
                }
                if (failures.size() == failuresBefore && replicas.saveVerificationTime(replicaId, System.currentTimeMillis()) == 1) {
                    checked++;
                }
            } catch (RuntimeException failure) {
                log.warn("区 {} 副本 {} 对账失败 ({})", zoneId, replicaId, failure.getClass().getSimpleName());
                failures.add(new ReconcileReport.Failure(replicaId, null, "无法完成副本清单对账"));
            }
        }
        return new ReconcileReport(zoneId, checked, compared, repairs, deletes, failures);
    }

    private static boolean matchesReplica(ObjectStorageProvider backup, String bucket, String key,
                                          StorageObjectSummary listed, Fingerprint expected) {
        if (listed == null || listed.size() != expected.size()) {
            return false;
        }
        try {
            return expected.equals(StorageReplicaTransfer.fingerprint(backup, bucket, key));
        } catch (RuntimeException failure) {
            // Ciphertext corruption or a stale listing may prevent reading the replica altogether.
            return false;
        }
    }

    private static boolean directoryExists(ObjectStorageProvider provider, String bucket, String key) {
        try {
            return provider.statObject(bucket, key).size() == 0 && provider.isDirectory(bucket, key);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private boolean queueOrphanDelete(StorageZoneEntity zone, ObjectStorageProvider primary, String replicaId,
                                      String key) {
        String bucket = zone.getPhysicalName();
        if (!primary.bucketExists(bucket)) {
            throw new IllegalStateException("主文件区不存在");
        }
        if (StorageReplicaTransfer.statOrNull(primary, bucket, key) != null
                || (key.endsWith("/") && !primary.listObjects(bucket, key, true).isEmpty())) {
            return false;
        }
        engine.enqueue(replicaId, Operation.DELETE, key, null, null, null);
        return true;
    }

    public RecoveryReport recoverPrimaryFromReplica(String zoneId, String replicaId, boolean verifySha256) {
        return recoverPrimaryFromReplica(zoneId, replicaId, verifySha256, null, null);
    }

    public RecoveryReport recoverPrimaryFromReplica(String zoneId, String replicaId, boolean verifySha256,
                                                    String expectedDatasourceId, String expectedPhysicalName) {
        validateZoneId(zoneId);
        if (!properties.isEnabled()) {
            throw new IllegalStateException("存储复制未启用，请先启用后再回迁");
        }
        return engine.withReplicaMaintenance(zoneId, () -> engine.withPrimaryMaintenance(zoneId,
                () -> recover(requireZone(zoneId), replicaId, verifySha256, expectedDatasourceId, expectedPhysicalName)));
    }

    private RecoveryReport recover(StorageZoneEntity zone, String replicaId, boolean verifySha256,
                                   String expectedDatasourceId, String expectedPhysicalName) {
        String zoneId = zone.getId();
        if (replicaId == null || replicaId.isBlank()) {
            throw new IllegalArgumentException("缺少副本 ID");
        }
        StorageZoneReplicaEntity replica = replicas.findById(replicaId)
                .filter(row -> zoneId.equals(row.getZoneId()) && row.isEnabled())
                .orElseThrow(() -> new IllegalArgumentException("指定副本不属于该文件区或未启用"));
        if ((expectedDatasourceId != null || expectedPhysicalName != null)
                && (!replica.getReplicaDatasourceId().equals(expectedDatasourceId)
                || !replica.getReplicaPhysicalName().equals(expectedPhysicalName))) {
            throw new IllegalStateException("副本存储位置已变更，请重新加载并确认回迁来源");
        }
        if (zone.isReadOnly() || registry.getManagedDatasource(zone.getDatasourceId()).entity().isReadOnly()) {
            throw new IllegalStateException("主文件区或其数据源为只读");
        }
        engine.setRecoveryIncomplete(zoneId, true);
        RecoveryReport report = restoreObjects(zone, replica, verifySha256);
        if (report.failures().isEmpty()) {
            engine.setRecoveryIncomplete(zoneId, false);
        }
        return report;
    }

    private RecoveryReport restoreObjects(StorageZoneEntity zone, StorageZoneReplicaEntity replica, boolean verifySha256) {
        String zoneId = zone.getId();
        String replicaId = replica.getId();
        String targetBucket = zone.getPhysicalName();
        String sourceBucket = replica.getReplicaPhysicalName();
        List<RecoveryReport.Failure> failures = new ArrayList<>();
        ObjectStorageProvider source;
        ObjectStorageProvider target;
        List<StorageObjectSummary> objects;
        Tombstones tombstones;
        try {
            ManagedDatasource backup = replicaDatasource(zone, replica);
            source = backup.provider();
            if (!source.healthCheck().healthy() || !source.bucketExists(sourceBucket)) {
                throw new IllegalStateException("副本不可用");
            }
            objects = source.listObjects(sourceBucket, "", true).stream()
                    .sorted(Comparator.comparing(StorageObjectSummary::objectName)).toList();
            // Load all outstanding removals while foreground writes and replica workers are excluded.
            tombstones = pendingRemovals(zoneId);
            target = registry.getProvider(zone.getDatasourceId());
            if (source == target) {
                throw new IllegalStateException("回迁两端不可指向同一存储提供者");
            }
            if (!target.bucketExists(targetBucket)) {
                target.createBucket(targetBucket);
            }
        } catch (RuntimeException failure) {
            log.warn("区 {} 从副本 {} 回迁准备失败 ({})", zoneId, replicaId, failure.getClass().getSimpleName());
            return new RecoveryReport(zoneId, replicaId, 0, 0, 0,
                    List.of(new RecoveryReport.Failure(null, "无法准备回迁：副本不可读、主端不可写或任务状态不可用")));
        }
        long restored = 0;
        long skipped = 0;
        long bytes = 0;
        for (StorageObjectSummary object : objects) {
            String key = object.objectName();
            try {
                if (tombstones.contains(key)) {
                    skipped++;
                    continue;
                }
                var existing = StorageReplicaTransfer.statOrNull(target, targetBucket, key);
                if (existing != null) {
                    if (existing.size() == object.size()
                            && matchesExisting(source, sourceBucket, target, targetBucket, key, verifySha256)) {
                        skipped++;
                    } else {
                        failures.add(new RecoveryReport.Failure(key, "主端已有不同内容的对象，未覆盖"));
                    }
                    continue;
                }
                try {
                    StorageReplicaTransfer.copy(source, sourceBucket, key, target, targetBucket, key, properties,
                            verifySha256);
                } catch (StorageReplicaTransfer.VerificationException failure) {
                    // This key was absent under the primary maintenance lock, and this copy confirmed publication.
                    boolean discarded = discardUnverifiedCopy(target, targetBucket, key);
                    failures.add(new RecoveryReport.Failure(key, discarded
                            ? "主端回读核对失败，已撤回本次写入" : "主端回读核对失败，未能撤回本次写入"));
                    continue;
                }
                restored++;
                bytes += object.size();
            } catch (RuntimeException failure) {
                failures.add(new RecoveryReport.Failure(key, "对象回迁或主端回读核对失败"));
            }
        }
        return new RecoveryReport(zoneId, replicaId, restored, skipped, bytes, failures);
    }

    private static boolean discardUnverifiedCopy(ObjectStorageProvider target, String bucket, String key) {
        try {
            if (target.isDirectory(bucket, key)) {
                return false;
            }
            target.deleteObject(bucket, key);
            return StorageReplicaTransfer.statOrNull(target, bucket, key) == null;
        } catch (StorageObjectNotFoundException ignored) {
            return true;
        } catch (RuntimeException failure) {
            log.warn("主端未通过核对的回迁对象未能撤回 ({})", failure.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean matchesExisting(ObjectStorageProvider source, String sourceBucket,
                                           ObjectStorageProvider target, String targetBucket, String key,
                                           boolean verifySha256) {
        if (key.endsWith("/")) {
            return target.isDirectory(targetBucket, key);
        }
        return !target.isDirectory(targetBucket, key) && (!verifySha256
                || StorageReplicaTransfer.fingerprint(source, sourceBucket, key)
                .equals(StorageReplicaTransfer.fingerprint(target, targetBucket, key)));
    }

    private Tombstones pendingRemovals(String zoneId) {
        return pendingRemovals(zoneId, Set.of(Operation.DELETE, Operation.RENAME, Operation.MOVE));
    }

    private Tombstones pendingRemovals(String zoneId, Set<Operation> operations) {
        Set<String> exact = new HashSet<>();
        Set<String> directories = new HashSet<>();
        tasks.findByZoneIdAndOperationInAndStatusIn(zoneId, operations, OUTSTANDING).forEach(task -> {
            String key = task.getObjectKey();
            if (key.endsWith("/")) {
                directories.add(key);
                exact.add(key.substring(0, key.length() - 1));
            } else {
                exact.add(key);
                exact.add(key + "/");
            }
        });
        return new Tombstones(exact, directories);
    }

    private ManagedDatasource replicaDatasource(StorageZoneEntity zone, StorageZoneReplicaEntity replica) {
        String datasourceId = replica.getReplicaDatasourceId();
        ManagedDatasource managed = registry.getManagedDatasource(datasourceId);
        if (datasourceId.equals(zone.getDatasourceId()) || !managed.entity().isEnabled() || managed.provider() == null
                || zones.findAllByDatasourceId(datasourceId).stream().anyMatch(other -> StorageReplicationService
                        .samePhysicalName(managed.entity(), other.getPhysicalName(), replica.getReplicaPhysicalName()))) {
            throw new IllegalStateException("副本数据源不可用或物理区与主文件区冲突");
        }
        return managed;
    }

    private StorageZoneEntity requireZone(String zoneId) {
        StorageZoneEntity zone = zones.findById(zoneId)
                .orElseThrow(() -> new IllegalArgumentException("文件区不存在"));
        if (!"ACTIVE".equals(zone.getStatus())) {
            throw new IllegalStateException("文件区未启用");
        }
        return zone;
    }

    private static void validateZoneId(String zoneId) {
        if (zoneId == null || zoneId.isBlank()) {
            throw new IllegalArgumentException("缺少文件区 ID");
        }
    }

    private static Map<String, StorageObjectSummary> manifest(ObjectStorageProvider provider, String bucket) {
        return provider.listObjects(bucket, "", true).stream()
                .collect(Collectors.toMap(StorageObjectSummary::objectName, Function.identity()));
    }

    private record Tombstones(Set<String> exact, Set<String> directories) {
        private boolean protects(String key) {
            return contains(key) || (key.endsWith("/") && exact.stream().anyMatch(old -> old.startsWith(key)));
        }

        private boolean contains(String key) {
            if (exact.contains(key)) {
                return true;
            }
            for (int slash = key.indexOf('/'); slash >= 0; slash = key.indexOf('/', slash + 1)) {
                if (directories.contains(key.substring(0, slash + 1))) {
                    return true;
                }
            }
            return false;
        }
    }
}
