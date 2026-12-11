package com.lan4jn.file.storage.routing;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreConflict;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import com.lan4jn.file.storage.TrashSummary;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry.ManagedDatasource;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** Aggregates independent trash namespaces without turning physical bucket names into public zone IDs. */
final class ZoneRoutingTrash {
    private static final Logger log = LoggerFactory.getLogger(ZoneRoutingTrash.class);
    private static final String ID_PREFIX = "zone1";
    private static final Comparator<TrashEntry> NEWEST_FIRST = Comparator.comparingLong(TrashEntry::deletedAt)
            .thenComparing(TrashEntry::id).reversed();

    private final ZoneRoutingStorageProvider routing;

    ZoneRoutingTrash(ZoneRoutingStorageProvider routing) {
        this.routing = routing;
    }

    boolean hasProvider() {
        return routing.managedDatasources().stream().anyMatch(ZoneRoutingTrash::supportsTrash);
    }

    int retentionDays() {
        return routing.managedDatasources().stream().filter(ZoneRoutingTrash::supportsTrash)
                .mapToInt(source -> ((TrashCapableProvider) source.provider()).trashRetentionDays()).max().orElse(0);
    }

    List<TrashEntry> list(String zoneId) {
        return list(zoneId, ignored -> true).stream().sorted(NEWEST_FIRST).toList();
    }

    private List<TrashEntry> list(String zoneId, Predicate<String> visible) {
        if (zoneId != null) {
            if (!visible.test(zoneId)) {
                return List.of();
            }
            try {
                return list(routing.resolve(zoneId));
            } catch (RuntimeException e) {
                warnSkipped(zoneId, e);
                return List.of();
            }
        }
        List<TrashEntry> result = new ArrayList<>();
        for (StorageZoneEntity zone : routing.activeZones()) {
            if (visible.test(zone.getId())) {
                try {
                    result.addAll(list(routing.registeredRoute(zone)));
                } catch (RuntimeException e) {
                    warnSkipped(zone.getId(), e);
                }
            }
        }
        return result;
    }

    private List<TrashEntry> list(Route route) {
        if (!route.hasTrash()) {
            return List.of();
        }
        return physicalEntries(route).stream().map(entry -> new TrashEntry(idFor(route, entry.id()).encode(),
                route.zoneId(), entry.originalKey(), entry.folder(), entry.size(), entry.storedSize(),
                entry.deletedBy(), entry.deletedAt(), entry.expireAt())).toList();
    }

    TrashSummary summarize(Predicate<String> visible) {
        List<TrashEntry> entries = list(null, visible);
        return new TrashSummary(entries.size(), entries.stream().mapToLong(TrashEntry::size).sum(),
                entries.stream().mapToLong(TrashEntry::storedSize).sum());
    }

    PageResult<TrashItemDTO> page(String zoneId, Predicate<String> visible, String keyword, int page, int pageSize) {
        String search = keyword == null ? null : keyword.toLowerCase(Locale.ROOT);
        List<TrashEntry> entries = list(zoneId, visible).stream()
                .filter(item -> search == null || item.originalKey().toLowerCase(Locale.ROOT).contains(search))
                .sorted(NEWEST_FIRST).toList();
        int from = (int) Math.min((long) (page - 1) * pageSize, entries.size());
        int to = (int) Math.min((long) from + pageSize, entries.size());
        return new PageResult<>(entries.subList(from, to).stream().map(ZoneRoutingTrash::toDto).toList(),
                entries.size(), page, pageSize, null, to < entries.size());
    }

    TrashRestoreResult restore(String trashId, TrashRestoreStrategy strategy, String actor) {
        TrashId id = TrashId.decode(trashId);
        return routing.mutate(id.zoneId(), () -> {
            Route route = route(id);
            TrashEntry entry = physicalEntries(route).stream().filter(item -> item.id().equals(id.nativeId()))
                    .findFirst().orElseThrow(() -> new StorageObjectNotFoundException("回收站项目不存在"));
            TrashRestoreResult result = provider(route).restoreTrash(id.nativeId(), strategy, actor);
            if (result.restored()) {
                String key = result.targetKey();
                routing.record(route.zoneId(), Operation.RESTORE, entry.folder() && !key.endsWith("/") ? key + "/" : key, null);
            }
            return result;
        });
    }

    boolean purge(String trashId) {
        TrashId id = TrashId.decode(trashId);
        Route route = route(id);
        return contains(route, id.nativeId()) && provider(route).purgeTrash(id.nativeId());
    }

    TrashRestoreResponse restoreBatch(List<String> ids, TrashRestoreStrategy strategy, String actor,
                                      Consumer<String> authorizeZone) {
        List<TrashId> requested = decodeIds(ids);
        List<String> zoneIds = requested.stream().map(TrashId::zoneId).distinct().toList();
        return routing.mutate(zoneIds, () -> restoreSelected(select(requested, authorizeZone), strategy, actor));
    }

    private TrashRestoreResponse restoreSelected(Map<String, SourceBatch> groups, TrashRestoreStrategy strategy,
                                                 String actor) {
        TrashRestoreStrategy policy = strategy == null ? TrashRestoreStrategy.ASK : strategy;
        if (groups.size() > 1 && policy == TrashRestoreStrategy.ASK) {
            List<TrashRestoreConflict> occupied = new ArrayList<>();
            var iterator = groups.entrySet().iterator();
            while (iterator.hasNext()) {
                var group = iterator.next();
                try {
                    Map<String, Set<String>> requestedKeys = new HashMap<>();
                    occupied.addAll(group.getValue().selected.values().stream()
                            .filter(item -> !requestedKeys.computeIfAbsent(item.route().zoneId(), ignored -> new HashSet<>())
                                    .add(item.entry().originalKey()) || item.route().provider().objectExists(
                                            item.route().physicalName(), item.entry().originalKey()))
                            .map(item -> new TrashRestoreConflict(item.id().encode(), item.route().zoneId(),
                                    item.entry().originalKey())).toList());
                } catch (RuntimeException e) {
                    warnSource(group.getKey(), e);
                    iterator.remove();
                }
            }
            if (!occupied.isEmpty()) {
                return new TrashRestoreResponse(0, occupied, List.of());
            }
        }
        int restoredCount = 0;
        List<TrashRestoreConflict> conflicts = new ArrayList<>();
        List<String> restoredKeys = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            SourceBatch group = entry.getValue();
            TrashRestoreResponse result;
            try {
                result = group.provider.restoreTrashBatch(group.nativeIds(), policy, actor, group::authorize);
            } catch (SecurityException e) {
                throw e;
            } catch (RuntimeException e) {
                warnSource(entry.getKey(), e);
                continue;
            }
            restoredCount += result.restoredCount();
            restoredKeys.addAll(result.restoredKeys());
            for (var target : result.restoredTargets()) {
                String zoneId = group.zoneIdsByPhysicalName.get(target.bucketName());
                if (zoneId != null) {
                    routing.record(zoneId, Operation.RESTORE, target.targetKey(), null);
                }
            }
            for (TrashRestoreConflict conflict : result.conflicts()) {
                Selected selected = group.selected.get(conflict.id());
                if (selected != null && selected.route().physicalName().equals(conflict.bucketName())) {
                    conflicts.add(new TrashRestoreConflict(selected.id().encode(), selected.route().zoneId(), conflict.originalKey()));
                }
            }
            if (policy == TrashRestoreStrategy.ASK && !result.conflicts().isEmpty()) {
                break;
            }
        }
        return new TrashRestoreResponse(restoredCount, conflicts, restoredKeys);
    }

    int purgeBatch(List<String> ids, Consumer<String> authorizeZone) {
        int purged = 0;
        for (var entry : select(decodeIds(ids), authorizeZone).entrySet()) {
            SourceBatch group = entry.getValue();
            try {
                purged += group.provider.purgeTrashBatch(group.nativeIds(), group::authorize);
            } catch (SecurityException e) {
                throw e;
            } catch (RuntimeException e) {
                warnSource(entry.getKey(), e);
            }
        }
        return purged;
    }

    private static List<TrashId> decodeIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("请选择有效的回收站项目");
        }
        return new LinkedHashSet<>(ids).stream().map(TrashId::decode).toList();
    }

    private Map<String, SourceBatch> select(List<TrashId> requested, Consumer<String> authorizeZone) {
        Set<String> requestedZones = requested.stream().map(TrashId::zoneId).collect(Collectors.toSet());
        requestedZones.forEach(authorizeZone);
        Map<String, StorageZoneEntity> registered = routing.allZones().stream()
                .filter(zone -> requestedZones.contains(zone.getId()))
                .collect(Collectors.toMap(StorageZoneEntity::getId, zone -> zone));
        for (TrashId id : requested) {
            StorageZoneEntity zone = registered.get(id.zoneId());
            if (zone != null && (!"ACTIVE".equals(zone.getStatus())
                    || !id.datasourceId().equals(zone.getDatasourceId())
                    || !id.physicalName().equals(zone.getPhysicalName()))) {
                throw new StorageObjectNotFoundException("回收站项目所属的文件区已变更");
            }
        }
        Map<String, Route> routes = new HashMap<>();
        Map<String, Map<String, TrashEntry>> entries = new HashMap<>();
        Map<String, SourceBatch> groups = new LinkedHashMap<>();
        Set<String> unavailable = new HashSet<>();
        for (TrashId id : requested) {
            if (unavailable.contains(id.datasourceId())) {
                continue;
            }
            Route resolved;
            try {
                resolved = routes.computeIfAbsent(id.zoneId(), routing::resolve);
            } catch (RuntimeException e) {
                if (registered.containsKey(id.zoneId())) {
                    markUnavailable(groups, unavailable, id.datasourceId(), e);
                } else {
                    warnSkipped(id.zoneId(), e);
                }
                continue;
            }
            Route route = checkedRoute(resolved, id);
            if (!route.hasTrash()) {
                throw new UnsupportedOperationException("文件区不支持回收站: " + route.zoneId());
            }
            TrashEntry entry;
            try {
                entry = entries.computeIfAbsent(route.zoneId(), ignored -> physicalEntries(route).stream()
                        .collect(Collectors.toMap(TrashEntry::id, item -> item))).get(id.nativeId());
            } catch (RuntimeException e) {
                markUnavailable(groups, unavailable, id.datasourceId(), e);
                continue;
            }
            if (entry == null) {
                throw new StorageObjectNotFoundException("一个或多个回收站项目不存在");
            }
            SourceBatch group = groups.computeIfAbsent(route.datasourceId(), ignored -> new SourceBatch(provider(route)));
            group.selected.put(id.nativeId(), new Selected(id, route, entry));
            group.zoneIdsByPhysicalName.put(route.physicalName(), route.zoneId());
        }
        return groups;
    }

    private static void markUnavailable(Map<String, SourceBatch> groups, Set<String> unavailable,
                                        String datasourceId, RuntimeException failure) {
        groups.remove(datasourceId);
        unavailable.add(datasourceId);
        warnSource(datasourceId, failure);
    }

    private static void warnSource(String datasourceId, RuntimeException failure) {
        log.warn("跳过回收站不可用的数据源 {}（{}）", datasourceId, failure.getClass().getSimpleName());
    }

    long empty(String zoneId) {
        Route route = routing.resolve(zoneId).writable();
        return provider(route).emptyTrash(route.physicalName());
    }

    int emptyZones(String zoneId, Predicate<String> authorizedZone) {
        if (zoneId != null) {
            return authorizedZone.test(zoneId) ? Math.toIntExact(empty(zoneId)) : 0;
        }
        long count = 0;
        for (StorageZoneEntity zone : routing.activeZones()) {
            if (!authorizedZone.test(zone.getId())) {
                continue;
            }
            try {
                Route route = routing.registeredRoute(zone);
                if (!route.readOnly() && route.hasTrash()) {
                    count += provider(route).emptyTrash(route.physicalName());
                }
            } catch (RuntimeException e) {
                warnSkipped(zone.getId(), e);
            }
        }
        return Math.toIntExact(count);
    }

    void collect(Instant now, Predicate<String> activeUpload) {
        // Backends collect at datasource scope. A protected zone must not be purged as a side effect.
        Set<String> protectedSources = routing.allZones().stream()
                .filter(zone -> zone.isReadOnly() || !"ACTIVE".equals(zone.getStatus()))
                .map(StorageZoneEntity::getDatasourceId).collect(Collectors.toSet());
        for (ManagedDatasource source : routing.managedDatasources()) {
            String id = source.entity().getId();
            if (source.entity().isReadOnly() || protectedSources.contains(id)) {
                continue;
            }
            try {
                if (supportsTrash(source)) {
                    ((TrashCapableProvider) source.provider()).collectGarbage(now, activeUpload);
                }
            } catch (RuntimeException e) {
                log.warn("清理数据源 {} 的回收站失败（{}）", id, e.getClass().getSimpleName());
            }
        }
    }

    private Route route(TrashId id) {
        return checkedRoute(routing.resolve(id.zoneId()), id);
    }

    private static Route checkedRoute(Route route, TrashId id) {
        if (!route.datasourceId().equals(id.datasourceId()) || !route.physicalName().equals(id.physicalName())) {
            throw new StorageObjectNotFoundException("回收站项目所属的文件区已变更");
        }
        return route.writable();
    }

    private static boolean contains(Route route, String nativeId) {
        return physicalEntries(route).stream().anyMatch(entry -> entry.id().equals(nativeId));
    }

    private static List<TrashEntry> physicalEntries(Route route) {
        return provider(route).listTrash(route.physicalName()).stream()
                .filter(entry -> route.physicalName().equals(entry.zoneName())).toList();
    }

    private static TrashCapableProvider provider(Route route) {
        if (!route.hasTrash()) {
            throw new UnsupportedOperationException("文件区不支持回收站: " + route.zoneId());
        }
        return (TrashCapableProvider) route.provider();
    }

    private static boolean supportsTrash(ManagedDatasource source) {
        return source.entity().isEnabled() && source.provider() instanceof TrashCapableProvider provider
                && provider.supportsTrash();
    }

    private static TrashId idFor(Route route, String nativeId) {
        return new TrashId(route.zoneId(), route.datasourceId(), route.physicalName(), nativeId);
    }

    private static void warnSkipped(String zoneId, RuntimeException e) {
        log.warn("跳过不可用的文件区回收站 {}（{}）", zoneId, e.getClass().getSimpleName());
    }

    private static TrashItemDTO toDto(TrashEntry entry) {
        String key = entry.originalKey();
        int end = key.length() - (entry.folder() && key.endsWith("/") ? 1 : 0);
        String name = key.substring(key.lastIndexOf('/', end - 1) + 1, end);
        return new TrashItemDTO(entry.id(), entry.zoneName(), key, name, entry.folder(), entry.size(), entry.storedSize(),
                null, Instant.ofEpochMilli(entry.deletedAt()), Instant.ofEpochMilli(entry.expireAt()), entry.deletedBy());
    }

    private record Selected(TrashId id, Route route, TrashEntry entry) {
    }

    private static final class SourceBatch {
        private final TrashCapableProvider provider;
        private final Map<String, Selected> selected = new LinkedHashMap<>();
        private final Map<String, String> zoneIdsByPhysicalName = new HashMap<>();

        private SourceBatch(TrashCapableProvider provider) {
            this.provider = provider;
        }

        private List<String> nativeIds() {
            return List.copyOf(selected.keySet());
        }

        private void authorize(String physicalName) {
            if (!zoneIdsByPhysicalName.containsKey(physicalName)) {
                throw new SecurityException("回收站项目不属于已授权的文件区");
            }
        }
    }

    private record TrashId(String zoneId, String datasourceId, String physicalName, String nativeId) {
        String encode() {
            return String.join(".", ID_PREFIX, field(zoneId), field(datasourceId), field(physicalName), field(nativeId));
        }

        static TrashId decode(String input) {
            String[] fields = input == null ? new String[0] : input.split("\\.", -1);
            if (fields.length != 5 || !ID_PREFIX.equals(fields[0])) {
                throw invalidId();
            }
            try {
                TrashId id = new TrashId(text(fields[1]), text(fields[2]), text(fields[3]), text(fields[4]));
                if (id.zoneId().isEmpty() || id.datasourceId().isEmpty() || id.physicalName().isEmpty()
                        || id.nativeId().isEmpty() || !input.equals(id.encode())) {
                    throw invalidId();
                }
                return id;
            } catch (IllegalArgumentException e) {
                throw invalidId();
            }
        }

        private static String field(String text) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        }

        private static String text(String field) {
            return new String(Base64.getUrlDecoder().decode(field), StandardCharsets.UTF_8);
        }

        private static IllegalArgumentException invalidId() {
            return new IllegalArgumentException("无效的回收站项目 ID");
        }
    }
}
