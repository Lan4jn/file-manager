package com.lan4jn.file.storage.replication;

import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.StorageRequestException;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Routes read-only operations; physical writes must never use this class. */
@Component
@ConditionalOnProperty(prefix = "storage.routing", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ReplicationReadRouter {
    private static final Logger LOG = LogManager.getLogger(ReplicationReadRouter.class);
    private static final Set<Operation> REMOVALS = Set.of(Operation.DELETE, Operation.RENAME, Operation.MOVE);
    private static final Set<Status> UNFINISHED = Set.of(Status.PENDING, Status.RUNNING, Status.FAILED, Status.DEAD);

    private final StorageReplicationProperties properties;
    private final DynamicStorageRegistry registry;
    private final StorageZoneReplicaRepository replicas;
    private final StorageReplicationTaskRepository tasks;
    private final PrimaryCircuitBreaker breaker;
    private final StorageZoneRepository zones;

    public ReplicationReadRouter(StorageReplicationProperties properties, DynamicStorageRegistry registry,
                                 StorageZoneReplicaRepository replicas, StorageReplicationTaskRepository tasks,
                                 PrimaryCircuitBreaker breaker) {
        this(properties, registry, replicas, tasks, breaker, null);
    }

    @Autowired
    public ReplicationReadRouter(StorageReplicationProperties properties, DynamicStorageRegistry registry,
                                 StorageZoneReplicaRepository replicas, StorageReplicationTaskRepository tasks,
                                 PrimaryCircuitBreaker breaker, StorageZoneRepository zones) {
        this.properties = properties;
        this.registry = registry;
        this.replicas = replicas;
        this.tasks = tasks;
        this.breaker = breaker;
        this.zones = zones;
    }

    public <T> T read(StorageZoneEntity zone, String key, BiFunction<ObjectStorageProvider, String, T> reader) {
        return route(zone, key, reader, ignored -> true, () -> {
            throw new StorageObjectNotFoundException("对象不存在: " + key);
        });
    }

    public boolean readExists(StorageZoneEntity zone, String key) {
        try {
            return route(zone, key, (provider, physical) -> provider.objectExists(physical, key), Boolean.TRUE::equals,
                    () -> false);
        } catch (StorageObjectNotFoundException e) {
            return false;
        }
    }

    public List<StorageObjectSummary> readList(StorageZoneEntity zone, String prefix, boolean recursive) {
        try {
            return primary(zone, (provider, physical) -> provider.listObjects(physical, prefix, recursive));
        } catch (RuntimeException failure) {
            if (!properties.isEnabled() || !PrimaryCircuitBreaker.isInfrastructureFailure(failure)) {
                throw failure;
            }
            Set<String> removals = removals(zone.getId());
            List<StorageObjectSummary> result = fromReplicas(zone, failure,
                    (provider, physical) -> provider.listObjects(physical, prefix, recursive), ignored -> true);
            // The replica may have listed the old object just before its queued deletion completed.
            removals.addAll(removals(zone.getId()));
            return result.stream().filter(item -> !hidden(item.objectName(), removals)).toList();
        }
    }

    private <T> T route(StorageZoneEntity zone, String key, BiFunction<ObjectStorageProvider, String, T> reader,
                        Predicate<T> found, Supplier<T> absent) {
        try {
            return primary(zone, reader);
        } catch (RuntimeException failure) {
            if (!properties.isEnabled() || !PrimaryCircuitBreaker.isInfrastructureFailure(failure)) {
                throw failure;
            }
            Set<String> candidates = removalCandidates(key);
            if (!candidates.isEmpty() && tasks.existsByZoneIdAndObjectKeyInAndOperationInAndStatusIn(
                    zone.getId(), candidates, REMOVALS, UNFINISHED)) {
                return absent.get();
            }
            return fromReplicas(zone, failure, reader, found);
        }
    }

    private <T> T primary(StorageZoneEntity zone, BiFunction<ObjectStorageProvider, String, T> reader) {
        String datasourceId = zone.getDatasourceId();
        if (!properties.isEnabled()) {
            return reader.apply(registry.getProvider(datasourceId), zone.getPhysicalName());
        }
        return breaker.call(datasourceId, () -> reader.apply(registry.getProvider(datasourceId), zone.getPhysicalName()));
    }

    private <T> T fromReplicas(StorageZoneEntity zone, RuntimeException primaryFailure,
                               BiFunction<ObjectStorageProvider, String, T> reader, Predicate<T> found) {
        boolean returnedAbsent = false;
        T absent = null;
        StorageObjectNotFoundException notFound = null;
        for (StorageZoneReplicaEntity replica : replicas.findByZoneIdAndEnabledTrueOrderByPriorityAscIdAsc(zone.getId())) {
            String datasourceId = replica.getReplicaDatasourceId();
            if (datasourceId.equals(zone.getDatasourceId())) {
                continue;
            }
            try {
                T result = breaker.call(datasourceId,
                        () -> reader.apply(replicaProvider(replica), replica.getReplicaPhysicalName()));
                if (found.test(result)) {
                    return result;
                }
                returnedAbsent = true;
                absent = result;
            } catch (StorageObjectNotFoundException miss) {
                notFound = miss;
            } catch (StorageRequestException | IllegalArgumentException | UnsupportedOperationException ignored) {
                // A replica may have a different key syntax or a shorter object version.
            } catch (RuntimeException failure) {
                if (failure instanceof StorageException storage && storage.isRequestRejected()) {
                    continue;
                }
                if (!PrimaryCircuitBreaker.isInfrastructureFailure(failure)) {
                    throw failure;
                }
                LOG.debug("文件区 {} 的备数据源 {} 暂不可读（{}）", zone.getId(), datasourceId,
                        failure.getClass().getSimpleName());
            }
        }
        if (returnedAbsent) {
            return absent;
        }
        if (notFound != null) {
            throw notFound;
        }
        throw primaryFailure;
    }

    private ObjectStorageProvider replicaProvider(StorageZoneReplicaEntity replica) {
        String datasourceId = replica.getReplicaDatasourceId();
        if (zones != null) {
            var managed = registry.getManagedDatasource(datasourceId);
            if (zones.findAllByDatasourceId(datasourceId).stream().anyMatch(zone ->
                    StorageReplicationService.samePhysicalName(managed.entity(), zone.getPhysicalName(),
                            replica.getReplicaPhysicalName()))) {
                throw new StorageRequestException("副本物理区同时登记为主文件区");
            }
        }
        return registry.getProvider(datasourceId);
    }

    private Set<String> removals(String zoneId) {
        return tasks.findByZoneIdAndOperationInAndStatusIn(zoneId, REMOVALS, UNFINISHED).stream()
                .map(StorageReplicationTaskEntity::getObjectKey).collect(Collectors.toCollection(HashSet::new));
    }

    private static boolean hidden(String key, Set<String> removals) {
        return !removals.isEmpty() && removalCandidates(key).stream().anyMatch(removals::contains);
    }

    private static Set<String> removalCandidates(String key) {
        if (key == null || key.isEmpty()) {
            return Set.of();
        }
        Set<String> candidates = new HashSet<>();
        candidates.add(key);
        candidates.add(key.endsWith("/") ? key.substring(0, key.length() - 1) : key + "/");
        for (int i = key.indexOf('/'); i >= 0; i = key.indexOf('/', i + 1)) {
            candidates.add(key.substring(0, i + 1));
        }
        return candidates;
    }
}
