package com.lan4jn.file.storage.routing;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lan4jn.file.config.MinioMultipartClient;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.MinioStorageProvider;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.RawFsSecurityActor;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageRequestException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import com.lan4jn.file.storage.fs.RawFsStorageProvider;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import com.lan4jn.file.storage.remote.RemoteAgentStorageProvider;
import io.minio.MinioClient;
import jakarta.annotation.PreDestroy;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 管理已持久化的数据源；按不可变快照发布配置，读取不会等待正在构建的热加载快照。 */
@Component
public final class DynamicStorageRegistry {
    public static final String DEFAULT_DATASOURCE_ID = "default";

    private static final Logger log = LoggerFactory.getLogger(DynamicStorageRegistry.class);
    private static final String UNAVAILABLE = "存储数据源不可用";
    private static final String DISABLED = "存储数据源已禁用";
    private static final String CONNECTION_FAILED = "存储数据源连接测试失败";

    private final StorageDatasourceRepository datasources;
    private final StorageZoneRepository zones;
    private final StorageDatasourceConfigCodec configs;
    private final Environment environment;
    private final StorageProperties legacy;
    private final ObjectProvider<MinioStorageProvider> legacyMinio;
    private final ObjectProvider<LocalEncryptedStorageProvider> legacyLocal;
    private final ObjectProvider<StorageBucketRepository> buckets;
    private final ObjectProvider<StorageObjectRepository> objects;
    private final ObjectProvider<PlatformTransactionManager> transactionManager;
    // 所有在线客户端共享 registry 拥有的连接池/调度器；更新快照不会取消旧客户端的在途 IO。
    private final OkHttpClient managedHttp = new OkHttpClient();
    private final Map<String, PinnedRoot> encryptedRoots = new HashMap<>();
    private Map<String, Backend> activeBackends = Map.of();
    private volatile Map<String, ManagedDatasource> snapshot;
    private volatile boolean reloadRequired;

    public DynamicStorageRegistry(StorageDatasourceRepository datasources, StorageZoneRepository zones,
                                  StorageDatasourceConfigCodec configs, Environment environment, StorageProperties legacy,
                                  ObjectProvider<MinioStorageProvider> legacyMinio,
                                  ObjectProvider<LocalEncryptedStorageProvider> legacyLocal,
                                  ObjectProvider<StorageBucketRepository> buckets,
                                  ObjectProvider<StorageObjectRepository> objects,
                                  ObjectProvider<PlatformTransactionManager> transactionManager) {
        this.datasources = datasources;
        this.zones = zones;
        this.configs = configs;
        this.environment = environment;
        this.legacy = legacy;
        this.legacyMinio = legacyMinio;
        this.legacyLocal = legacyLocal;
        this.buckets = buckets;
        this.objects = objects;
        this.transactionManager = transactionManager;
    }

    /** 由路由/诊断按需触发；成功后不会为每次操作查询配置表。 */
    public void initialize() {
        if (snapshot == null || reloadRequired) {
            synchronized (this) {
                if (snapshot == null || reloadRequired) {
                    loadAll(snapshot == null);
                }
            }
        }
    }

    public ObjectStorageProvider getProvider(String datasourceId) {
        ManagedDatasource source = getManagedDatasource(datasourceId);
        if (!source.entity().isEnabled()) {
            throw new StorageRequestException(DISABLED + "：" + datasourceId);
        }
        if (source.provider() == null) {
            throw new StorageException(source.lastError() + "：" + datasourceId);
        }
        return source.provider();
    }

    public ManagedDatasource getManagedDatasource(String datasourceId) {
        initialize();
        ManagedDatasource source = snapshot.get(datasourceId);
        if (source == null) {
            throw new StorageRequestException("存储数据源未登记：" + datasourceId);
        }
        return new ManagedDatasource(copy(source.entity()), source.provider(), source.lastError());
    }

    public List<ManagedDatasource> listManagedDatasources() {
        initialize();
        return snapshot.values().stream().map(source ->
                new ManagedDatasource(copy(source.entity()), source.provider(), source.lastError())).toList();
    }

    public String getPublicUrl(String datasourceId) {
        initialize();
        ManagedDatasource source = snapshot.get(datasourceId);
        if (source == null || source.provider() == null) {
            return "";
        }
        try {
            // A Remote Agent public origin is used only by scoped transfer tickets, never as a raw object base.
            return StorageDatasourceType.parse(source.entity().getType()) == StorageDatasourceType.MINIO
                    ? configs.minioPublicUrl(source.entity().getConfigJson()) : "";
        } catch (StorageException e) {
            return "";
        }
    }

    public void reload(String datasourceId) {
        reloadDatasource(datasourceId);
    }

    public synchronized void reloadDatasource(String datasourceId) {
        initialize();
        var rows = new LinkedHashMap<>(snapshot);
        Map<String, Backend> occupied = new HashMap<>(activeBackends);
        occupied.remove(datasourceId);
        datasources.findById(datasourceId).ifPresentOrElse(row -> rows.put(datasourceId, load(row, occupied, true)),
                () -> rows.remove(datasourceId));
        publish(rows, occupied);
    }

    public synchronized void evictDatasource(String datasourceId) {
        initialize();
        var rows = new LinkedHashMap<>(snapshot);
        Map<String, Backend> occupied = new HashMap<>(activeBackends);
        rows.remove(datasourceId);
        occupied.remove(datasourceId);
        if (!datasources.existsById(datasourceId)) {
            encryptedRoots.remove(datasourceId);
        }
        publish(rows, occupied);
    }

    public synchronized void reloadAll() {
        loadAll(snapshot == null);
    }

    public List<String> scanPhysicalNames(String datasourceId) {
        return scanPhysicalNames(datasourceId, false);
    }

    public List<String> scanPhysicalNames(String datasourceId, boolean includeImported) {
        ObjectStorageProvider provider = getProvider(datasourceId);
        Set<String> registered = includeImported ? Set.of() : zones.findAll().stream()
                .filter(zone -> datasourceId.equals(zone.getDatasourceId()))
                .map(StorageZoneEntity::getPhysicalName).collect(Collectors.toSet());
        try {
            return provider.listBuckets().stream().map(StorageBucketInfo::name)
                    .filter(Predicate.not(registered::contains)).distinct().sorted().toList();
        } catch (RuntimeException e) {
            log.warn("扫描存储数据源 {} 失败（{}）", datasourceId, e.getClass().getSimpleName());
            throw new StorageException("无法扫描存储数据源的物理名称：" + datasourceId);
        }
    }

    public synchronized boolean canUseAsDefault(StorageDatasourceEntity row) {
        initialize();
        var existing = snapshot.get(row.getId());
        try {
            if (existing != null && existing.provider() != null
                    && Objects.equals(existing.entity().getConfigJson(), row.getConfigJson())
                    && existing.entity().isReadOnly() == row.isReadOnly()) {
                return existing.provider().healthCheck().healthy();
            }
            StorageDatasourceType type = StorageDatasourceType.parse(row.getType());
            Backend proposed = backend(row, type);
            Map<String, Backend> otherBackends = new HashMap<>(activeBackends);
            otherBackends.remove(row.getId());
            if (proposed.root() == null ? otherBackends.containsValue(proposed)
                    : conflictingRoot(row, type, proposed.root(), otherBackends.values(),
                            DEFAULT_DATASOURCE_ID.equals(row.getId()) && configs.isLegacySpring(row.getConfigJson())) != null) {
                return false;
            }
            return testConnection(row).healthy();
        } catch (RuntimeException e) {
            log.debug("检查默认数据源 {} 失败（{}）", row.getId(), e.getClass().getSimpleName());
            return false;
        }
    }

    /** On the next read, retry publishing if a database failure prevented the post-commit reload. */
    public synchronized void invalidateSnapshot() {
        reloadRequired = true;
    }

    public boolean sameBackend(StorageDatasourceType type, String previous, String next) {
        try {
            return backend(type, previous).equals(backend(type, next));
        } catch (StorageException | IllegalArgumentException e) {
            return false;
        }
    }

    public StorageHealth testConnection(StorageDatasourceEntity source) {
        return testConnection(StorageDatasourceType.parse(source.getType()), source.getConfigJson(), source.isReadOnly());
    }

    /** 不更新缓存或数据库；只探测候选配置，不通过构造本地 provider 创建永久目录。 */
    public StorageHealth testConnection(StorageDatasourceType type, String json, boolean readOnly) {
        try {
            return testConnection(type, configs.resolveForProbe(type, json), readOnly);
        } catch (StorageException e) {
            return failedProbe(type, e);
        }
    }

    public StorageHealth testConnection(StorageDatasourceType type, StorageDatasourceConfig settings,
                                        boolean readOnly) {
        try {
            if (settings instanceof StorageDatasourceConfig.Minio minio && type == StorageDatasourceType.MINIO) {
                OkHttpClient temporary = new OkHttpClient();
                try {
                    createMinio(minio, temporary).listBuckets();
                    return new StorageHealth("minio", true, false, "OK", null, null);
                } finally {
                    closeHttp(temporary);
                }
            }
            if (settings instanceof StorageDatasourceConfig.RemoteAgent remote
                    && type == StorageDatasourceType.REMOTE_AGENT) {
                try (var provider = new RemoteAgentStorageProvider(remote, readOnly)) {
                    StorageHealth health = provider.healthCheck();
                    return new StorageHealth(health.providerType(), health.healthy(), health.encryptionEnabled(),
                            health.healthy() ? "OK" : CONNECTION_FAILED, health.usableSpaceBytes(),
                            health.totalSpaceBytes(), health.stagingFileCount(), health.stagingTotalBytes());
                }
            }
            if (settings instanceof StorageDatasourceConfig.Fs fs && type == StorageDatasourceType.FS) {
                return probeDisk("fs", fs.rootDir(), readOnly, fs.minFreeSpaceBytes(), false);
            }
            if (settings instanceof StorageDatasourceConfig.LocalEncrypted encrypted
                    && type == StorageDatasourceType.LOCAL_ENCRYPTED) {
                var local = encrypted.properties();
                new MasterKeyRing(local.getEncryption());
                return probeDisk("local", Path.of(local.getRootDir()), readOnly, local.getMinFreeSpaceBytes(),
                        local.getEncryption().isEnabled());
            }
            throw new StorageException("数据源类型与连接配置不匹配");
        } catch (IOException | RuntimeException e) {
            return failedProbe(type, e);
        }
    }

    private static StorageHealth failedProbe(StorageDatasourceType type, Exception error) {
        log.debug("测试存储数据源类型 {} 失败（{}）", type, error.getClass().getSimpleName());
        return new StorageHealth(providerType(type), false, false, CONNECTION_FAILED, null, null);
    }

    private void loadAll(boolean allowBootstrap) {
        List<StorageDatasourceEntity> rows = datasources.findAll();
        Map<String, Backend> occupied = new HashMap<>();
        if ((rows.isEmpty() && allowBootstrap) || (rows.size() == 1 && failedBootstrap(rows.get(0)))) {
            ManagedDatasource source = bootstrap(occupied);
            publish(Map.of(DEFAULT_DATASOURCE_ID, source), occupied);
            return;
        }
        Map<String, ManagedDatasource> loaded = new LinkedHashMap<>();
        rows.stream().sorted(Comparator.comparingInt(this::loadPriority).thenComparing(StorageDatasourceEntity::getId))
                .forEach(row -> loaded.put(row.getId(), load(row, occupied, true)));
        publish(loaded, occupied);
    }

    private int loadPriority(StorageDatasourceEntity row) {
        Backend current = activeBackends.get(row.getId());
        if (row.isEnabled() && current != null) {
            try {
                if (current.equals(backend(row, StorageDatasourceType.parse(row.getType())))) {
                    return 0;
                }
            } catch (RuntimeException ignored) {
                // 坏配置不能保留优先级，仍由 load 记录正常诊断。
            }
        }
        return row.isDefaultSource() || DEFAULT_DATASOURCE_ID.equals(row.getId()) ? 1 : 2;
    }

    private void publish(Map<String, ManagedDatasource> rows, Map<String, Backend> occupied) {
        Map<String, ManagedDatasource> ordered = new LinkedHashMap<>();
        rows.values().stream().sorted(Comparator.comparing(source -> source.entity().getId()))
                .forEach(source -> ordered.put(source.entity().getId(), source));
        Map<String, ManagedDatasource> previous = snapshot;
        activeBackends = Map.copyOf(occupied);
        snapshot = Collections.unmodifiableMap(ordered);
        reloadRequired = false;
        if (previous != null) {
            previous.forEach((id, source) -> {
                ManagedDatasource replacement = ordered.get(id);
                if ((replacement == null || replacement.provider() != source.provider())
                        && source.provider() instanceof RemoteAgentStorageProvider remote) {
                    remote.close();
                }
            });
        }
    }

    private boolean failedBootstrap(StorageDatasourceEntity row) {
        return DEFAULT_DATASOURCE_ID.equals(row.getId()) && row.isEnabled()
                && configs.isFailedLegacyConfig(row.getConfigJson());
    }

    private ManagedDatasource bootstrap(Map<String, Backend> occupied) {
        StorageDatasourceType type = legacyType();
        StorageDatasourceEntity row = new StorageDatasourceEntity();
        long now = System.currentTimeMillis();
        row.setId(DEFAULT_DATASOURCE_ID);
        row.setName(DEFAULT_DATASOURCE_ID);
        row.setType(type.name());
        row.setEnabled(true);
        row.setDefaultSource(true);
        row.setCreateTime(now);
        row.setUpdateTime(now);
        try {
            ObjectNode original = switch (type) {
                case FS -> legacyFsConfig();
                case MINIO -> legacyMinioConfig();
                case LOCAL_ENCRYPTED -> legacyLocalConfig();
                case REMOTE_AGENT -> throw new StorageException("远程 Agent 必须显式登记为数据源");
            };
            row.setConfigJson(configs.legacyConfig(type, original));
        } catch (RuntimeException e) {
            row.setConfigJson("{\"_bootstrapFailed\":true}");
            datasources.save(row);
            return unavailable(row, "存储数据源不可用：无法保护或解析传统配置", e);
        }
        ManagedDatasource loaded = load(row, occupied, false);
        List<StorageZoneEntity> imported = List.of();
        if (loaded.provider() != null) {
            List<StorageBucketInfo> physical = null;
            try {
                physical = loaded.provider().listBuckets();
            } catch (RuntimeException e) {
                occupied.remove(row.getId());
                if (type == StorageDatasourceType.MINIO) {
                    row.setConfigJson(configs.markLegacyImportPending(row.getConfigJson(), true));
                }
                loaded = unavailable(row, "存储数据源不可用：无法读取传统存储的物理名称", e);
            }
            if (physical != null) {
                imported = missingLegacyZones(physical, now);
            }
        } else if (type == StorageDatasourceType.MINIO) {
            row.setConfigJson(configs.markLegacyImportPending(row.getConfigJson(), true));
            loaded = new ManagedDatasource(copy(row), null, loaded.lastError());
        }
        List<StorageZoneEntity> rows = imported;
        PlatformTransactionManager tx = transactionManager.getIfAvailable();
        if (tx == null) {
            persistBootstrap(row, rows);
        } else {
            new TransactionTemplate(tx).executeWithoutResult(status -> persistBootstrap(row, rows));
        }
        return loaded;
    }

    private List<StorageZoneEntity> missingLegacyZones(List<StorageBucketInfo> physical, long now) {
        List<StorageZoneEntity> registered = zones.findAll();
        Set<String> knownIds = registered.stream().map(StorageZoneEntity::getId).collect(Collectors.toSet());
        Set<String> knownNames = registered.stream().filter(zone -> DEFAULT_DATASOURCE_ID.equals(zone.getDatasourceId()))
                .flatMap(zone -> Stream.of(zone.getName(), zone.getPhysicalName()))
                .collect(Collectors.toSet());
        return physical.stream().map(StorageBucketInfo::name).filter(name -> !knownNames.contains(name))
                .filter(knownIds::add).map(name -> importedZone(name, now)).toList();
    }

    private void retryLegacyImport(StorageDatasourceEntity row, List<StorageBucketInfo> physical) {
        String expected = row.getConfigJson();
        String complete = configs.markLegacyImportPending(expected, false);
        try {
            PlatformTransactionManager tx = transactionManager.getIfAvailable();
            boolean imported = tx == null ? persistPendingLegacyZones(expected, complete, physical)
                    : Boolean.TRUE.equals(new TransactionTemplate(tx).execute(status ->
                            persistPendingLegacyZones(expected, complete, physical)));
            if (imported) {
                row.setConfigJson(complete);
            }
        } catch (RuntimeException e) {
            log.warn("传统 MinIO 存储区补导入失败，保留重试标记（{}）", e.getClass().getSimpleName());
        }
    }

    private boolean persistPendingLegacyZones(String expected, String complete, List<StorageBucketInfo> physical) {
        var stored = datasources.findById(DEFAULT_DATASOURCE_ID).orElse(null);
        if (stored == null || !stored.isEnabled() || !expected.equals(stored.getConfigJson())) {
            return false;
        }
        StorageDatasourceEntity updated = copy(stored);
        updated.setConfigJson(complete);
        persistBootstrap(updated, missingLegacyZones(physical, System.currentTimeMillis()));
        return true;
    }

    private void persistBootstrap(StorageDatasourceEntity row, List<StorageZoneEntity> imported) {
        datasources.save(row);
        if (!imported.isEmpty()) {
            zones.saveAll(imported);
        }
    }

    private static StorageZoneEntity importedZone(String name, long now) {
        StorageZoneEntity zone = new StorageZoneEntity();
        zone.setId(name);
        zone.setName(name);
        zone.setPhysicalName(name);
        zone.setDatasourceId(DEFAULT_DATASOURCE_ID);
        zone.setStatus("ACTIVE");
        zone.setCreateTime(now);
        zone.setUpdateTime(now);
        return zone;
    }

    private ManagedDatasource load(StorageDatasourceEntity persisted, Map<String, Backend> occupied,
                                   boolean reload) {
        StorageDatasourceEntity row = copy(persisted);
        if (!row.isEnabled()) {
            return new ManagedDatasource(row, null, DISABLED);
        }
        try {
            StorageDatasourceType type = StorageDatasourceType.parse(row.getType());
            boolean spring = DEFAULT_DATASOURCE_ID.equals(row.getId()) && configs.isLegacySpring(row.getConfigJson());
            if (type != StorageDatasourceType.LOCAL_ENCRYPTED && encryptedRoots.containsKey(row.getId())) {
                return unavailable(row, UNAVAILABLE + "：不可通过热加载更换本地加密数据源的类型", null);
            }
            Backend backend = backend(row, type);
            Path root = backend.root();
            if (root != null) {
                String conflict = conflictingRoot(row, type, root, occupied.values(), spring);
                if (conflict != null) {
                    return unavailable(row, UNAVAILABLE + "：" + conflict, null);
                }
                Path configuredRoot = configs.root(type, row.getConfigJson());
                if (!Files.isDirectory(configuredRoot) && (reload || row.isReadOnly() || !spring)) {
                    return unavailable(row, UNAVAILABLE + "：本地存储根目录不存在或未挂载", null);
                }
            } else if (occupied.containsValue(backend)) {
                return unavailable(row, UNAVAILABLE + (type == StorageDatasourceType.REMOTE_AGENT
                        ? "：远程 Agent 端点重复" : "：MinIO 端点重复"), null);
            }
            var settings = configs.resolve(type, row.getConfigJson());
            ObjectStorageProvider provider = spring && !row.isReadOnly() ? getLegacyProvider(type, settings) : null;
            if (provider == null) {
                if (settings instanceof StorageDatasourceConfig.Fs fs) {
                    provider = new RawFsStorageProvider(fs.rootDir(), row.isReadOnly(), fs.minFreeSpaceBytes(),
                            fs.trashRetentionDays(), RawFsSecurityActor::currentUsername);
                } else if (settings instanceof StorageDatasourceConfig.Minio minio) {
                    provider = createMinio(minio, managedHttp);
                } else if (settings instanceof StorageDatasourceConfig.RemoteAgent remote) {
                    provider = new RemoteAgentStorageProvider(remote, row.isReadOnly());
                } else {
                    var properties = ((StorageDatasourceConfig.LocalEncrypted) settings).properties();
                    var keyRing = new MasterKeyRing(properties.getEncryption());
                    if (spring) {
                        String defaultBucket = legacy.resolveDefaultBucket(
                                environment.getProperty("minio.default-bucket", "file-manager"));
                        provider = new LocalEncryptedStorageProvider(properties, defaultBucket, keyRing,
                                new ChunkedAesGcmCipher(), buckets.getObject(), objects.getObject(),
                                transactionManager.getObject(), configs.mapper(), row.isReadOnly());
                    } else {
                        provider = new LocalEncryptedStorageProvider(properties, keyRing, new ChunkedAesGcmCipher(),
                                buckets.getObject(), objects.getObject(), transactionManager.getObject(),
                                configs.mapper(), row.getId(), row.isReadOnly());
                    }
                }
            }
            if (type == StorageDatasourceType.MINIO) {
                if (reload) {
                    List<StorageBucketInfo> physical = provider.listBuckets();
                    if (spring && configs.legacyImportPending(row.getConfigJson())) {
                        retryLegacyImport(row, physical);
                    }
                }
            } else if (type != StorageDatasourceType.REMOTE_AGENT) {
                if (type == StorageDatasourceType.LOCAL_ENCRYPTED) {
                    encryptedRoots.put(row.getId(), new PinnedRoot(root, spring));
                }
                if (!provider.healthCheck().healthy()) {
                    return unavailable(row, UNAVAILABLE + "：文件系统健康检查未通过", null);
                }
            }
            occupied.put(row.getId(), backend);
            return new ManagedDatasource(row, provider, null);
        } catch (RuntimeException e) {
            return unavailable(row, UNAVAILABLE, e);
        }
    }

    private Backend backend(StorageDatasourceEntity row, StorageDatasourceType type) {
        return backend(type, row.getConfigJson());
    }

    private Backend backend(StorageDatasourceType type, String json) {
        return switch (type) {
            case MINIO -> new Backend(null, HttpUrl.get(configs.minioEndpoint(json)));
            case REMOTE_AGENT -> new Backend(null, HttpUrl.get(configs.remoteEndpoint(json)));
            case FS, LOCAL_ENCRYPTED -> new Backend(canonicalRoot(configs.root(type, json)), null);
        };
    }

    private ObjectStorageProvider getLegacyProvider(StorageDatasourceType type, StorageDatasourceConfig current) {
        if (legacyType() != type) {
            return null;
        }
        if (type == StorageDatasourceType.MINIO && legacySettings(type, legacyMinioConfig()) instanceof
                StorageDatasourceConfig.Minio minio && minio.equals(current)) {
            return legacyMinio.getIfAvailable();
        }
        if (type == StorageDatasourceType.LOCAL_ENCRYPTED
                && legacySettings(type, legacyLocalConfig()) instanceof StorageDatasourceConfig.LocalEncrypted configured
                && sameLocalConfig(configured.properties(), ((StorageDatasourceConfig.LocalEncrypted) current).properties())) {
            return legacyLocal.getIfAvailable();
        }
        return null;
    }

    private StorageDatasourceConfig legacySettings(StorageDatasourceType type, ObjectNode raw) {
        try {
            return configs.resolveForProbe(type, raw.toString());
        } catch (StorageException e) {
            return null;
        }
    }

    private static boolean sameLocalConfig(StorageProperties.Local first, StorageProperties.Local second) {
        var firstKey = first.getEncryption();
        var secondKey = second.getEncryption();
        return canonicalRoot(Path.of(first.getRootDir())).equals(canonicalRoot(Path.of(second.getRootDir())))
                && first.getMinFreeSpaceBytes() == second.getMinFreeSpaceBytes()
                && first.getTrashRetentionDays() == second.getTrashRetentionDays()
                && first.getChunkSizeBytes() == second.getChunkSizeBytes()
                && firstKey.isEnabled() == secondKey.isEnabled()
                && firstKey.getActiveKeyId().equals(secondKey.getActiveKeyId())
                && Objects.equals(firstKey.getMasterKey(), secondKey.getMasterKey())
                && firstKey.getKeyRing().equals(secondKey.getKeyRing());
    }

    private String conflictingRoot(StorageDatasourceEntity row, StorageDatasourceType type, Path root,
                                   Collection<Backend> occupied, boolean spring) {
        for (var pinned : encryptedRoots.entrySet()) {
            if (row.getId().equals(pinned.getKey())) {
                if (!root.equals(pinned.getValue().path())) {
                    return "不可通过热加载更换本地加密数据源的根目录";
                }
                if (spring != pinned.getValue().legacy()) {
                    return "不可通过热加载更换本地加密数据源的元数据范围";
                }
            } else if (overlaps(root, pinned.getValue().path())) {
                return "本地加密根目录与其他数据源重叠";
            }
        }
        if (isLegacyLocal() && !(spring && type == StorageDatasourceType.LOCAL_ENCRYPTED)
                && overlaps(root, canonicalRoot(Path.of(legacyRoot())))) {
            return "本地数据源与传统加密根目录重叠";
        }
        return occupied.stream().map(Backend::root).filter(Objects::nonNull).anyMatch(other -> overlaps(root, other))
                ? "本地存储根目录与其他数据源重叠" : null;
    }

    private static boolean overlaps(Path first, Path second) {
        return first.startsWith(second) || second.startsWith(first);
    }

    private static Path canonicalRoot(Path configured) {
        Path root = configured.toAbsolutePath().normalize();
        Path ancestor = nearestExisting(root);
        try {
            return ancestor.toRealPath().resolve(ancestor.relativize(root)).normalize();
        } catch (IOException e) {
            throw new StorageException("无法解析本地存储根目录");
        }
    }

    private static Path nearestExisting(Path root) {
        Path ancestor = root;
        while (ancestor != null && Files.notExists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            throw new StorageException("无法访问本地存储根目录");
        }
        return ancestor;
    }

    private static StorageHealth probeDisk(String provider, Path configured, boolean readOnly, long minimum,
                                           boolean encrypted) throws IOException {
        Path root = configured.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(root)) {
            return new StorageHealth(provider, false, encrypted, CONNECTION_FAILED, null, null);
        }
        FileStore store = Files.getFileStore(root);
        long usable = store.getUsableSpace();
        boolean healthy = readOnly || (Files.isWritable(root) && usable >= minimum);
        if (healthy && !readOnly) {
            Path probe = Files.createTempFile(root, ".storage-probe-", ".tmp");
            Files.delete(probe);
        }
        return new StorageHealth(provider, healthy, encrypted, healthy ? "OK" : CONNECTION_FAILED,
                usable, store.getTotalSpace());
    }

    private static MinioStorageProvider createMinio(StorageDatasourceConfig.Minio config, OkHttpClient base) {
        OkHttpClient timed = base.newBuilder()
                .connectTimeout(config.connectTimeoutMs(), TimeUnit.MILLISECONDS)
                .writeTimeout(config.writeTimeoutMs(), TimeUnit.MILLISECONDS)
                .readTimeout(config.readTimeoutMs(), TimeUnit.MILLISECONDS).build();
        MinioClient client = MinioClient.builder().endpoint(config.endpoint()).httpClient(timed)
                .credentials(config.accessKey(), config.secretKey()).build();
        return new MinioStorageProvider(client, new MinioMultipartClient(client, config.endpoint(),
                config.accessKey(), config.secretKey(), timed));
    }

    @PreDestroy
    void shutdown() {
        Map<String, ManagedDatasource> current = snapshot;
        if (current != null) {
            current.values().forEach(source -> {
                if (source.provider() instanceof RemoteAgentStorageProvider remote) {
                    remote.close();
                }
            });
        }
        closeHttp(managedHttp);
    }

    private static void closeHttp(OkHttpClient client) {
        client.dispatcher().cancelAll();
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
    }

    private StorageDatasourceType legacyType() {
        String type = legacy.getType();
        if (type != null && type.trim().equalsIgnoreCase("fs")) {
            return StorageDatasourceType.FS;
        }
        return isLegacyLocal() ? StorageDatasourceType.LOCAL_ENCRYPTED : StorageDatasourceType.MINIO;
    }

    private boolean isLegacyLocal() {
        return legacy.getType() != null && "local".equalsIgnoreCase(legacy.getType().trim());
    }

    private ObjectNode legacyFsConfig() {
        return configs.mapper().createObjectNode()
                .put("rootDir", environment.getProperty("storage.fs.root-dir", legacyRoot()))
                .put("minFreeSpaceBytes", environment.getProperty("storage.fs.min-free-space-bytes", Long.class,
                        legacy.getLocal().getMinFreeSpaceBytes()))
                .put("trashRetentionDays", environment.getProperty("storage.fs.trash-retention-days", Integer.class,
                        legacy.getLocal().getTrashRetentionDays()));
    }

    private String legacyRoot() {
        String root = legacy.getLocal().getRootDir();
        return root == null || root.isBlank() ? new StorageProperties.Local().getRootDir() : root;
    }

    private ObjectNode legacyLocalConfig() {
        var local = legacy.getLocal();
        var encryption = local.getEncryption();
        ObjectNode config = configs.mapper().createObjectNode().put("rootDir", legacyRoot())
                .put("minFreeSpaceBytes", local.getMinFreeSpaceBytes()).put("trashRetentionDays", local.getTrashRetentionDays())
                .put("chunkSizeBytes", local.getChunkSizeBytes()).put("encryptionEnabled", encryption.isEnabled())
                .put("activeKeyId", encryption.getActiveKeyId());
        if (encryption.getMasterKey() != null && !encryption.getMasterKey().isBlank()) {
            config.put("masterKey", encryption.getMasterKey());
        } else if (encryption.getMasterKeyFile() != null && !encryption.getMasterKeyFile().isBlank()) {
            config.put("masterKeyFile", encryption.getMasterKeyFile());
        }
        ObjectNode keys = config.putObject("keys");
        encryption.getKeyRing().forEach(keys::put);
        return config;
    }

    private ObjectNode legacyMinioConfig() {
        return configs.mapper().createObjectNode()
                .put("endpoint", environment.getProperty("minio.endpoint"))
                .put("accessKey", environment.getProperty("minio.access-key"))
                .put("secretKey", environment.getProperty("minio.secret-key"))
                .put("publicUrl", environment.getProperty("minio.public-url", ""))
                .put("connectTimeoutMs", environment.getProperty("minio.http.connect-timeout-ms", Long.class, 30_000L))
                .put("writeTimeoutMs", environment.getProperty("minio.http.write-timeout-ms", Long.class, 300_000L))
                .put("readTimeoutMs", environment.getProperty("minio.http.read-timeout-ms", Long.class, 300_000L));
    }

    private static String providerType(StorageDatasourceType type) {
        return switch (type) {
            case FS -> "fs";
            case MINIO -> "minio";
            case LOCAL_ENCRYPTED -> "local";
            case REMOTE_AGENT -> "remote-agent";
        };
    }

    private static ManagedDatasource unavailable(StorageDatasourceEntity row, String message, RuntimeException e) {
        if (e == null) {
            log.warn("存储数据源 {} 未上线：{}", row.getId(), message);
        } else {
            log.warn("存储数据源 {} 未上线：{}（{}）", row.getId(), message, e.getClass().getSimpleName());
        }
        return new ManagedDatasource(row, null, message);
    }

    private static StorageDatasourceEntity copy(StorageDatasourceEntity source) {
        StorageDatasourceEntity copy = new StorageDatasourceEntity();
        copy.setId(source.getId());
        copy.setName(source.getName());
        copy.setType(source.getType());
        copy.setConfigJson(source.getConfigJson());
        copy.setReadOnly(source.isReadOnly());
        copy.setEnabled(source.isEnabled());
        copy.setDefaultSource(source.isDefaultSource());
        copy.setDescription(source.getDescription());
        copy.setCreateTime(source.getCreateTime());
        copy.setUpdateTime(source.getUpdateTime());
        return copy;
    }

    private record Backend(Path root, HttpUrl endpoint) {
    }

    private record PinnedRoot(Path path, boolean legacy) {
    }

    public record ManagedDatasource(StorageDatasourceEntity entity, ObjectStorageProvider provider, String lastError) {
    }
}
