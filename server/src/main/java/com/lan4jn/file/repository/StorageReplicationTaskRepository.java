package com.lan4jn.file.repository;

import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

@Repository
public interface StorageReplicationTaskRepository extends JpaRepository<StorageReplicationTaskEntity, String> {

    Page<StorageReplicationTaskEntity> findByZoneId(String zoneId, Pageable pageable);

    Page<StorageReplicationTaskEntity> findByZoneIdAndStatus(String zoneId, Status status, Pageable pageable);

    List<StorageReplicationTaskEntity> findByZoneIdAndStatus(String zoneId, Status status);

    List<StorageReplicationTaskEntity> findByZoneIdAndStatusIn(String zoneId, Collection<Status> statuses);

    List<StorageReplicationTaskEntity> findByZoneIdAndOperationInAndStatusIn(
            String zoneId, Collection<Operation> operations, Collection<Status> statuses);

    boolean existsByZoneIdAndObjectKeyInAndOperationInAndStatusIn(
            String zoneId, Collection<String> objectKeys, Collection<Operation> operations, Collection<Status> statuses);

    List<StorageReplicationTaskEntity> findByReplicaIdAndStatusIn(String replicaId, Collection<Status> statuses);

    List<StorageReplicationTaskEntity> findByReplicaIdAndStatusInOrderByCreateTimeAscIdAsc(
            String replicaId, Collection<Status> statuses);

    List<StorageReplicationTaskEntity> findByStatusInAndNextRetryAtLessThanEqualOrderByCreateTimeAscIdAsc(
            Collection<Status> statuses, Long now, Pageable pageable);

    @Transactional
    void deleteByReplicaId(String replicaId);

    long countByStatus(Status status);

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            update StorageReplicationTaskEntity task set task.status = :nextStatus, task.updateTime = :updateTime
            where task.id = :id and task.status = :expectedStatus
            """)
    int transition(@Param("id") String id, @Param("expectedStatus") Status expectedStatus,
                   @Param("nextStatus") Status nextStatus, @Param("updateTime") Long updateTime);

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            update StorageReplicationTaskEntity task
            set task.status = :toStatus, task.nextRetryAt = :now, task.updateTime = :now
            where task.status = :fromStatus
            """)
    int recoverRunning(@Param("fromStatus") Status fromStatus, @Param("toStatus") Status toStatus,
                       @Param("now") Long now);

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            update StorageReplicationTaskEntity task
            set task.status = :nextStatus, task.retryCount = :retryCount, task.nextRetryAt = :nextRetryAt,
                task.updateTime = :updateTime, task.lastError = :lastError
            where task.id = :id and task.status = :expectedStatus
            """)
    int updateResult(@Param("id") String id, @Param("expectedStatus") Status expectedStatus,
                     @Param("nextStatus") Status nextStatus, @Param("retryCount") int retryCount,
                     @Param("nextRetryAt") Long nextRetryAt, @Param("updateTime") Long updateTime,
                     @Param("lastError") String lastError);
}
