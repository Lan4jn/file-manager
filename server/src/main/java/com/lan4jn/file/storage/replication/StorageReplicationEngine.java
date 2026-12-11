package com.lan4jn.file.storage.replication;

import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/** 后台 Outbox 复制；存储 IO 不在 Outbox 事务或队列锁内执行。 */
@Component
@ConditionalOnProperty(name = "storage.routing.enabled", havingValue = "true", matchIfMissing = true)
public final class StorageReplicationEngine {
    private static final Logger log = LoggerFactory.getLogger(StorageReplicationEngine.class);
    private static final EnumSet<Status> READY = EnumSet.of(Status.PENDING, Status.FAILED);
    private static final EnumSet<Status> ACTIVE = EnumSet.of(Status.PENDING, Status.FAILED, Status.RUNNING);
    private static final Comparator<StorageReplicationTaskEntity> ORDER = Comparator
            .comparing(StorageReplicationTaskEntity::getCreateTime, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(StorageReplicationTaskEntity::getId);
    private static final int PAGE_SIZE = 64;
    private static final int LOCK_STRIPES = 64;
    private static final long MAX_BACKOFF_MS = 15 * 60_000L;

    private final StorageReplicationProperties properties;
    private final StorageZoneReplicaRepository replicas;
    private final StorageReplicationTaskRepository tasks;
    private final StorageZoneRepository zones;
    private final DynamicStorageRegistry registry;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final Object queue = new Object();
    private final ReentrantReadWriteLock[] primaryLocks = newLocks();
    private final ReentrantReadWriteLock[] maintenanceLocks = newLocks();
    private final Lock topology = new ReentrantLock(true);
    private final Map<String, Circuit> circuits = new HashMap<>();
    private final Map<String, List<String>> moveScopes = new HashMap<>();
    private final Map<String, PendingResult> pendingResults = new HashMap<>();
    private final AtomicInteger activeWorkers = new AtomicInteger();
    private volatile ExecutorService workers;

    @Autowired
    public StorageReplicationEngine(StorageReplicationProperties properties, StorageZoneReplicaRepository replicas,
                                    StorageReplicationTaskRepository tasks, StorageZoneRepository zones,
                                    DynamicStorageRegistry registry, PlatformTransactionManager transactionManager) {
        this(properties, replicas, tasks, zones, registry, transactionManager, Clock.systemUTC());
    }

    StorageReplicationEngine(StorageReplicationProperties properties, StorageZoneReplicaRepository replicas,
                             StorageReplicationTaskRepository tasks, StorageZoneRepository zones,
                             DynamicStorageRegistry registry, PlatformTransactionManager transactionManager, Clock clock) {
        this.properties = properties;
        this.replicas = replicas;
        this.tasks = tasks;
        this.zones = zones;
        this.registry = registry;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 只在主操作成功后调用；先持久化，再按可用性尝试 SYNC。 */
    public void record(String zoneId, Operation operation, String objectKey, String targetKey) {
        if (!properties.isEnabled()) {
            return;
        }
        validate(operation, objectKey, targetKey);
        List<String> synchronous;
        synchronized (queue) {
            synchronous = transaction.execute(status -> {
                List<String> inline = new ArrayList<>();
                for (StorageZoneReplicaEntity replica : replicas.findByZoneIdAndEnabledTrueOrderByPriorityAsc(zoneId)) {
                    String id = enqueue(replica, operation, objectKey, targetKey, null, null);
                    if (replica.getSyncMode() == SyncMode.SYNC) {
                        inline.add(id);
                    }
                }
                return inline;
            });
        }
        // 外部事务可能持有 SQLite 连接，不能在其中试跑网络 IO。
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            for (String id : synchronous) {
                try {
                    run(claim(id));
                } catch (RuntimeException e) {
                    log.warn("同步复制已降级到 Outbox，任务 {}（{}）", id, e.getClass().getSimpleName());
                }
            }
        }
    }

    /** 投递到一个指定副本；对账可同时提交已观察的主对象指纹。 */
    public void enqueue(String replicaId, Operation operation, String objectKey, String targetKey,
                        Long expectedSize, String expectedSha256) {
        if (!properties.isEnabled()) {
            return;
        }
        validate(operation, objectKey, targetKey);
        synchronized (queue) {
            transaction.executeWithoutResult(status -> replicas.findById(replicaId)
                    .filter(StorageZoneReplicaEntity::isEnabled)
                    .ifPresent(replica -> enqueue(replica, operation, objectKey, targetKey, expectedSize, expectedSha256)));
        }
    }

    private String enqueue(StorageZoneReplicaEntity replica, Operation operation, String key, String target,
                           Long expectedSize, String expectedSha256) {
        long now = clock.millis();
        List<StorageReplicationTaskEntity> pending = tasks.findByReplicaIdAndStatusInOrderByCreateTimeAscIdAsc(
                replica.getId(), ACTIVE);
        for (int i = pending.size() - 1; i >= 0; i--) {
            StorageReplicationTaskEntity previous = pending.get(i);
            if (!conflicts(previous, key, target)) {
                continue;
            }
            // 不能跨过不同的事件或者正在执行的事件；MOVE/COPY/RENAME 保留边界。
            if (target == null && READY.contains(previous.getStatus()) && previous.getOperation() == operation
                    && key.equals(previous.getObjectKey())) {
                reset(previous, now, expectedSize, expectedSha256);
                tasks.save(previous);
                return previous.getId();
            }
            break;
        }
        StorageReplicationTaskEntity task = new StorageReplicationTaskEntity();
        task.setZoneId(replica.getZoneId());
        task.setReplicaId(replica.getId());
        task.setOperation(operation);
        task.setObjectKey(key);
        task.setTargetKey(target);
        // 插入顺序在同一毫秒或系统时钟回拨时也保持稳定。
        Long last = pending.isEmpty() ? null : pending.get(pending.size() - 1).getCreateTime();
        task.setCreateTime(last == null ? now : Math.max(now, last + 1));
        reset(task, now, expectedSize, expectedSha256);
        return tasks.save(task).getId();
    }

    private static void reset(StorageReplicationTaskEntity task, long now, Long expectedSize, String expectedSha256) {
        task.setStatus(Status.PENDING);
        task.setExpectedSize(expectedSize);
        task.setExpectedSha256(expectedSha256);
        task.setRetryCount(0);
        task.setNextRetryAt(now);
        task.setUpdateTime(now);
        task.setLastError(null);
    }

    public boolean retry(String taskId) {
        if (!properties.isEnabled()) {
            return false;
        }
        synchronized (queue) {
            var task = tasks.findById(taskId).orElse(null);
            if (task == null || (task.getStatus() != Status.DEAD && task.getStatus() != Status.FAILED)) {
                return false;
            }
            long now = clock.millis();
            return tasks.updateResult(taskId, task.getStatus(), Status.PENDING, 0, now, now, null) == 1;
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!properties.isEnabled()) {
            return;
        }
        recover();
        int concurrency = Math.max(1, properties.getWorkerConcurrency());
        workers = Executors.newFixedThreadPool(concurrency, runnable -> {
            Thread thread = new Thread(runnable, "storage-replication-worker");
            thread.setDaemon(true);
            return thread;
        });
        dispatchPendingTasks();
    }

    @Scheduled(fixedDelayString = "${storage.replication.worker-poll-interval-ms:5000}")
    void dispatchPendingTasks() {
        ExecutorService executor = workers;
        if (executor == null || executor.isShutdown() || !properties.isEnabled()) {
            return;
        }
        int concurrency = Math.max(1, properties.getWorkerConcurrency());
        try {
            if (activeWorkers.get() >= concurrency || !hasWork()) {
                return;
            }
            int free = concurrency - activeWorkers.get();
            for (int i = 0; i < free; i++) {
                int active = activeWorkers.get();
                if (active >= concurrency || !activeWorkers.compareAndSet(active, active + 1)) {
                    continue;
                }
                try {
                    executor.execute(() -> {
                        try {
                            drainPendingTasks();
                        } catch (RuntimeException e) {
                            log.warn("复制队列轮询失败（{}）", e.getClass().getSimpleName());
                        } finally {
                            activeWorkers.decrementAndGet();
                        }
                    });
                } catch (RejectedExecutionException e) {
                    activeWorkers.decrementAndGet();
                    if (!executor.isShutdown()) {
                        throw e;
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("复制队列调度失败（{}）", e.getClass().getSimpleName());
        }
    }

    private boolean hasWork() {
        synchronized (queue) {
            return !pendingResults.isEmpty() || !tasks.findByStatusInAndNextRetryAtLessThanEqualOrderByCreateTimeAscIdAsc(
                    READY, clock.millis(), PageRequest.of(0, 1)).isEmpty();
        }
    }

    @PreDestroy
    void stop() {
        if (workers != null) {
            workers.shutdownNow();
        }
    }

    void recover() {
        synchronized (queue) {
            tasks.recoverRunning(Status.RUNNING, Status.PENDING, clock.millis());
        }
    }

    /** 供手动执行；后台定时器通过有界并发 worker 调用，不占定时调度线程做网络 IO。 */
    public void drainPendingTasks() {
        while (!Thread.currentThread().isInterrupted() && runOne()) {
            // 持续消化已经到期的工作，空闲时才等下一轮。
        }
    }

    boolean runOne() {
        if (!properties.isEnabled()) {
            return false;
        }
        return run(claim(null));
    }

    private Claim claim(String specificId) {
        synchronized (queue) {
            persistPendingResults();
            long now = clock.millis();
            Map<String, List<StorageReplicationTaskEntity>> active = new HashMap<>();
            if (specificId != null) {
                return tasks.findById(specificId).map(task -> tryClaim(task, active, now)).orElse(null);
            }
            for (int page = 0; ; page++) {
                var batch = tasks.findByStatusInAndNextRetryAtLessThanEqualOrderByCreateTimeAscIdAsc(
                        READY, now, PageRequest.of(page, PAGE_SIZE));
                for (StorageReplicationTaskEntity task : batch) {
                    Claim claim = tryClaim(task, active, now);
                    if (claim != null) {
                        return claim;
                    }
                }
                if (batch.size() < PAGE_SIZE) {
                    return null;
                }
            }
        }
    }

    private Claim tryClaim(StorageReplicationTaskEntity task, Map<String, List<StorageReplicationTaskEntity>> active,
                           long now) {
        if (isRecoveryIncomplete(task.getZoneId()) || !READY.contains(task.getStatus())
                || task.getNextRetryAt() == null || task.getNextRetryAt() > now) {
            return null;
        }
        Circuit circuit = circuits.get(task.getReplicaId());
        if (circuit != null && (circuit.openUntil > now || circuit.probe)) {
            return null;
        }
        var prior = active.computeIfAbsent(task.getReplicaId(), replicaId ->
                tasks.findByReplicaIdAndStatusInOrderByCreateTimeAscIdAsc(replicaId, ACTIVE));
        for (StorageReplicationTaskEntity other : prior) {
            if (!other.getId().equals(task.getId()) && (other.getStatus() == Status.RUNNING || ORDER.compare(other, task) < 0)
                    && conflictsWithClaimedPaths(other, task.getObjectKey(), task.getTargetKey())) {
                return null;
            }
        }
        Lock lock = maintenanceLocks[stripe(task.getZoneId())].readLock();
        try {
            // 带超时的 tryLock 尊重公平队列；不能阻塞，否则与管理端获取锁的方向冲突。
            if (!lock.tryLock(0, TimeUnit.MILLISECONDS)) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        boolean claimed = false;
        try {
            if (isRecoveryIncomplete(task.getZoneId())) {
                return null;
            }
            claimed = tasks.transition(task.getId(), task.getStatus(), Status.RUNNING, now) == 1;
            if (!claimed) {
                return null;
            }
            boolean probe = circuit != null && circuit.openUntil != 0;
            if (probe) {
                circuit.probe = true;
            }
            return new Claim(task, lock, probe);
        } finally {
            if (!claimed) {
                lock.unlock();
            }
        }
    }

    private boolean run(Claim claim) {
        if (claim == null) {
            return false;
        }
        try {
            RuntimeException failure = null;
            try {
                execute(claim.task());
            } catch (RuntimeException e) {
                failure = e;
            }
            finish(claim, failure);
            return true;
        } finally {
            synchronized (queue) {
                moveScopes.remove(claim.task().getId());
            }
            claim.maintenance().unlock();
        }
    }

    private void finish(Claim claim, RuntimeException failure) {
        StorageReplicationTaskEntity task = claim.task();
        synchronized (queue) {
            long now = clock.millis();
            if (failure == null) {
                if (claim.probe() || !isCircuitOpen(task.getReplicaId())) {
                    circuits.remove(task.getReplicaId());
                }
                complete(task, Status.COMPLETED, task.getRetryCount(), null, now, null);
            } else {
                var unconfirmed = failure instanceof UnconfirmedMoveException move ? move : null;
                if (unconfirmed == null) {
                    Circuit circuit = circuits.computeIfAbsent(task.getReplicaId(), id -> new Circuit());
                    if (claim.probe() || ++circuit.failures >= Math.max(1, properties.getCircuitFailureThreshold())) {
                        circuit.openUntil = now + Math.max(1, properties.getCircuitOpenDurationMs());
                        circuit.probe = false;
                    }
                } else if (claim.probe()) {
                    circuits.remove(task.getReplicaId());
                }
                int attempts = task.getRetryCount() + 1;
                boolean dead = attempts >= task.getMaxRetries() || (unconfirmed != null && unconfirmed.followedByDelete);
                // 不持久化后端异常正文，其中可能含签名 URL、路径或凭据。
                String error = "副本复制失败（" + failure.getClass().getSimpleName() + "）";
                complete(task, dead ? Status.DEAD : Status.FAILED, attempts,
                        dead ? null : now + backoff(attempts), now, error);
                log.warn("复制任务 {} {}（第 {} 次，{}）", task.getId(), task.getOperation(), attempts, error);
            }
        }
    }

    private boolean isCircuitOpen(String replicaId) {
        Circuit value = circuits.get(replicaId);
        return value != null && value.openUntil != 0;
    }

    private void complete(StorageReplicationTaskEntity task, Status status, int attempts, Long retryAt, long now,
                          String error) {
        PendingResult result = new PendingResult(task.getId(), task.getReplicaId(), status, attempts, retryAt, now, error);
        try {
            persistResult(result);
        } catch (RuntimeException e) {
            pendingResults.put(result.taskId(), result);
            log.warn("复制任务 {} 的结果暂未持久化，将重试（{}）", result.taskId(), e.getClass().getSimpleName());
        }
    }

    private void persistPendingResults() {
        var iterator = pendingResults.values().iterator();
        while (iterator.hasNext()) {
            persistResult(iterator.next());
            iterator.remove();
        }
    }

    private void persistResult(PendingResult result) {
        transaction.executeWithoutResult(tx -> {
            if (tasks.updateResult(result.taskId(), Status.RUNNING, result.status(), result.attempts(), result.retryAt(),
                    result.finishedAt(), result.error()) == 1) {
                replicas.updateSyncResult(result.replicaId(), result.error() == null ? result.finishedAt() : null,
                        result.error());
            }
        });
    }

    private static long backoff(int attempts) {
        long result = 5_000;
        for (int i = 1; i < attempts && result < MAX_BACKOFF_MS; i++) {
            result *= 3;
        }
        return Math.min(result, MAX_BACKOFF_MS);
    }

    private void execute(StorageReplicationTaskEntity task) {
        var replica = replicas.findById(task.getReplicaId()).orElse(null);
        var zone = zones.findById(task.getZoneId()).orElse(null);
        if (replica == null || zone == null || !task.getZoneId().equals(replica.getZoneId())) {
            return;
        }
        if (!replica.isEnabled() || !"ACTIVE".equals(zone.getStatus())) {
            throw new StorageException("主区或副本未启用");
        }
        var primary = new Endpoint(registry.getProvider(zone.getDatasourceId()), zone.getPhysicalName());
        var destination = new Endpoint(registry.getProvider(replica.getReplicaDatasourceId()), replica.getReplicaPhysicalName());
        requirePrimaryBucket(primary);
        if (primary.equals(destination)) {
            throw new StorageException("主区与副本实际位置相同，未修改副本数据");
        }
        ensureReplicaNotPrimary(zone, replica, destination);
        if (!destination.provider().bucketExists(destination.bucket())) {
            if (task.getOperation() == Operation.DELETE) {
                return;
            }
            try {
                destination.provider().createBucket(destination.bucket());
            } catch (StorageException e) {
                // 无关路径的 worker 可能同时创建同一备区。
                if (!destination.provider().bucketExists(destination.bucket())) {
                    throw e;
                }
            }
        }
        String source = task.getObjectKey();
        boolean sync = replica.getSyncMode() == SyncMode.SYNC;
        switch (task.getOperation()) {
            case DELETE -> eraseIfPrimaryAbsent(primary, destination, source);
            case PUT, RESTORE -> syncCurrent(primary, destination, source, true, sync, null);
            case REPAIR -> syncCurrent(primary, destination, source, false, true, task);
            case COPY, RENAME, MOVE -> namespace(primary, destination, task);
        }
    }

    private void ensureReplicaNotPrimary(StorageZoneEntity zone, StorageZoneReplicaEntity replica, Endpoint destination) {
        String datasource = replica.getReplicaDatasourceId();
        String type = destination.provider().providerType();
        boolean caseInsensitive = "fs".equals(type) || "remote-agent".equals(type);
        if (datasource.equals(zone.getDatasourceId()) || zones.findAllByDatasourceId(datasource).stream().anyMatch(other ->
                caseInsensitive ? destination.bucket().equalsIgnoreCase(other.getPhysicalName())
                        : destination.bucket().equals(other.getPhysicalName()))) {
            throw new StorageException("副本物理区与主区登记冲突，未修改副本数据");
        }
    }

    private void namespace(Endpoint primary, Endpoint replica, StorageReplicationTaskEntity task) {
        String source = task.getObjectKey();
        String target = task.getTargetKey();
        if (isMove(task.getOperation()) && !normalized(source).equals(normalized(target))) {
            moveCurrent(primary, replica, task);
            return;
        }
        try {
            PathState current = describe(primary, target);
            if (current == null) {
                eraseIfPrimaryAbsent(primary, replica, target);
            } else if (!nativeFile(primary, replica, task.getOperation(), source, current, false)) {
                syncCurrent(primary, replica, target, true, true, null);
            }
        } catch (RuntimeException failure) {
            cleanupDisappearedTarget(primary, replica, target, failure);
            throw failure;
        }
    }

    private void moveCurrent(Endpoint primary, Endpoint replica, StorageReplicationTaskEntity task) {
        MoveChain chain = moveChain(task);
        String target = chain.paths().get(chain.paths().size() - 1);
        PathState current = describe(primary, target);
        if (current == null || chain.broken()) {
            // 源可能是唯一可恢复副本。失败或 DEAD 保留旧路径的切备 tombstone。
            throw new UnconfirmedMoveException(chain.followedByDelete());
        }
        if (chain.paths().size() > 1) {
            reserveMovePaths(task, chain.paths());
        }
        PathState verified = chain.paths().size() == 1
                && nativeFile(primary, replica, task.getOperation(), task.getObjectKey(), current, true)
                ? current : syncCurrent(primary, replica, target, true, true, null);
        if (verified == null) {
            throw new UnconfirmedMoveException(chain.followedByDelete());
        }
        for (int i = 0; i < chain.paths().size() - 1; i++) {
            requireUnchanged(primary, target, verified);
            eraseIfPrimaryAbsent(primary, replica, chain.paths().get(i));
        }
        requireUnchanged(primary, target, verified);
        eraseIfPrimaryAbsent(primary, replica, task.getObjectKey());
    }

    private MoveChain moveChain(StorageReplicationTaskEntity task) {
        List<String> paths = new ArrayList<>();
        String cursor = task.getTargetKey();
        paths.add(cursor);
        boolean broken = false;
        boolean explicitDelete = false;
        for (var later : tasks.findByReplicaIdAndStatusInOrderByCreateTimeAscIdAsc(task.getReplicaId(),
                EnumSet.allOf(Status.class))) {
            if (ORDER.compare(later, task) <= 0) {
                continue;
            }
            if (later.getOperation() == Operation.DELETE && (overlaps(later.getObjectKey(), task.getObjectKey())
                    || overlaps(later.getObjectKey(), cursor))) {
                explicitDelete = true;
            }
            if (broken) {
                continue;
            }
            if (isMove(later.getOperation()) && later.getTargetKey() != null
                    && normalized(cursor).equals(normalized(later.getObjectKey()))) {
                cursor = later.getTargetKey();
                paths.add(cursor);
            } else if (later.getOperation() != Operation.REPAIR && (covers(later.getTargetKey(), cursor)
                    || (later.getOperation() != Operation.COPY && covers(later.getObjectKey(), cursor)))) {
                // 目标路径被别的事件改变，不能用其当前数据证明原移动成功。
                broken = true;
            }
        }
        return new MoveChain(paths, broken, explicitDelete);
    }

    private void reserveMovePaths(StorageReplicationTaskEntity task, List<String> paths) {
        synchronized (queue) {
            for (var other : tasks.findByReplicaIdAndStatusInOrderByCreateTimeAscIdAsc(task.getReplicaId(), ACTIVE)) {
                if (!task.getId().equals(other.getId()) && (other.getStatus() == Status.RUNNING || ORDER.compare(other, task) < 0)
                        && paths.stream().anyMatch(path -> conflictsWithClaimedPaths(other, path, null))) {
                    throw new UnconfirmedMoveException(false);
                }
            }
            moveScopes.put(task.getId(), paths);
        }
    }

    private boolean conflictsWithClaimedPaths(StorageReplicationTaskEntity task, String key, String target) {
        return conflicts(task, key, target) || moveScopes.getOrDefault(task.getId(), List.of()).stream()
                .anyMatch(path -> overlaps(path, key) || overlaps(path, target));
    }

    private static boolean isMove(Operation operation) {
        return operation == Operation.MOVE || operation == Operation.RENAME;
    }

    private boolean nativeFile(Endpoint primary, Endpoint replica, Operation operation, String source,
                               PathState target, boolean moves) {
        if (target.directory() || normalized(source).equals(normalized(target.key()))
                || !replica.provider().supportsAtomicNamespaceOps(replica.bucket())) {
            return false;
        }
        // 从当前主端目标取指纹；副本源不匹配时，绝不能拿它当作复制材料。
        var expected = StorageReplicaTransfer.fingerprint(primary.provider(), primary.bucket(), target.key(), target.stat());
        if (StorageReplicaTransfer.matches(replica.provider(), replica.bucket(), target.key(), expected, true)) {
            requireUnchanged(primary, target);
            return true;
        }
        if (describe(replica, target.key()) != null || (moves && describe(primary, source) != null)
                || !StorageReplicaTransfer.matches(replica.provider(), replica.bucket(), source, expected, true)) {
            return false;
        }
        try {
            switch (operation) {
                case COPY -> replica.provider().copyObject(replica.bucket(), source, replica.bucket(), target.key());
                case MOVE -> replica.provider().moveObject(replica.bucket(), source, replica.bucket(), target.key());
                case RENAME -> replica.provider().renameObject(replica.bucket(), source, target.key());
                default -> throw new IllegalStateException("不是命名空间操作");
            }
        } catch (StorageException | UnsupportedOperationException e) {
            return false;
        }
        if (!StorageReplicaTransfer.matches(replica.provider(), replica.bucket(), target.key(), expected, true)) {
            return false;
        }
        requireUnchanged(primary, target);
        // 原生移动之后主源若被并发重建，补回新的主态而不是继续清理。
        if (moves && describe(primary, source) != null) {
            syncCurrent(primary, replica, source, true, true, null);
        }
        return true;
    }

    private PathState syncCurrent(Endpoint primary, Endpoint replica, String key, boolean tree, boolean readBack,
                                  StorageReplicationTaskEntity expected) {
        PathState state = describe(primary, key);
        if (state == null || (expected != null && !matchesExpected(primary, state, expected))) {
            return null;
        }
        try {
            if (!state.directory()) {
                copyFile(primary, replica, state.key(), state.stat(), readBack);
            } else {
                putDirectory(replica, state.key(), state.stat());
                if (tree) {
                    for (StorageObjectSummary child : state.children()) {
                        if (child.objectName().equals(state.key())) {
                            continue;
                        }
                        if (child.dir() || child.objectName().endsWith("/")) {
                            if (child.size() != 0) {
                                throw new StorageException("无法复制有数据的目录标记");
                            }
                            putDirectory(replica, asDirectory(child.objectName()), null);
                        } else {
                            copyFile(primary, replica, child.objectName(),
                                    primary.provider().statObject(primary.bucket(), child.objectName()), readBack);
                        }
                    }
                }
            }
            requireUnchanged(primary, state);
            return state;
        } catch (RuntimeException failure) {
            cleanupDisappearedTarget(primary, replica, key, failure);
            throw failure;
        }
    }

    private void cleanupDisappearedTarget(Endpoint primary, Endpoint replica, String key, RuntimeException failure) {
        try {
            // 上传时若主端被删除，避免刚写的旧副本继续存在。
            eraseIfPrimaryAbsent(primary, replica, key, false);
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private static boolean matchesExpected(Endpoint primary, PathState state, StorageReplicationTaskEntity task) {
        Long size = task.getExpectedSize();
        String sha = task.getExpectedSha256();
        long currentSize = state.stat() == null ? 0 : state.stat().size();
        if (size != null && size != currentSize) {
            return false;
        }
        return sha == null || (!state.directory() && StorageReplicaTransfer.fingerprint(
                primary.provider(), primary.bucket(), state.key(), state.stat()).sha256().equalsIgnoreCase(sha));
    }

    private void copyFile(Endpoint primary, Endpoint replica, String key, StorageObjectStat stat, boolean readBack) {
        StorageReplicaTransfer.copyFile(primary.provider(), primary.bucket(), key, stat, replica.provider(), replica.bucket(),
                key, properties, readBack);
    }

    private static void putDirectory(Endpoint replica, String key, StorageObjectStat stat) {
        if (stat != null && stat.size() != 0) {
            throw new StorageException("无法复制有数据的目录标记");
        }
        StorageReplicaTransfer.putDirectory(replica.provider(), replica.bucket(), key);
    }

    private void eraseIfPrimaryAbsent(Endpoint primary, Endpoint replica, String key) {
        eraseIfPrimaryAbsent(primary, replica, key, true);
    }

    private void eraseIfPrimaryAbsent(Endpoint primary, Endpoint replica, String key, boolean restoreConcurrentWrite) {
        requirePrimaryBucket(primary);
        if (describe(primary, key) != null) {
            return;
        }
        PathState stale = describe(replica, key);
        if (stale == null) {
            return;
        }
        // 当物理目录不存在或主区不能确认时绝不清副本，避免灾后空盘丢失唯一拷贝。
        requirePrimaryBucket(primary);
        if (describe(primary, key) != null) {
            return;
        }
        if (stale.directory()) {
            stale.children().stream().map(StorageObjectSummary::objectName).filter(child -> !child.equals(stale.key()))
                    .sorted(Comparator.comparingInt(String::length).reversed()).forEach(child -> deleteOne(replica, child));
        }
        deleteOne(replica, stale.key());
        requirePrimaryBucket(primary);
        if (describe(primary, key) != null) {
            if (restoreConcurrentWrite) {
                syncCurrent(primary, replica, key, true, true, null);
            }
        } else if (describe(replica, key) != null) {
            throw new StorageException("副本删除结果未确认");
        }
    }

    private static void deleteOne(Endpoint replica, String key) {
        try {
            replica.provider().deleteObject(replica.bucket(), key);
        } catch (StorageObjectNotFoundException ignored) {
            // 删除必须可重放。
        }
    }

    private static PathState describe(Endpoint endpoint, String key) {
        StorageObjectStat stat = StorageReplicaTransfer.statOrNull(endpoint.provider(), endpoint.bucket(), key);
        if (stat != null && !endpoint.provider().isDirectory(endpoint.bucket(), key)) {
            return new PathState(key, stat, List.of(), false);
        }
        String prefix = asDirectory(key);
        if (stat == null && !prefix.equals(key)) {
            stat = StorageReplicaTransfer.statOrNull(endpoint.provider(), endpoint.bucket(), prefix);
        }
        var children = endpoint.provider().listObjects(endpoint.bucket(), prefix, true).stream()
                .filter(child -> child.objectName().startsWith(prefix))
                .sorted(Comparator.comparing(StorageObjectSummary::objectName)).toList();
        if (stat != null && !stat.objectName().equals(prefix)) {
            stat = new StorageObjectStat(prefix, stat.size(), stat.contentType(), stat.etag(), stat.lastModified(), stat.sha256());
        }
        return stat == null && children.isEmpty() ? null : new PathState(prefix, stat, children, true);
    }

    private static void requirePrimaryBucket(Endpoint endpoint) {
        if (!endpoint.provider().bucketExists(endpoint.bucket())) {
            throw new StorageException("无法确认主区存在，未修改副本数据");
        }
    }

    private static void requireUnchanged(Endpoint primary, PathState before) {
        requireUnchanged(primary, before.key(), before);
    }

    private static void requireUnchanged(Endpoint primary, String key, PathState before) {
        requirePrimaryBucket(primary);
        if (!Objects.equals(before, describe(primary, key))) {
            throw new StorageException("复制期间主路径已变化");
        }
    }

    private static boolean conflicts(StorageReplicationTaskEntity task, String objectKey, String targetKey) {
        return overlaps(task.getObjectKey(), objectKey) || overlaps(task.getTargetKey(), objectKey)
                || overlaps(task.getObjectKey(), targetKey) || overlaps(task.getTargetKey(), targetKey);
    }

    private static boolean overlaps(String first, String second) {
        return covers(first, second) || covers(second, first);
    }

    private static boolean covers(String parent, String child) {
        if (parent == null || child == null) {
            return false;
        }
        String prefix = normalized(parent);
        String path = normalized(child);
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    private static String normalized(String key) {
        int end = key.length();
        while (end > 0 && key.charAt(end - 1) == '/') {
            end--;
        }
        return key.substring(0, end);
    }

    private static String asDirectory(String key) {
        return normalized(key) + "/";
    }

    private static void validate(Operation operation, String key, String target) {
        Objects.requireNonNull(operation, "复制操作不能为空");
        boolean namespace = operation == Operation.COPY || operation == Operation.MOVE || operation == Operation.RENAME;
        if (key == null || normalized(key).isBlank()
                || (namespace ? target == null || normalized(target).isBlank() : target != null)) {
            throw new IllegalArgumentException("复制操作路径不合法");
        }
    }

    public <T> T mutate(String zoneId, Supplier<T> operation) {
        return mutate(List.of(zoneId), operation);
    }

    public <T> T mutate(String sourceZoneId, String targetZoneId, Supplier<T> operation) {
        return mutate(List.of(sourceZoneId, targetZoneId), operation);
    }

    public <T> T mutate(Collection<String> zoneIds, Supplier<T> operation) {
        if (!properties.isEnabled()) {
            return operation.get();
        }
        List<Lock> locks = zoneIds.stream().mapToInt(StorageReplicationEngine::stripe).distinct().sorted()
                .mapToObj(index -> (Lock) primaryLocks[index].readLock()).toList();
        locks.forEach(Lock::lock);
        try {
            return operation.get();
        } finally {
            for (int i = locks.size() - 1; i >= 0; i--) {
                locks.get(i).unlock();
            }
        }
    }

    public <T> T withPrimaryMaintenance(String zoneId, Supplier<T> operation) {
        return withLock(primaryLocks[stripe(zoneId)].writeLock(), operation);
    }

    public <T> T withReplicaMaintenance(String zoneId, Supplier<T> operation) {
        return withLock(maintenanceLocks[stripe(zoneId)].writeLock(), operation);
    }

    public <T> T withTopologyChange(Supplier<T> operation) {
        return withLock(topology, operation);
    }

    /** 必须独立提交，保证回迁开始写主前已关闭该区的复制消费，进程重启也不会打开。 */
    public void setRecoveryIncomplete(String zoneId, boolean incomplete) {
        transaction.executeWithoutResult(status -> {
            int updated = replicas.saveRecoveryIncomplete(zoneId, incomplete);
            if (incomplete && updated == 0) {
                throw new StorageException("无副本可用于持久化回迁保护");
            }
        });
    }

    public boolean isRecoveryIncomplete(String zoneId) {
        return replicas.existsByZoneIdAndRecoveryIncompleteTrue(zoneId);
    }

    private static <T> T withLock(Lock lock, Supplier<T> operation) {
        lock.lock();
        try {
            return operation.get();
        } finally {
            lock.unlock();
        }
    }

    private static ReentrantReadWriteLock[] newLocks() {
        ReentrantReadWriteLock[] locks = new ReentrantReadWriteLock[LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantReadWriteLock(true);
        }
        return locks;
    }

    private static int stripe(String zoneId) {
        return Math.floorMod(zoneId.hashCode(), LOCK_STRIPES);
    }

    private record Claim(StorageReplicationTaskEntity task, Lock maintenance, boolean probe) {
    }

    private record PendingResult(String taskId, String replicaId, Status status, int attempts, Long retryAt,
                                 long finishedAt, String error) {
    }

    private record Endpoint(ObjectStorageProvider provider, String bucket) {
    }

    private record PathState(String key, StorageObjectStat stat, List<StorageObjectSummary> children, boolean directory) {
    }

    private record MoveChain(List<String> paths, boolean broken, boolean followedByDelete) {
    }

    private static final class UnconfirmedMoveException extends StorageException {
        private final boolean followedByDelete;

        private UnconfirmedMoveException(boolean followedByDelete) {
            super("未确认移动最终目标，保留原副本");
            this.followedByDelete = followedByDelete;
        }
    }

    private static final class Circuit {
        private int failures;
        private long openUntil;
        private boolean probe;
    }
}
