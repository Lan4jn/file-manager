package com.lan4jn.file.service;

import com.lan4jn.file.dto.ImportZonesRequest;
import com.lan4jn.file.dto.ScannedPhysicalZoneDTO;
import com.lan4jn.file.dto.StorageDatasourceDTO;
import com.lan4jn.file.dto.StorageDatasourceSaveRequest;
import com.lan4jn.file.dto.StorageDatasourceTestRequest;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.rbac.PermissionCodes;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.RawFsSecurityActor;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.fs.RawFsStorageProvider;
import com.lan4jn.file.storage.remote.RemoteAgentStorageProvider;
import com.lan4jn.file.storage.replication.StorageReplicationEngine;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.StorageDatasourceConfig;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.StorageDatasourceType;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class StorageDatasourceAdminService {
    private static final Logger log = LogManager.getLogger(StorageDatasourceAdminService.class);

    private final StorageDatasourceRepository datasources;
    private final StorageZoneRepository zones;
    private final StorageZoneReplicaRepository replicas;
    private final ObjectProvider<StorageReplicationEngine> replication;
    private final StorageObjectRepository objects;
    private final StorageBucketRepository buckets;
    private final DynamicStorageRegistry registry;
    private final StorageDatasourceConfigCodec configs;
    private final ObjectProvider<ZoneRoutingStorageProvider> routing;
    private final PermissionAssertService permissions;
    private final OperationLogService audit;
    private final TransactionTemplate transaction;
    private final ThreadLocal<Boolean> localAgent = new ThreadLocal<>();

    public StorageDatasourceAdminService(StorageDatasourceRepository datasources, StorageZoneRepository zones,
                                         StorageObjectRepository objects, StorageBucketRepository buckets,
                                         DynamicStorageRegistry registry,
                                         StorageDatasourceConfigCodec configs,
                                         ObjectProvider<ZoneRoutingStorageProvider> routing,
                                         StorageZoneReplicaRepository replicas, ObjectProvider<StorageReplicationEngine> replication,
                                         PermissionAssertService permissions, OperationLogService audit,
                                         PlatformTransactionManager transactionManager) {
        this.datasources = datasources;
        this.zones = zones;
        this.replicas = replicas;
        this.replication = replication;
        this.objects = objects;
        this.buckets = buckets;
        this.registry = registry;
        this.configs = configs;
        this.routing = routing;
        this.permissions = permissions;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public List<StorageDatasourceDTO> listDatasources() {
        return authorized("LIST", null, () -> {
            registry.initialize();
            return datasources.findAll().stream().sorted(Comparator.comparing(StorageDatasourceEntity::getName))
                    .map(this::view).toList();
        });
    }

    public StorageDatasourceDTO getDatasource(String id) {
        return authorized("GET", id, () -> {
            registry.initialize();
            return view(requireDatasource(id));
        });
    }

    public StorageDatasourceDTO createDatasource(StorageDatasourceSaveRequest request) {
        String id = UUID.randomUUID().toString();
        return authorized("CREATE", id, () -> mutate(id, () -> {
            var row = new StorageDatasourceEntity();
            row.setId(id);
            row.setEnabled(true);
            row.setCreateTime(System.currentTimeMillis());
            return save(row, request, true);
        }));
    }

    public StorageDatasourceDTO updateDatasource(String id, StorageDatasourceSaveRequest request) {
        return authorized("UPDATE", id, () -> mutate(id, () -> save(requireDatasource(id), request, false)));
    }

    public StorageDatasourceDTO toggleDatasource(String id, boolean enabled) {
        return authorized("TOGGLE", id, () -> mutate(id, () -> {
            StorageDatasourceEntity row = requireDatasource(id);
            if (!enabled && row.isDefaultSource()) {
                throw new IllegalStateException("不能禁用默认数据源，请先设置其他默认数据源");
            }
            row.setEnabled(enabled);
            row.setUpdateTime(System.currentTimeMillis());
            return new Change(datasources.save(row), false);
        }));
    }

    public StorageDatasourceDTO setDefaultDatasource(String id) {
        return authorized("DEFAULT", id, () -> mutate(id, () -> {
            StorageDatasourceEntity row = requireDatasource(id);
            requireEnabledDefault(row.isEnabled());
            requireAvailableDefault(row);
            boolean switched = clearOtherDefaults(id);
            row.setDefaultSource(true);
            row.setUpdateTime(System.currentTimeMillis());
            return new Change(datasources.save(row), switched);
        }));
    }

    public void deleteDatasource(String id) {
        authorized("DELETE", id, () -> {
            synchronized (mutationLock()) {
                return topologyChange(() -> {
                    registry.initialize();
                    StorageDatasourceEntity row = requireDatasource(id);
                    if (row.isDefaultSource()) {
                        throw new IllegalStateException("不能删除默认数据源，请先设置其他默认数据源");
                    }
                    if (zones.countByDatasourceId(id) != 0) {
                        throw new IllegalStateException("该数据源下仍有文件区，请先删除或解除纳管");
                    }
                    if (replicas.existsByReplicaDatasourceId(id)) {
                        throw new IllegalStateException("该数据源仍用作文件区副本，请先移除副本配置");
                    }
                    if (hasTrash(row)) {
                        throw new IllegalStateException("该数据源的回收站仍有未清理条目，请先清理回收站");
                    }
                    if (hasEncryptedBuckets(row)) {
                        throw new IllegalStateException("该数据源仍有加密物理文件区，请重新纳管并处理后再删除数据源");
                    }
                    datasources.deleteById(id);
                    publish(() -> registry.evictDatasource(id));
                    return null;
                });
            }
        });
    }

    public StorageHealth testConnection(StorageDatasourceTestRequest request) {
        return authorized("TEST", request == null ? null : request.getId(), () -> {
            requireRequest(request);
            StorageDatasourceEntity row = null;
            if (request.getId() != null && !request.getId().isBlank()) {
                registry.initialize();
                row = requireDatasource(request.getId());
            }
            StorageDatasourceType type = readType(request.getType(), row);
            String json = prepareConfig(type, row, request, false);
            boolean readOnly = defaultValue(request.getReadOnly(), row != null && row.isReadOnly());
            StorageHealth health = registry.testConnection(type, json, readOnly);
            return new StorageHealth(health.providerType(), health.healthy(), health.encryptionEnabled(),
                    health.healthy() ? "OK" : "存储数据源连接测试失败", health.usableSpaceBytes(), health.totalSpaceBytes(),
                    health.stagingFileCount(), health.stagingTotalBytes());
        });
    }

    public List<ScannedPhysicalZoneDTO> scanPhysicalZones(String datasourceId) {
        return authorized("SCAN_ZONES", datasourceId, () -> {
            registry.initialize();
            requireDatasource(datasourceId);
            List<String> physicalNames = registry.scanPhysicalNames(datasourceId, true);
            Map<String, StorageZoneEntity> imported = zones.findAllByDatasourceId(datasourceId).stream()
                    .collect(Collectors.toMap(StorageZoneEntity::getPhysicalName, Function.identity()));
            var replicaPhysicalNames = replicas.findByReplicaDatasourceId(datasourceId).stream()
                    .map(StorageZoneReplicaEntity::getReplicaPhysicalName).toList();
            return physicalNames.stream()
                    .filter(physicalName -> replicaPhysicalNames.stream().noneMatch(physicalName::equalsIgnoreCase))
                    .map(physicalName -> {
                        StorageZoneEntity zone = imported.get(physicalName);
                        return new ScannedPhysicalZoneDTO(physicalName, zone != null, zone == null ? null : zone.getId(),
                                zone == null ? physicalName.substring(0, Math.min(physicalName.length(), 128)) : zone.getName());
                    }).toList();
        });
    }

    public List<BucketInfo> importPhysicalZones(String datasourceId, ImportZonesRequest request) {
        return authorized("IMPORT_ZONES", datasourceId, () -> {
            ZoneRoutingStorageProvider router = routing.getIfAvailable();
            if (router == null) {
                throw new IllegalStateException("存储路由未启用，无法导入文件区");
            }
            synchronized (router) {
                registry.initialize();
                StorageDatasourceEntity source = requireDatasource(datasourceId);
                if (request == null || request.items() == null || request.items().isEmpty()) {
                    throw new IllegalArgumentException("请选择要导入的文件区");
                }
                return router.importZones(datasourceId, request.items()).stream()
                        .map(zone -> BucketInfo.fromZone(zone, source)).toList();
            }
        });
    }

    private StorageDatasourceDTO mutate(String id, Supplier<Change> write) {
        synchronized (mutationLock()) {
            Change change = topologyChange(() -> {
                registry.initialize();
                Change result;
                try {
                    result = transaction.execute(status -> write.get());
                } catch (DataIntegrityViolationException e) {
                    throw new IllegalStateException("无法保存数据源，请检查名称是否重复或配置是否过长");
                }
                // Publish after commit; switching defaults requires one atomic registry snapshot.
                publish(result.switchedDefault() ? registry::reloadAll : () -> registry.reloadDatasource(id));
                return result;
            });
            return view(change.row());
        }
    }

    private <T> T topologyChange(Supplier<T> operation) {
        var engine = replication.getIfAvailable();
        return engine == null ? operation.get() : engine.withTopologyChange(operation);
    }

    private void publish(Runnable refresh) {
        try {
            refresh.run();
        } catch (RuntimeException failure) {
            registry.invalidateSnapshot();
            log.warn("数据源配置已提交，运行时快照刷新失败（{}）", failure.getClass().getSimpleName());
            throw new IllegalStateException("数据源配置已保存，但热加载暂未完成，请稍后重试");
        }
    }

    private Object mutationLock() {
        ZoneRoutingStorageProvider router = routing.getIfAvailable();
        return router == null ? this : router;
    }

    private Change save(StorageDatasourceEntity row, StorageDatasourceSaveRequest request, boolean create) {
        requireRequest(request);
        String name = request.getName() == null ? row.getName() : request.getName().strip();
        if (name == null || name.isBlank() || name.length() > 128) {
            throw new IllegalArgumentException("数据源名称不能为空且最多 128 个字符");
        }
        if (datasources.existsByNameAndIdNot(name, row.getId())) {
            throw new IllegalArgumentException("数据源名称已存在");
        }
        StorageDatasourceType type = readType(request.getType(), row);
        String config = prepareConfig(type, row, request, true);
        boolean readOnly = defaultValue(request.getReadOnly(), row.isReadOnly());
        if (readOnly && replicas.existsByReplicaDatasourceIdAndEnabledTrue(row.getId())) {
            throw new IllegalStateException("该数据源有已启用的文件区副本，不能设置为只读");
        }
        boolean configChanged = !type.name().equals(row.getType()) || !Objects.equals(config, row.getConfigJson());
        if (!create && configChanged) {
            validateConfigChange(row, type, config);
        }
        boolean enabled = defaultValue(request.getEnabled(), row.isEnabled());
        boolean defaultSource = defaultValue(request.getDefaultSource(), row.isDefaultSource());
        if (row.isDefaultSource() && !defaultSource) {
            throw new IllegalStateException("不能直接取消默认数据源，请先设置其他默认数据源");
        }
        if (defaultSource) {
            requireEnabledDefault(enabled);
        }
        String description = request.getDescription();
        if (description != null) {
            if (description.length() > 500) {
                throw new IllegalArgumentException("数据源描述最多 500 个字符");
            }
            row.setDescription(description);
        }
        boolean checkDefault = defaultSource && (!row.isDefaultSource() || configChanged || readOnly != row.isReadOnly());
        row.setConfigJson(config);
        row.setType(type.name());
        row.setName(name);
        row.setEnabled(enabled);
        row.setReadOnly(readOnly);
        if (checkDefault) {
            requireAvailableDefault(row);
        }
        row.setDefaultSource(defaultSource);
        row.setUpdateTime(System.currentTimeMillis());
        boolean switched = defaultSource && clearOtherDefaults(row.getId());
        return new Change(datasources.save(row), switched);
    }

    private boolean clearOtherDefaults(String id) {
        var previous = datasources.findAllByDefaultSourceTrue().stream()
                .filter(other -> !id.equals(other.getId())).toList();
        for (StorageDatasourceEntity other : previous) {
            other.setDefaultSource(false);
            other.setUpdateTime(System.currentTimeMillis());
        }
        return !previous.isEmpty();
    }

    private String prepareConfig(StorageDatasourceType type, StorageDatasourceEntity row,
                                 StorageDatasourceSaveRequest request, boolean persist) {
        String previous = row != null && type.name().equals(row.getType()) ? row.getConfigJson() : null;
        try {
            return configs.prepareAdminConfig(type, previous, request.getConfig(), persist);
        } catch (StorageException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }

    private void validateConfigChange(StorageDatasourceEntity row, StorageDatasourceType type, String config) {
        boolean localEncrypted = StorageDatasourceType.LOCAL_ENCRYPTED.name().equals(row.getType());
        boolean attached = localEncrypted || zones.countByDatasourceId(row.getId()) > 0;
        boolean sameLocation = type.name().equals(row.getType())
                && registry.sameBackend(type, row.getConfigJson(), config);
        if (!sameLocation && replicas.existsByReplicaDatasourceId(row.getId())) {
            throw new IllegalStateException("该数据源仍用作文件区副本，不能更改存储位置或类型");
        }
        if (!sameLocation && (attached || hasTrash(row))) {
            throw new IllegalStateException("该数据源仍依赖原后端或加密存储，不能更改存储位置或类型");
        }
        if (localEncrypted && hasEncryptedBuckets(row) && !configs.preservesLocalKeys(row.getConfigJson(), config)) {
            throw new IllegalStateException("不能替换或移除已有密钥，请用新的密钥 ID 并保留原密钥");
        }
    }

    private boolean hasEncryptedBuckets(StorageDatasourceEntity row) {
        return StorageDatasourceType.LOCAL_ENCRYPTED.name().equals(row.getType())
                && buckets.existsByDatasourceId(configs.usesLegacyMetadataScope(row) ? null : row.getId());
    }

    private boolean hasTrash(StorageDatasourceEntity row) {
        StorageDatasourceType type = StorageDatasourceType.parse(row.getType());
        if (type == StorageDatasourceType.LOCAL_ENCRYPTED) {
            return objects.countTrashInScope(configs.usesLegacyMetadataScope(row) ? null : row.getId()) > 0;
        }
        if (type == StorageDatasourceType.FS) {
            try {
                var settings = (StorageDatasourceConfig.Fs) configs.resolve(type, row.getConfigJson());
                return !Files.notExists(settings.rootDir()) && new RawFsStorageProvider(settings.rootDir(), true,
                        settings.minFreeSpaceBytes(), settings.trashRetentionDays(),
                        RawFsSecurityActor::currentUsername).hasTrashData();
            } catch (StorageException e) {
                throw new IllegalStateException("无法确认该数据源回收站状态，请检查存储配置和挂载状态");
            }
        }
        if (type == StorageDatasourceType.REMOTE_AGENT) {
            try {
                var settings = (StorageDatasourceConfig.RemoteAgent) configs.resolve(type, row.getConfigJson());
                try (var provider = new RemoteAgentStorageProvider(settings, true)) {
                    return provider.summarizeTrash(null).itemCount() > 0;
                }
            } catch (RuntimeException e) {
                throw new IllegalStateException("无法确认该数据源回收站状态，请检查远程 Agent 配置及连接");
            }
        }
        return false;
    }

    private StorageDatasourceDTO view(StorageDatasourceEntity row) {
        StorageHealth health = null;
        Map<String, Object> config = Map.of();
        try {
            config = configs.adminView(StorageDatasourceType.parse(row.getType()), row.getConfigJson());
        } catch (StorageException e) {
            log.debug("无法读取数据源配置摘要：{}", row.getId());
        }
        if (row.isEnabled()) {
            try {
                var provider = registry.getManagedDatasource(row.getId()).provider();
                health = provider == null ? null : provider.healthCheck();
            } catch (RuntimeException e) {
                log.debug("数据源 {} 健康检查失败（{}）", row.getId(), e.getClass().getSimpleName());
            }
        }
        boolean healthy = health != null && health.healthy();
        String message = !row.isEnabled() ? "数据源已禁用" : healthy ? "OK" : "存储数据源不可用";
        return new StorageDatasourceDTO(row.getId(), row.getName(), row.getType(), row.isReadOnly(), row.isEnabled(),
                row.isDefaultSource(), row.getDescription(), row.getCreateTime(), row.getUpdateTime(),
                zones.countByDatasourceId(row.getId()), healthy, health == null ? null : health.usableSpaceBytes(),
                health == null ? null : health.totalSpaceBytes(), message, config);
    }

    private StorageDatasourceEntity requireDatasource(String id) {
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new IllegalArgumentException("无效的数据源 ID");
        }
        return datasources.findById(id).orElseThrow(() -> new IllegalArgumentException("数据源不存在"));
    }

    private static void requireRequest(StorageDatasourceSaveRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请填写数据源配置");
        }
    }

    private static StorageDatasourceType readType(String requested, StorageDatasourceEntity row) {
        try {
            return StorageDatasourceType.parse(requested == null && row != null ? row.getType() : requested);
        } catch (StorageException e) {
            throw new IllegalArgumentException("不支持的存储数据源类型");
        }
    }

    private static void requireEnabledDefault(boolean enabled) {
        if (!enabled) {
            throw new IllegalStateException("默认数据源必须已启用");
        }
    }

    private void requireAvailableDefault(StorageDatasourceEntity row) {
        if (!registry.canUseAsDefault(row)) {
            throw new IllegalStateException("数据源不可用，不能设为默认数据源");
        }
    }

    private static boolean defaultValue(Boolean input, boolean fallback) {
        return input == null ? fallback : input;
    }

    <T> T asLocalAgent(Supplier<T> operation) {
        if (Boolean.TRUE.equals(localAgent.get())) {
            return operation.get();
        }
        localAgent.set(true);
        try {
            return operation.get();
        } finally {
            localAgent.remove();
        }
    }

    private <T> T authorized(String action, String id, Supplier<T> operation) {
        String operator = null;
        boolean success = false;
        try {
            if (Boolean.TRUE.equals(localAgent.get())) {
                operator = LocalStorageOperations.OPERATOR;
            } else {
                PermissionSnapshot snapshot = permissions.currentSnapshot();
                operator = snapshot.username();
                if (!snapshot.superAdmin() && (!snapshot.roles().contains("ADMIN")
                        || !snapshot.apiPermissions().contains(PermissionCodes.API_DATASOURCE_MANAGE))) {
                    throw new SecurityException("需要管理员角色及数据源管理权限");
                }
            }
            T result = operation.get();
            success = !(result instanceof StorageHealth health) || health.healthy();
            return result;
        } finally {
            var context = RequestContextHolder.getRequestAttributes();
            audit.safeRecord(operator, "DATASOURCE", action, "DATASOURCE", id, null, success,
                    success ? null : "数据源操作未成功", null, null,
                    context instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null);
        }
    }

    private record Change(StorageDatasourceEntity row, boolean switchedDefault) {
    }
}
