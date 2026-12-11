package com.lan4jn.file.service;

import com.lan4jn.file.dto.ReplicationTaskDTO;
import com.lan4jn.file.dto.ReplicationTaskPageDTO;
import com.lan4jn.file.dto.StorageHealthDTO;
import com.lan4jn.file.dto.ZoneRecoverRequest;
import com.lan4jn.file.dto.ZoneReplicaDTO;
import com.lan4jn.file.dto.ZoneReplicaSaveRequest;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.storage.replication.ReconcileReport;
import com.lan4jn.file.storage.replication.RecoveryReport;
import com.lan4jn.file.storage.replication.StorageReplicationService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Common storage operations for the authenticated local and Agent control planes. */
@Service
public class LocalStorageOperations {
    static final String OPERATOR = "local-agent";

    private final StorageDatasourceAdminService datasources;
    private final BucketService buckets;
    private final StorageHealthService health;
    private final OperationLogService audit;
    private final ObjectProvider<StorageReplicationService> replication;
    private final StorageDatasourceRepository datasourceRows;

    LocalStorageOperations(StorageDatasourceAdminService datasources, BucketService buckets,
                           StorageHealthService health, OperationLogService audit,
                           ObjectProvider<StorageReplicationService> replication, StorageDatasourceRepository datasourceRows) {
        this.datasources = datasources;
        this.buckets = buckets;
        this.health = health;
        this.audit = audit;
        this.replication = replication;
        this.datasourceRows = datasourceRows;
    }

    public <T> T datasource(Function<StorageDatasourceAdminService, T> action) {
        requireZoneRouting();
        return datasources.asLocalAgent(() -> action.apply(datasources));
    }

    private void requireZoneRouting() {
        if (!buckets.usesZoneRouting()) {
            throw new IllegalStateException("当前部署未启用文件区路由");
        }
    }

    public void ping() {
        audited("LOCAL_CONTROL", "PING", null, () -> null);
    }

    public StorageHealthDTO health() {
        return audited("LOCAL_CONTROL", "HEALTH", null, health::getHealth);
    }

    public List<BucketInfo> listZones() {
        return audited("ZONE", "LIST", null, buckets::listManagedZones);
    }

    public BucketInfo createZone(String datasourceId, String displayName, String physicalName,
                                 String description, boolean readOnly) {
        BucketInfo zone = null;
        try {
            requireZoneRouting();
            zone = buckets.createBucket(datasourceId, displayName, physicalName, description, readOnly);
            return zone;
        } finally {
            record("ZONE", "CREATE", zone == null ? null : zone.getZoneId(), zone != null);
        }
    }

    public Optional<BucketInfo> updateZone(String zoneId, String name, String description, boolean readOnly) {
        return audited("ZONE", "UPDATE", zoneId, () -> buckets.updateBucket(zoneId, name, description, readOnly),
                Optional::isPresent);
    }

    public void deleteZone(String zoneId, boolean keepPhysicalData) {
        audited("ZONE", keepPhysicalData ? "DETACH" : "DELETE", zoneId, () -> {
            requireZoneRouting();
            buckets.deleteBucket(zoneId, keepPhysicalData);
            return null;
        });
    }

    public StorageReplicationService.Overview replicationOverview() {
        return replication().getOverview();
    }

    public List<ZoneReplicaDTO> listReplicas(String zoneId) {
        var rows = replication().listReplicas(zoneId);
        var sources = new HashMap<String, StorageDatasourceEntity>();
        datasourceRows.findAllById(rows.stream().map(StorageZoneReplicaEntity::getReplicaDatasourceId)
                .distinct().toList()).forEach(row -> sources.put(row.getId(), row));
        return rows.stream().map(row -> replicaView(row, sources.get(row.getReplicaDatasourceId()))).toList();
    }

    public ZoneReplicaDTO createReplica(String zoneId, ZoneReplicaSaveRequest request) {
        return audited("REPLICATION", "CREATE_REPLICA", zoneId, () -> replicaView(replication().addReplica(zoneId,
                request.replicaDatasourceId(), request.replicaPhysicalName(), request.syncMode(), request.priority(),
                request.enabled())));
    }

    public ZoneReplicaDTO updateReplica(String zoneId, String replicaId, ZoneReplicaSaveRequest request) {
        return audited("REPLICATION", "UPDATE_REPLICA", zoneId, () -> replicaView(replication().updateReplica(
                zoneId, replicaId, request.replicaDatasourceId(), request.replicaPhysicalName(), request.syncMode(),
                request.priority(), request.enabled())));
    }

    public void deleteReplica(String zoneId, String replicaId) {
        audited("REPLICATION", "DELETE_REPLICA", zoneId, () -> {
            replication().deleteReplica(zoneId, replicaId);
            return null;
        });
    }

    public ReplicationTaskPageDTO listReplicationTasks(String zoneId, Status status, int page, int size) {
        var tasks = replication().listTasks(zoneId, status, page, size);
        return new ReplicationTaskPageDTO(tasks.getContent().stream().map(LocalStorageOperations::taskView).toList(),
                tasks.getTotalElements(), tasks.getNumber(), tasks.getSize(), tasks.getTotalPages());
    }

    public int retryDeadTasks(String zoneId) {
        return audited("REPLICATION", "RETRY_DEAD", zoneId, () -> replication().retryDeadTasks(zoneId));
    }

    public ReconcileReport reconcileZone(String zoneId) {
        return audited("REPLICATION", "RECONCILE", zoneId, () -> replication().triggerReconcile(zoneId),
                result -> result.failures().isEmpty());
    }

    public RecoveryReport recoverZone(String zoneId, ZoneRecoverRequest request, String expectedDatasourceId,
                                      String expectedPhysicalName) {
        return audited("REPLICATION", "RECOVER", zoneId, () -> replication().recoverPrimary(zoneId,
                request.replicaId(), request.verifySha256(), expectedDatasourceId, expectedPhysicalName),
                result -> result.failures().isEmpty());
    }

    private StorageReplicationService replication() {
        requireZoneRouting();
        var service = replication.getIfAvailable();
        if (service == null) {
            throw new IllegalStateException("当前部署未启用存储复制管理");
        }
        return service;
    }

    private ZoneReplicaDTO replicaView(StorageZoneReplicaEntity row) {
        return replicaView(row, datasourceRows.findById(row.getReplicaDatasourceId()).orElse(null));
    }

    private static ZoneReplicaDTO replicaView(StorageZoneReplicaEntity row, StorageDatasourceEntity source) {
        return new ZoneReplicaDTO(row.getId(), row.getZoneId(), row.getReplicaDatasourceId(),
                source == null ? null : source.getName(), source == null ? null : source.getType(),
                row.getReplicaPhysicalName(), row.getSyncMode(), row.getPriority(), row.isEnabled(),
                row.getLastSyncedAt(), row.getLastVerifiedAt(), row.getLastError(), row.getCreateTime(), row.getUpdateTime());
    }

    private static ReplicationTaskDTO taskView(StorageReplicationTaskEntity row) {
        return new ReplicationTaskDTO(row.getId(), row.getZoneId(), row.getReplicaId(), row.getOperation(),
                row.getObjectKey(), row.getTargetKey(), row.getExpectedSize(), row.getExpectedSha256(), row.getStatus(),
                row.getRetryCount(), row.getMaxRetries(), row.getNextRetryAt(), row.getLastError(), row.getCreateTime(),
                row.getUpdateTime());
    }

    private <T> T audited(String module, String action, String id, Supplier<T> operation) {
        return audited(module, action, id, operation, ignored -> true);
    }

    private <T> T audited(String module, String action, String id, Supplier<T> operation, Predicate<T> succeeded) {
        boolean success = false;
        try {
            T result = operation.get();
            success = succeeded.test(result);
            return result;
        } finally {
            record(module, action, id, success);
        }
    }

    private void record(String module, String action, String id, boolean success) {
        audit.safeRecord(OPERATOR, module, action, module, id, null, success,
                success ? null : "本机控制面操作未成功", null, null, null);
    }
}
