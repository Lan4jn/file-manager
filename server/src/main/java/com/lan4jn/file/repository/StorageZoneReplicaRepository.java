package com.lan4jn.file.repository;

import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface StorageZoneReplicaRepository extends JpaRepository<StorageZoneReplicaEntity, String> {

    List<StorageZoneReplicaEntity> findByZoneIdOrderByPriorityAsc(String zoneId);

    List<StorageZoneReplicaEntity> findByZoneIdAndEnabledTrueOrderByPriorityAsc(String zoneId);

    List<StorageZoneReplicaEntity> findByZoneIdAndEnabledTrueOrderByPriorityAscIdAsc(String zoneId);

    Optional<StorageZoneReplicaEntity> findByZoneIdAndReplicaDatasourceId(String zoneId, String replicaDatasourceId);

    List<StorageZoneReplicaEntity> findByReplicaDatasourceId(String replicaDatasourceId);

    boolean existsByZoneId(String zoneId);

    boolean existsByReplicaDatasourceId(String replicaDatasourceId);

    boolean existsByReplicaDatasourceIdAndEnabledTrue(String replicaDatasourceId);

    boolean existsByZoneIdAndRecoveryIncompleteTrue(String zoneId);

    List<StorageZoneReplicaEntity> findByRecoveryIncompleteTrue();

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            update StorageZoneReplicaEntity replica set replica.recoveryIncomplete = :incomplete
            where replica.zoneId = :zoneId
            """)
    int saveRecoveryIncomplete(@Param("zoneId") String zoneId, @Param("incomplete") boolean incomplete);

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            update StorageZoneReplicaEntity replica
            set replica.lastSyncedAt = coalesce(:lastSyncedAt, replica.lastSyncedAt), replica.lastError = :lastError
            where replica.id = :id
            """)
    int updateSyncResult(@Param("id") String id, @Param("lastSyncedAt") Long lastSyncedAt,
                         @Param("lastError") String lastError);

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            update StorageZoneReplicaEntity replica set replica.lastVerifiedAt = :verifiedAt where replica.id = :id
            """)
    int saveVerificationTime(@Param("id") String id, @Param("verifiedAt") long verifiedAt);
}
