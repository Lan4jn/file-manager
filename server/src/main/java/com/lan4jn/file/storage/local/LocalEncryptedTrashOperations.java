package com.lan4jn.file.storage.local;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreConflict;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.entity.StorageBucketEntity;
import com.lan4jn.file.entity.StorageObjectEntity;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.storage.TrashSummary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Local metadata queries and transaction-scoped planning for trash batches. */
final class LocalEncryptedTrashOperations {
    private static final String ACTIVE = "ACTIVE";
    private static final String TRASHED = "TRASHED";
    private static final int ID_QUERY_BATCH_SIZE = 500;
    private static final int MAX_KEY_LENGTH = 1000;

    private final LocalEncryptedStorageProvider provider;
    private final StorageObjectRepository objects;

    LocalEncryptedTrashOperations(LocalEncryptedStorageProvider provider, StorageObjectRepository objects) {
        this.provider = provider;
        this.objects = objects;
    }

    TrashSummary summarize(String zone, Predicate<String> visibleZone) {
        List<String> buckets = scopedBuckets(zone, visibleZone);
        if (buckets.isEmpty()) {
            return new TrashSummary(0, 0, 0);
        }
        Object[] totals = objects.trashTotals(TRASHED, buckets).get(0);
        return new TrashSummary(((Number) totals[0]).longValue(), ((Number) totals[1]).longValue(),
                ((Number) totals[2]).longValue());
    }

    PageResult<TrashItemDTO> list(String zone, Predicate<String> visibleZone, String keyword, int page, int pageSize) {
        Map<String, String> zones = scopedZones();
        List<String> buckets = scopedBuckets(zones, zone, visibleZone);
        if (buckets.isEmpty()) {
            return new PageResult<>(List.of(), 0, page, pageSize);
        }
        PageRequest pageable = PageRequest.of(page - 1, pageSize, Sort.by(Sort.Direction.DESC, "deletedAt", "id"));
        Page<StorageObjectEntity> result = objects.findTrashPage(TRASHED, buckets, keyword, pageable);
        return new PageResult<>(result.map(row -> toDto(row, zones.get(row.getBucketName()))).getContent(),
                result.getTotalElements(), page, pageSize, null, result.hasNext());
    }

    TrashRestoreResponse restoreBatch(List<String> ids, TrashRestoreStrategy strategy, String actor,
                                      Consumer<String> authorizeZone) {
        return provider.inTrashTransaction(() -> {
            Map<String, String> zones = scopedZones();
            return restore(select(ids, authorizeZone, zones), strategy == null ? TrashRestoreStrategy.ASK : strategy,
                    actor, zones);
        });
    }

    int purgeBatch(List<String> ids, Consumer<String> authorizeZone) {
        return provider.purgeTrashRows(() -> expand(select(ids, authorizeZone, scopedZones())).stream()
                .flatMap(group -> group.rows().stream()).toList());
    }

    int empty(String zone, Predicate<String> authorizedZone) {
        return provider.purgeTrashRows(() -> {
            List<String> buckets = scopedBuckets(zone, authorizedZone);
            return buckets.isEmpty() ? List.of() : objects.findAllByBucketNameInAndStatus(buckets, TRASHED);
        });
    }

    Map<String, String> scopedZones() {
        Map<String, String> zones = new LinkedHashMap<>();
        for (StorageBucketEntity bucket : provider.findScopedBuckets()) {
            zones.put(bucket.getBucketName(), provider.bucketDisplayName(bucket));
        }
        return zones;
    }

    private List<String> scopedBuckets(String zone, Predicate<String> visibleZone) {
        return scopedBuckets(scopedZones(), zone, visibleZone);
    }

    private List<String> scopedBuckets(Map<String, String> zones, String zone, Predicate<String> visibleZone) {
        return zones.entrySet().stream().filter(entry -> zone == null || zone.equals(entry.getValue()))
                .filter(entry -> visibleZone.test(entry.getValue())).map(Map.Entry::getKey).toList();
    }

    private TrashRestoreResponse restore(List<StorageObjectEntity> requested,
                                         TrashRestoreStrategy strategy, String username, Map<String, String> zones) {
        List<RestoreGroup> groups = expand(requested);
        Map<String, NavigableSet<String>> requestedKeys = new HashMap<>();
        for (RestoreGroup group : groups) {
            String bucket = group.root().getBucketName();
            if (!requestedKeys.containsKey(bucket) && !provider.bucketExists(zones.get(bucket))) {
                throw new IllegalArgumentException("恢复目标存储桶不存在: " + zones.get(bucket));
            }
            NavigableSet<String> keys = requestedKeys.computeIfAbsent(bucket, ignored -> new TreeSet<>());
            group.rows().forEach(row -> keys.add(row.getOriginalKey()));
        }
        Map<String, NavigableSet<String>> reserved = new HashMap<>();
        List<RestorePlan> plans = new ArrayList<>();
        List<TrashRestoreConflict> conflicts = new ArrayList<>();
        for (RestoreGroup group : groups) {
            StorageObjectEntity root = group.root();
            String bucket = root.getBucketName();
            String key = root.getOriginalKey();
            boolean folder = folder(root);
            NavigableSet<String> planned = reserved.computeIfAbsent(bucket, ignored -> new TreeSet<>());
            boolean pendingConflict = overlaps(planned, key, folder);
            boolean activeConflict = hasActiveTarget(bucket, key, folder);
            if (pendingConflict || activeConflict) {
                if (strategy == TrashRestoreStrategy.RENAME) {
                    key = nextName(group, planned, requestedKeys.get(bucket));
                } else if (pendingConflict || strategy == TrashRestoreStrategy.ASK) {
                    conflicts.add(new TrashRestoreConflict(root.getId(), zones.get(bucket), root.getOriginalKey()));
                    continue;
                }
            }
            String target = key;
            group.rows().forEach(row -> planned.add(remap(root, target, row)));
            plans.add(new RestorePlan(group, key, activeConflict && strategy == TrashRestoreStrategy.OVERWRITE));
        }
        if (!conflicts.isEmpty()) {
            return new TrashRestoreResponse(0, conflicts, List.of());
        }
        long now = System.currentTimeMillis();
        for (RestorePlan plan : plans) {
            if (plan.overwrite()) {
                provider.trashTarget(zones.get(plan.group().root().getBucketName()), plan.target(), now, username);
            }
        }
        List<StorageObjectEntity> restored = new ArrayList<>();
        List<String> restoredKeys = new ArrayList<>();
        Map<String, Set<String>> checkedParents = new HashMap<>();
        for (RestorePlan plan : plans) {
            StorageObjectEntity root = plan.group().root();
            String bucket = root.getBucketName();
            Set<String> checked = checkedParents.computeIfAbsent(bucket, ignored -> new HashSet<>());
            for (StorageObjectEntity row : plan.group().rows()) {
                ensureParents(bucket, zones.get(bucket), remap(root, plan.target(), row), reserved.get(bucket), checked, now);
            }
        }
        for (RestorePlan plan : plans) {
            int originalPrefixLength = plan.group().root().getOriginalKey().length();
            for (StorageObjectEntity row : plan.group().rows()) {
                String key = plan.target() + row.getOriginalKey().substring(originalPrefixLength);
                row.setObjectKey(key);
                row.setParentPrefix(parentPrefix(key));
                row.setStatus(ACTIVE);
                row.setOriginalKey(null);
                row.setTrashBatchId(null);
                row.setDeletedAt(null);
                row.setDeletedBy(null);
                row.setExpireAt(null);
                row.setUpdateTime(now);
                restored.add(row);
                restoredKeys.add(key);
            }
        }
        objects.saveAllAndFlush(restored);
        List<TrashRestoreResponse.RestoredTarget> restoredTargets = plans.stream()
                .map(plan -> new TrashRestoreResponse.RestoredTarget(
                        zones.get(plan.group().root().getBucketName()), plan.target()))
                .toList();
        return new TrashRestoreResponse(restored.size(), List.of(), restoredKeys, restoredTargets);
    }

    private void ensureParents(String bucket, String zone, String key,
                               Set<String> planned, Set<String> checked, long now) {
        List<String> parents = new ArrayList<>();
        for (String parent = parentPrefix(key); !parent.isEmpty() && checked.add(parent); parent = parentPrefix(parent)) {
            parents.add(parent);
        }
        for (int i = parents.size() - 1; i >= 0; i--) {
            String parent = parents.get(i);
            if (!planned.contains(parent) && !hasActiveTarget(bucket, parent, true)) {
                provider.createTrashRestoreParent(zone, parent, now);
            }
        }
    }

    private String nextName(RestoreGroup group, NavigableSet<String> planned, NavigableSet<String> requested) {
        StorageObjectEntity root = group.root();
        boolean folder = folder(root);
        String original = root.getOriginalKey();
        String parent = parentPrefix(original);
        String leaf = original.substring(parent.length(), original.length() - (folder ? 1 : 0));
        int dot = folder ? -1 : leaf.lastIndexOf('.');
        String ending = folder ? "/" : dot > 0 ? leaf.substring(dot) : "";
        String stem = dot > 0 ? leaf.substring(0, dot) : leaf;
        int longestChild = group.rows().stream().mapToInt(row -> row.getOriginalKey().length() - original.length())
                .max().orElse(0);
        for (int number = 2; ; number++) {
            String suffix = "_restored_" + number;
            int remaining = MAX_KEY_LENGTH - parent.length() - suffix.length() - ending.length() - longestChild;
            if (remaining < 0) {
                throw new IllegalArgumentException("恢复目标路径过长: " + original);
            }
            int stemEnd = Math.min(stem.length(), remaining);
            if (stemEnd > 0 && Character.isHighSurrogate(stem.charAt(stemEnd - 1))) {
                stemEnd--;
            }
            String candidate = parent + stem.substring(0, stemEnd) + suffix + ending;
            if (!overlaps(planned, candidate, folder) && !overlaps(requested, candidate, folder)
                    && !hasActiveTarget(root.getBucketName(), candidate, folder)) {
                return candidate;
            }
        }
    }

    private boolean hasActiveTarget(String bucket, String key, boolean folder) {
        return folder ? !objects.findAllByBucketNameAndStatusAndObjectKeyPrefix(bucket, ACTIVE, key).isEmpty()
                : objects.findByBucketNameAndObjectKeyAndStatus(bucket, key, ACTIVE).isPresent();
    }

    private static boolean overlaps(NavigableSet<String> keys, String key, boolean folder) {
        if (!folder) {
            return keys.contains(key);
        }
        String match = keys.ceiling(key);
        return match != null && match.startsWith(key);
    }

    private List<StorageObjectEntity> select(List<String> ids, Consumer<String> authorizeZone,
                                              Map<String, String> zones) {
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(ids));
        Map<String, StorageObjectEntity> found = new LinkedHashMap<>();
        for (int i = 0; i < unique.size(); i += ID_QUERY_BATCH_SIZE) {
            for (StorageObjectEntity row : objects.findAllByIdInAndStatus(
                    unique.subList(i, Math.min(i + ID_QUERY_BATCH_SIZE, unique.size())), TRASHED)) {
                if (zones.containsKey(row.getBucketName())) {
                    found.put(row.getId(), row);
                }
            }
        }
        found.values().stream().map(row -> zones.get(row.getBucketName())).distinct().forEach(authorizeZone);
        if (found.size() != unique.size()) {
            throw new IllegalArgumentException("一个或多个回收站项目不存在");
        }
        return unique.stream().map(found::get).toList();
    }

    private List<RestoreGroup> expand(List<StorageObjectEntity> requested) {
        // Process ancestors first, but select descendants only from their own deletion batch.
        List<StorageObjectEntity> ordered = requested.stream()
                .sorted(Comparator.comparingInt(row -> row.getOriginalKey().length())).toList();
        Set<String> included = new HashSet<>();
        Map<DeletionBatch, List<StorageObjectEntity>> batches = new HashMap<>();
        List<RestoreGroup> result = new ArrayList<>();
        for (StorageObjectEntity root : ordered) {
            if (!included.add(root.getId())) {
                continue;
            }
            List<StorageObjectEntity> members = new ArrayList<>(List.of(root));
            if (folder(root) && root.getTrashBatchId() != null) {
                DeletionBatch batch = new DeletionBatch(root.getBucketName(), root.getTrashBatchId());
                List<StorageObjectEntity> candidates = batches.computeIfAbsent(batch,
                        key -> objects.findAllByBucketNameAndStatusAndTrashBatchId(key.bucket(), TRASHED, key.id()));
                for (StorageObjectEntity candidate : candidates) {
                    if (candidate.getOriginalKey().startsWith(root.getOriginalKey()) && included.add(candidate.getId())) {
                        members.add(candidate);
                    }
                }
            }
            result.add(new RestoreGroup(root, members));
        }
        return result;
    }

    private static TrashItemDTO toDto(StorageObjectEntity row, String zone) {
        String key = row.getOriginalKey();
        boolean folder = folder(row);
        String fileName = key.substring(parentPrefix(key).length(), key.length() - (folder ? 1 : 0));
        return new TrashItemDTO(row.getId(), zone, key, fileName, folder,
                size(row.getPlainSize()), size(row.getStoredSize()), row.getSha256(), dateTime(row.getDeletedAt()),
                dateTime(row.getExpireAt()), row.getDeletedBy());
    }

    private static boolean folder(StorageObjectEntity row) {
        return Boolean.TRUE.equals(row.getFolder());
    }

    private static long size(Long value) {
        return value == null ? 0 : value;
    }

    private static String parentPrefix(String key) {
        int offset = key.lastIndexOf('/', key.length() - (key.endsWith("/") ? 2 : 1));
        return key.substring(0, offset + 1);
    }

    private static String remap(StorageObjectEntity root, String target, StorageObjectEntity row) {
        return target + row.getOriginalKey().substring(root.getOriginalKey().length());
    }

    private static Instant dateTime(Long millis) {
        return millis == null ? null : Instant.ofEpochMilli(millis);
    }

    private record DeletionBatch(String bucket, String id) {
    }

    private record RestoreGroup(StorageObjectEntity root, List<StorageObjectEntity> rows) {
    }

    private record RestorePlan(RestoreGroup group, String target, boolean overwrite) {
    }
}
