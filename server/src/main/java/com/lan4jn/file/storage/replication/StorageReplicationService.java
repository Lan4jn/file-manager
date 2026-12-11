package com.lan4jn.file.storage.replication;

import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.fs.RawFsPaths;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.StorageDatasourceType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

@Service
@ConditionalOnProperty(name = "storage.routing.enabled", havingValue = "true", matchIfMissing = true)
public class StorageReplicationService {
    private final StorageZoneRepository zones;
    private final StorageZoneReplicaRepository replicas;
    private final StorageReplicationTaskRepository tasks;
    private final DynamicStorageRegistry registry;
    private final StorageReplicationEngine engine;
    private final StorageReconcileService reconcile;
    private final TransactionTemplate transaction;

    public StorageReplicationService(StorageZoneRepository zones, StorageZoneReplicaRepository replicas,
                                     StorageReplicationTaskRepository tasks, DynamicStorageRegistry registry,
                                     StorageReplicationEngine engine, StorageReconcileService reconcile,
                                     PlatformTransactionManager transactionManager) {
        this.zones = zones;
        this.replicas = replicas;
        this.tasks = tasks;
        this.registry = registry;
        this.engine = engine;
        this.reconcile = reconcile;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public List<StorageZoneReplicaEntity> listReplicas(String zoneId) {
        requireZone(zoneId);
        return replicas.findByZoneIdOrderByPriorityAsc(zoneId);
    }

    public StorageZoneReplicaEntity addReplica(String zoneId, String replicaDatasourceId, String replicaPhysicalName,
                                               SyncMode syncMode, int priority, boolean enabled) {
        requireId(zoneId, "文件区 ID");
        return changeConfiguration(zoneId, () -> {
            var replica = new StorageZoneReplicaEntity();
            replica.setZoneId(zoneId);
            replica.setCreateTime(System.currentTimeMillis());
            return saveReplica(replica, replicaDatasourceId, replicaPhysicalName, syncMode, priority, enabled);
        });
    }

    public StorageZoneReplicaEntity updateReplica(String replicaId, String replicaDatasourceId,
                                                  String replicaPhysicalName, SyncMode syncMode, int priority,
                                                  boolean enabled) {
        return updateReplica(requireReplica(replicaId).getZoneId(), replicaId, replicaDatasourceId,
                replicaPhysicalName, syncMode, priority, enabled);
    }

    public StorageZoneReplicaEntity updateReplica(String zoneId, String replicaId, String replicaDatasourceId,
                                                   String replicaPhysicalName, SyncMode syncMode, int priority,
                                                   boolean enabled) {
        requireId(zoneId, "文件区 ID");
        return changeConfiguration(zoneId, () -> saveReplica(requireReplicaInZone(zoneId, replicaId),
                replicaDatasourceId, replicaPhysicalName, syncMode, priority, enabled));
    }

    public void deleteReplica(String replicaId) {
        deleteReplica(requireReplica(replicaId).getZoneId(), replicaId);
    }

    public void deleteReplica(String zoneId, String replicaId) {
        requireId(zoneId, "文件区 ID");
        changeConfiguration(zoneId, () -> {
            StorageZoneReplicaEntity current = requireReplicaInZone(zoneId, replicaId);
            if (engine.isRecoveryIncomplete(zoneId)) {
                throw new StorageException("主端回迁尚未完成，暂不能移除该文件区的副本");
            }
            tasks.deleteByReplicaId(replicaId);
            replicas.delete(current);
            return null;
        });
    }

    public Page<StorageReplicationTaskEntity> listTasks(String zoneId, Status status, int page, int size) {
        requireZone(zoneId);
        if (page < 0 || size < 1) {
            throw new IllegalArgumentException("非法的复制任务分页参数");
        }
        PageRequest request = PageRequest.of(page, size, Sort.by(Sort.Order.desc("createTime"), Sort.Order.desc("id")));
        return status == null ? tasks.findByZoneId(zoneId, request) : tasks.findByZoneIdAndStatus(zoneId, status, request);
    }

    public int retryDeadTasks(String zoneId) {
        requireZone(zoneId);
        return engine.withReplicaMaintenance(zoneId, () -> transaction.execute(status -> {
            List<StorageReplicationTaskEntity> deadTasks = tasks.findByZoneIdAndStatus(zoneId, Status.DEAD);
            long now = System.currentTimeMillis();
            deadTasks.forEach(task -> {
                task.setStatus(Status.PENDING);
                task.setRetryCount(0);
                task.setNextRetryAt(now);
                task.setLastError(null);
                task.setUpdateTime(now);
            });
            if (!deadTasks.isEmpty()) {
                tasks.saveAll(deadTasks);
            }
            return deadTasks.size();
        }));
    }

    public ReconcileReport triggerReconcile(String zoneId) {
        return reconcile.reconcileZone(zoneId);
    }

    public RecoveryReport recoverPrimary(String zoneId, String replicaId, boolean verifySha256) {
        return recoverPrimary(zoneId, replicaId, verifySha256, null, null);
    }

    public RecoveryReport recoverPrimary(String zoneId, String replicaId, boolean verifySha256,
                                        String expectedDatasourceId, String expectedPhysicalName) {
        return reconcile.recoverPrimaryFromReplica(zoneId, replicaId, verifySha256,
                expectedDatasourceId, expectedPhysicalName);
    }

    /** Only repository reads: a health/status request must never run replication or reconciliation. */
    public Overview getOverview() {
        return new Overview(replicas.count(),
                tasks.countByStatus(Status.PENDING) + tasks.countByStatus(Status.RUNNING) + tasks.countByStatus(Status.FAILED),
                tasks.countByStatus(Status.DEAD));
    }

    private <T> T changeConfiguration(String zoneId, Supplier<T> operation) {
        return engine.withReplicaMaintenance(zoneId, () -> engine.withPrimaryMaintenance(zoneId,
                () -> engine.withTopologyChange(() -> transaction.execute(status -> operation.get()))));
    }

    private StorageZoneReplicaEntity saveReplica(StorageZoneReplicaEntity replica, String datasourceId, String physicalName,
                                                 SyncMode syncMode, int priority, boolean enabled) {
        requireId(datasourceId, "副本数据源 ID");
        if (physicalName == null || physicalName.isBlank() || physicalName.length() > 255
                || !physicalName.equals(physicalName.strip()) || syncMode == null || priority < 0) {
            throw new IllegalArgumentException("无效的副本物理名称、同步模式或优先级");
        }
        StorageZoneEntity zone = requireZone(replica.getZoneId());
        if (datasourceId.equals(zone.getDatasourceId())) {
            throw new IllegalArgumentException("副本不能与主文件区使用同一数据源");
        }
        StorageDatasourceEntity datasource = registry.getManagedDatasource(datasourceId).entity();
        if (datasource.isReadOnly()) {
            throw new IllegalArgumentException("只读数据源不能用作副本");
        }
        if (enabled && !datasource.isEnabled()) {
            throw new IllegalArgumentException("不能启用位于已禁用数据源的副本");
        }
        validatePhysicalName(datasource, physicalName);
        String replicaId = replica.getId();
        if (replicas.findByZoneIdAndReplicaDatasourceId(zone.getId(), datasourceId)
                .filter(row -> !Objects.equals(replicaId, row.getId())).isPresent()) {
            throw new IllegalArgumentException("该文件区已在此数据源配置副本");
        }
        if (replicas.findByReplicaDatasourceId(datasourceId).stream().anyMatch(row -> !Objects.equals(replicaId, row.getId())
                && samePhysicalName(datasource, row.getReplicaPhysicalName(), physicalName))
                || zones.findAllByDatasourceId(datasourceId).stream().anyMatch(row ->
                samePhysicalName(datasource, row.getPhysicalName(), physicalName))) {
            throw new IllegalArgumentException("副本物理区已被其他文件区占用");
        }
        boolean changingDestination = replica.getReplicaDatasourceId() != null
                && (!Objects.equals(replica.getReplicaDatasourceId(), datasourceId)
                || !Objects.equals(replica.getReplicaPhysicalName(), physicalName));
        if (changingDestination) {
            if (engine.isRecoveryIncomplete(zone.getId())) {
                throw new StorageException("主端回迁尚未完成，暂不能更改已有副本的存储位置");
            }
            tasks.deleteByReplicaId(replicaId);
            replica.setLastError(null);
            replica.setLastSyncedAt(null);
            replica.setLastVerifiedAt(null);
        }
        replica.setReplicaDatasourceId(datasourceId);
        replica.setReplicaPhysicalName(physicalName);
        replica.setSyncMode(syncMode);
        replica.setPriority(priority);
        replica.setEnabled(enabled);
        replica.setUpdateTime(System.currentTimeMillis());
        return replicas.save(replica);
    }

    static boolean caseInsensitive(StorageDatasourceEntity datasource) {
        return StorageDatasourceType.FS.name().equals(datasource.getType())
                || StorageDatasourceType.REMOTE_AGENT.name().equals(datasource.getType());
    }

    static boolean samePhysicalName(StorageDatasourceEntity datasource, String first, String second) {
        return first != null && (caseInsensitive(datasource) ? first.equalsIgnoreCase(second) : first.equals(second));
    }

    private static void validatePhysicalName(StorageDatasourceEntity datasource, String name) {
        boolean valid = switch (StorageDatasourceType.parse(datasource.getType())) {
            case FS, REMOTE_AGENT -> RawFsPaths.validZone(name);
            case MINIO -> name.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]") && !name.contains("..")
                    && !name.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
            case LOCAL_ENCRYPTED -> name.length() <= 128 && name.indexOf('\0') < 0;
        };
        if (!valid) {
            throw new IllegalArgumentException("无效的副本物理区名称");
        }
    }

    private StorageZoneEntity requireZone(String id) {
        requireId(id, "文件区 ID");
        return zones.findById(id).orElseThrow(() -> new IllegalArgumentException("文件区不存在"));
    }

    private StorageZoneReplicaEntity requireReplica(String id) {
        requireId(id, "副本 ID");
        return replicas.findById(id).orElseThrow(() -> new IllegalArgumentException("副本不存在"));
    }

    private StorageZoneReplicaEntity requireReplicaInZone(String zoneId, String replicaId) {
        requireId(replicaId, "副本 ID");
        return replicas.findById(replicaId).filter(row -> zoneId.equals(row.getZoneId()))
                .orElseThrow(() -> new IllegalArgumentException("指定副本不属于该文件区或不存在"));
    }

    private static void requireId(String id, String name) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("缺少" + name);
        }
    }

    public record Overview(long replicaCount, long pendingTaskCount, long deadTaskCount) {
    }
}
