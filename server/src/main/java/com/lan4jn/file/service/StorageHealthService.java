package com.lan4jn.file.service;

import com.lan4jn.file.dto.DatasourceHealthDTO;
import com.lan4jn.file.dto.StorageHealthDTO;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.replication.StorageReplicationService;
import com.lan4jn.file.storage.replication.StorageReplicationService.Overview;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry.ManagedDatasource;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.StorageDatasourceConfig.LocalDiagnostics;
import com.lan4jn.file.storage.routing.StorageDatasourceType;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

@Service
public class StorageHealthService {
    private static final Logger log = LogManager.getLogger(StorageHealthService.class);

    private final ObjectStorageProvider storage;
    private final StorageProperties properties;
    private final StorageTrashService trash;
    private final DynamicStorageRegistry registry;
    private final StorageZoneRepository zones;
    private final StorageDatasourceConfigCodec datasourceConfig;
    private final ObjectProvider<StorageReplicationService> replication;

    public StorageHealthService(ObjectStorageProvider storage, StorageProperties properties, StorageTrashService trash) {
        this(storage, properties, trash, null, null, null);
    }

    public StorageHealthService(ObjectStorageProvider storage, StorageProperties properties, StorageTrashService trash,
                                ObjectProvider<DynamicStorageRegistry> registry,
                                ObjectProvider<StorageZoneRepository> zones,
                                ObjectProvider<StorageDatasourceConfigCodec> datasourceConfig) {
        this(storage, properties, trash, registry, zones, datasourceConfig, null);
    }

    @Autowired
    public StorageHealthService(ObjectStorageProvider storage, StorageProperties properties, StorageTrashService trash,
                                ObjectProvider<DynamicStorageRegistry> registry,
                                ObjectProvider<StorageZoneRepository> zones,
                                ObjectProvider<StorageDatasourceConfigCodec> datasourceConfig,
                                ObjectProvider<StorageReplicationService> replication) {
        this.storage = storage;
        this.properties = properties;
        this.trash = trash;
        this.registry = registry == null ? null : registry.getIfAvailable();
        this.zones = zones == null ? null : zones.getIfAvailable();
        this.datasourceConfig = datasourceConfig == null ? null : datasourceConfig.getIfAvailable();
        this.replication = replication;
    }

    public StorageHealthDTO getHealth() {
        if (storage instanceof ZoneRoutingStorageProvider && registry != null && zones != null) {
            return getRoutingHealth();
        }
        String providerType = storage.providerType();
        boolean local = "local".equals(providerType);
        boolean filesystem = local || "fs".equals(providerType);
        boolean supportsTrash = filesystem && storage.supportsTrash();
        StorageProperties.Local settings = properties.getLocal();
        StorageHealth probe = checkProvider(storage, providerType);
        boolean providerHealthy = probe != null && probe.healthy();
        boolean encryptionEnabled = local && (probe == null
                ? settings.getEncryption().isEnabled() : probe.encryptionEnabled());
        boolean filesystemProbeAvailable = filesystem && probe != null;

        StorageTrashService.TrashTotals totals = supportsTrash ? checkTrash() : StorageTrashService.TrashTotals.EMPTY;
        boolean healthy = providerHealthy && totals != null;
        String message = !providerHealthy ? (filesystem ? "本地存储不可用或剩余空间不足" : "存储服务不可用")
                : totals == null ? "回收站统计暂不可用" : "OK";
        if (totals == null) {
            totals = StorageTrashService.TrashTotals.EMPTY;
        }
        Overview overview = replicationOverview();
        return new StorageHealthDTO(providerType, healthy, encryptionEnabled,
                encryptionEnabled ? settings.getEncryption().getActiveKeyId() : null,
                filesystemProbeAvailable ? probe.usableSpaceBytes() : null,
                filesystemProbeAvailable ? probe.totalSpaceBytes() : null,
                filesystem ? settings.getMinFreeSpaceBytes() : null,
                supportsTrash, totals.itemCount(), totals.plainSize(), totals.storedSize(),
                filesystemProbeAvailable ? probe.stagingFileCount() : 0,
                filesystemProbeAvailable ? probe.stagingTotalBytes() : 0, message, List.of(),
                overview.replicaCount(), overview.pendingTaskCount(), overview.deadTaskCount());
    }

    private StorageHealthDTO getRoutingHealth() {
        List<DatasourceProbe> probes = registry.listManagedDatasources().stream().map(this::probeDatasource).toList();
        List<DatasourceHealthDTO> datasources = probes.stream().map(DatasourceProbe::health).toList();
        List<DatasourceHealthDTO> enabled = datasources.stream().filter(DatasourceHealthDTO::enabled).toList();
        boolean sourcesHealthy = !enabled.isEmpty() && enabled.stream().allMatch(DatasourceHealthDTO::healthy);
        boolean supportsTrash = probes.stream().anyMatch(DatasourceProbe::supportsTrash);
        StorageTrashService.TrashTotals totals = supportsTrash ? checkTrash() : StorageTrashService.TrashTotals.EMPTY;
        boolean healthy = sourcesHealthy && totals != null;
        String message = enabled.isEmpty() ? "没有启用的存储数据源" : !sourcesHealthy ? "部分存储数据源不可用"
                : totals == null ? "回收站统计暂不可用" : "OK";
        if (totals == null) {
            totals = StorageTrashService.TrashTotals.EMPTY;
        }
        LocalDiagnostics defaultSettings = probes.stream().filter(p -> p.health().defaultSource())
                .map(DatasourceProbe::localSettings).filter(Objects::nonNull).findFirst().orElse(null);
        long stagingCount = probes.stream().mapToLong(DatasourceProbe::stagingCount).sum();
        long stagingBytes = probes.stream().mapToLong(DatasourceProbe::stagingBytes).sum();
        Overview overview = replicationOverview();
        return new StorageHealthDTO(storage.providerType(), healthy,
                enabled.stream().anyMatch(DatasourceHealthDTO::encryptionEnabled),
                defaultSettings != null && defaultSettings.encryptionEnabled() ? defaultSettings.activeKeyId() : null,
                sumKnownSpace(enabled, DatasourceHealthDTO::usableSpaceBytes),
                sumKnownSpace(enabled, DatasourceHealthDTO::totalSpaceBytes),
                defaultSettings == null ? null : defaultSettings.minFreeSpaceBytes(), supportsTrash,
                totals.itemCount(), totals.plainSize(), totals.storedSize(), stagingCount, stagingBytes, message,
                datasources, overview.replicaCount(), overview.pendingTaskCount(), overview.deadTaskCount());
    }

    private Overview replicationOverview() {
        try {
            StorageReplicationService service = replication == null ? null : replication.getIfAvailable();
            if (service != null) {
                return service.getOverview();
            }
        } catch (RuntimeException failure) {
            log.warn("Storage replication statistics unavailable ({})", failure.getClass().getSimpleName());
        }
        return new Overview(0, 0, 0);
    }

    private DatasourceProbe probeDatasource(ManagedDatasource managed) {
        StorageDatasourceEntity source = managed.entity();
        ObjectStorageProvider provider = managed.provider();
        StorageHealth probe = !source.isEnabled() || provider == null || managed.lastError() != null
                ? null : checkProvider(provider, source.getId());
        LocalDiagnostics settings = readLocalDiagnostics(source);
        boolean healthy = probe != null && probe.healthy();
        boolean encrypted = probe == null ? settings != null && settings.encryptionEnabled() : probe.encryptionEnabled();
        boolean remote = StorageDatasourceType.REMOTE_AGENT.name().equals(source.getType());
        String message = !source.isEnabled() ? "数据源已禁用" : healthy ? "OK"
                : remote ? "远程 Agent 不可用"
                : probe != null && probe.usableSpaceBytes() != null ? "目录不可写或剩余空间不足" : "数据源不可用";
        return new DatasourceProbe(new DatasourceHealthDTO(source.getId(), source.getName(), source.getType(),
                source.isEnabled(), source.isReadOnly(), source.isDefaultSource(), healthy, encrypted,
                probe == null ? null : probe.usableSpaceBytes(), probe == null ? null : probe.totalSpaceBytes(),
                zones.countByDatasourceId(source.getId()), message), settings,
                healthy && !source.isReadOnly() && provider.supportsTrash(),
                probe == null ? 0 : probe.stagingFileCount(), probe == null ? 0 : probe.stagingTotalBytes());
    }

    private LocalDiagnostics readLocalDiagnostics(StorageDatasourceEntity source) {
        if (datasourceConfig == null || !"LOCAL_ENCRYPTED".equals(source.getType())) {
            return null;
        }
        try {
            return datasourceConfig.localDiagnostics(source.getConfigJson());
        } catch (RuntimeException failure) {
            log.warn("Storage diagnostics could not read configuration for datasource {} ({})",
                    source.getId(), failure.getClass().getSimpleName());
            return null;
        }
    }

    private static Long sumKnownSpace(List<DatasourceHealthDTO> datasources, Function<DatasourceHealthDTO, Long> field) {
        List<Long> values = datasources.stream().map(field).filter(Objects::nonNull).toList();
        return values.isEmpty() ? null : values.stream().mapToLong(Long::longValue).sum();
    }

    private StorageHealth checkProvider(ObjectStorageProvider provider, String label) {
        try {
            return provider.healthCheck();
        } catch (RuntimeException failure) {
            log.warn("Storage health check failed for {} ({})", label, failure.getClass().getSimpleName());
            return null;
        }
    }

    private StorageTrashService.TrashTotals checkTrash() {
        try {
            return trash.getHealthTotals();
        } catch (RuntimeException failure) {
            log.warn("Storage trash totals are unavailable ({})", failure.getClass().getSimpleName());
            return null;
        }
    }

    private record DatasourceProbe(DatasourceHealthDTO health, LocalDiagnostics localSettings, boolean supportsTrash,
                                   long stagingCount, long stagingBytes) {
    }
}
