package com.lan4jn.file.storage;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreConflict;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashRestoreResponse.RestoredTarget;
import com.lan4jn.file.dto.TrashRestoreStrategy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Backend trash operations. Callers are responsible for checking permissions and routing IDs. */
public interface TrashCapableProvider extends ObjectStorageProvider {

    @Override
    default boolean supportsTrash() {
        return true;
    }

    int trashRetentionDays();

    /** Lists items for the named zone, or for the entire provider when the zone is null. */
    List<TrashEntry> listTrash(String zoneName);

    default TrashSummary summarizeTrash(String zoneName) {
        List<TrashEntry> entries = listTrash(zoneName);
        long size = 0;
        long storedSize = 0;
        for (TrashEntry entry : entries) {
            size += entry.size();
            storedSize += entry.storedSize();
        }
        return new TrashSummary(entries.size(), size, storedSize);
    }

    /** Summarizes only zones visible to the caller. */
    default TrashSummary summarizeVisibleTrash(Predicate<String> visibleZone) {
        long count = 0;
        long size = 0;
        long storedSize = 0;
        for (TrashEntry item : listTrash(null)) {
            if (visibleZone.test(item.zoneName())) {
                count++;
                size += item.size();
                storedSize += item.storedSize();
            }
        }
        return new TrashSummary(count, size, storedSize);
    }

    /** Lists a one-based page, using a case-insensitive literal substring of the original key. */
    default PageResult<TrashItemDTO> listTrashPage(String zoneName, Predicate<String> visibleZone, String keyword,
                                                  int page, int pageSize) {
        String search = keyword == null ? null : keyword.toLowerCase(Locale.ROOT);
        List<TrashEntry> entries = listTrash(zoneName).stream()
                .filter(item -> visibleZone.test(item.zoneName()))
                .filter(item -> search == null || item.originalKey().toLowerCase(Locale.ROOT).contains(search))
                .sorted(Comparator.comparingLong(TrashEntry::deletedAt).thenComparing(TrashEntry::id).reversed())
                .toList();
        int from = (int) Math.min((long) (page - 1) * pageSize, entries.size());
        int to = (int) Math.min((long) from + pageSize, entries.size());
        List<TrashItemDTO> items = entries.subList(from, to).stream().map(TrashCapableProvider::toDto).toList();
        return new PageResult<>(items, entries.size(), page, pageSize, null, to < entries.size());
    }

    /** Restores in the original zone. Null means ASK; an ASK conflict leaves both items unchanged. */
    TrashRestoreResult restoreTrash(String trashId, TrashRestoreStrategy strategy, String actor);

    /**
     * Authorizes all selected zones before mutating. The default detects ASK conflicts before the
     * first write, but cannot provide transactions across single-item operations or multiple sources.
     */
    default TrashRestoreResponse restoreTrashBatch(List<String> ids, TrashRestoreStrategy strategy, String actor,
                                                   Consumer<String> authorizeZone) {
        List<TrashEntry> selected = selectTrash(ids, authorizeZone);
        TrashRestoreStrategy policy = strategy == null ? TrashRestoreStrategy.ASK : strategy;
        List<TrashRestoreConflict> conflicts = new ArrayList<>();
        Map<String, Set<String>> requested = new HashMap<>();
        for (TrashEntry item : selected) {
            if (!requested.containsKey(item.zoneName()) && !bucketExists(item.zoneName())) {
                throw new IllegalArgumentException("恢复目标存储桶不存在: " + item.zoneName());
            }
            boolean duplicate = !requested.computeIfAbsent(item.zoneName(), ignored -> new HashSet<>())
                    .add(item.originalKey());
            if ((duplicate && policy != TrashRestoreStrategy.RENAME)
                    || (policy == TrashRestoreStrategy.ASK && objectExists(item.zoneName(), item.originalKey()))) {
                conflicts.add(toConflict(item));
            }
        }
        if (!conflicts.isEmpty()) {
            return new TrashRestoreResponse(0, conflicts, List.of());
        }
        List<String> restoredKeys = new ArrayList<>();
        List<RestoredTarget> restoredTargets = new ArrayList<>();
        for (TrashEntry item : selected) {
            TrashRestoreResult result = restoreTrash(item.id(), policy, actor);
            if (result.restored()) {
                restoredKeys.add(result.targetKey());
                String key = result.targetKey();
                restoredTargets.add(new RestoredTarget(item.zoneName(), item.folder() && !key.endsWith("/") ? key + "/" : key));
            } else {
                conflicts.add(toConflict(item));
                if (policy == TrashRestoreStrategy.ASK) {
                    break;
                }
            }
        }
        return new TrashRestoreResponse(restoredKeys.size(), conflicts, restoredKeys, List.copyOf(restoredTargets));
    }

    /** Permanently removes an item, returning false if it no longer exists. */
    boolean purgeTrash(String trashId);

    /** Authorizes all selected zones before mutating. Backends may override to purge atomically. */
    default int purgeTrashBatch(List<String> ids, Consumer<String> authorizeZone) {
        int count = 0;
        for (TrashEntry item : selectTrash(ids, authorizeZone)) {
            if (purgeTrash(item.id())) {
                count++;
            }
        }
        return count;
    }

    /** Purges one named zone, returning the number of entries purged. A zone is required. */
    long emptyTrash(String zoneName);

    /** Purges the selected zone, or all authorized zones if the zone is null. */
    default int emptyTrashZones(String zoneName, Predicate<String> authorizedZone) {
        if (zoneName != null) {
            return authorizedZone.test(zoneName) ? Math.toIntExact(emptyTrash(zoneName)) : 0;
        }
        return Math.toIntExact(listTrash(null).stream().map(TrashEntry::zoneName).distinct()
                .filter(authorizedZone).mapToLong(this::emptyTrash).sum());
    }

    /** Collects expired trash and stale staging data while preserving active upload IDs. */
    void collectGarbage(Instant now, Predicate<String> activeUpload);

    private List<TrashEntry> selectTrash(List<String> ids, Consumer<String> authorizeZone) {
        Set<String> requested = new LinkedHashSet<>(ids);
        Map<String, TrashEntry> found = new HashMap<>();
        for (TrashEntry entry : listTrash(null)) {
            if (requested.contains(entry.id())) {
                found.put(entry.id(), entry);
            }
        }
        found.values().stream().map(TrashEntry::zoneName).distinct().forEach(authorizeZone);
        if (found.size() != requested.size()) {
            throw new IllegalArgumentException("一个或多个回收站项目不存在");
        }
        return requested.stream().map(found::get).toList();
    }

    private static TrashRestoreConflict toConflict(TrashEntry item) {
        return new TrashRestoreConflict(item.id(), item.zoneName(), item.originalKey());
    }

    private static TrashItemDTO toDto(TrashEntry item) {
        String key = item.originalKey();
        int end = key.length() - (item.folder() && key.endsWith("/") ? 1 : 0);
        String fileName = key.substring(key.lastIndexOf('/', end - 1) + 1, end);
        return new TrashItemDTO(item.id(), item.zoneName(), key, fileName, item.folder(), item.size(),
                item.storedSize(), null, Instant.ofEpochMilli(item.deletedAt()), Instant.ofEpochMilli(item.expireAt()),
                item.deletedBy());
    }
}
