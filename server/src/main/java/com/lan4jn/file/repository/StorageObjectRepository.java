package com.lan4jn.file.repository;

import com.lan4jn.file.entity.StorageObjectEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface StorageObjectRepository extends JpaRepository<StorageObjectEntity, String> {

    Optional<StorageObjectEntity> findByBucketNameAndObjectKey(String bucketName, String objectKey);

    Optional<StorageObjectEntity> findByBucketNameAndObjectKeyAndStatus(String bucketName, String objectKey,
                                                                       String status);

    List<StorageObjectEntity> findAllByBucketNameAndStatus(String bucketName, String status);

    List<StorageObjectEntity> findAllByBucketNameAndStatusAndParentPrefix(String bucketName, String status,
                                                                         String parentPrefix);

    /** Matches the literal prefix, including any SQL wildcard characters. */
    default List<StorageObjectEntity> findAllByBucketNameAndStatusAndObjectKeyPrefix(
            String bucketName, String status, String objectKeyPrefix) {
        if (objectKeyPrefix.isEmpty()) {
            return findAllByBucketNameAndStatus(bucketName, status);
        }
        // Keep the application match exact even if the target database uses a loose collation.
        return findPrefixCandidates(bucketName, status, objectKeyPrefix).stream()
                .filter(object -> object.getObjectKey().startsWith(objectKeyPrefix))
                .toList();
    }

    @Query("""
            select o from StorageObjectEntity o
            where o.bucketName = :bucketName and o.status = :status
              and locate(:objectKeyPrefix, o.objectKey) = 1
            """)
    List<StorageObjectEntity> findPrefixCandidates(@Param("bucketName") String bucketName,
                                                   @Param("status") String status,
                                                   @Param("objectKeyPrefix") String objectKeyPrefix);

    @Query("select distinct o.bucketName from StorageObjectEntity o where o.status = :status")
    List<String> findBucketNamesByStatus(@Param("status") String status);

    @Query("""
            select o from StorageObjectEntity o where o.status = :status and o.bucketName in :bucketNames
              and (:query is null or locate(lower(:query), lower(o.originalKey)) > 0)
            """)
    Page<StorageObjectEntity> findTrashPage(@Param("status") String status,
                                            @Param("bucketNames") Collection<String> bucketNames,
                                            @Param("query") String query, Pageable pageable);

    @Query("""
            select count(o), coalesce(sum(o.plainSize), 0), coalesce(sum(o.storedSize), 0) from StorageObjectEntity o
            where o.status = :status and o.bucketName in :bucketNames
            """)
    List<Object[]> trashTotals(@Param("status") String status, @Param("bucketNames") Collection<String> bucketNames);

    @Query("""
            select count(o), coalesce(sum(o.plainSize), 0), coalesce(sum(o.storedSize), 0) from StorageObjectEntity o
            where o.status = :status
            """)
    List<Object[]> trashTotals(@Param("status") String status);

    List<StorageObjectEntity> findAllByIdInAndStatus(Collection<String> ids, String status);

    List<StorageObjectEntity> findAllByBucketNameInAndStatus(Collection<String> bucketNames, String status);

    List<StorageObjectEntity> findAllByBucketNameAndStatusAndTrashBatchId(String bucketName, String status,
                                                                        String trashBatchId);

    List<StorageObjectEntity> findAllByStatusAndExpireAtLessThanEqual(String status, Long now);

    List<StorageObjectEntity> findByStatusAndExpireAtLessThanEqualOrderByExpireAtAscIdAsc(
            String status, long expireAt, Pageable pageable);

    @Query("""
            select o from StorageObjectEntity o
            where o.status = :status and o.expireAt <= :expireAt
              and exists (select b.bucketName from StorageBucketEntity b where b.bucketName = o.bucketName
                and ((:datasourceId is null and b.datasourceId is null) or b.datasourceId = :datasourceId))
            order by o.expireAt asc, o.id asc
            """)
    List<StorageObjectEntity> findExpiredTrashInScope(@Param("status") String status,
                                                     @Param("expireAt") long expireAt,
                                                     @Param("datasourceId") String datasourceId,
                                                     Pageable pageable);

    @Query("""
            select count(o) from StorageObjectEntity o
            where o.status = 'TRASHED'
              and exists (select b.bucketName from StorageBucketEntity b where b.bucketName = o.bucketName
                and ((:datasourceId is null and b.datasourceId is null) or b.datasourceId = :datasourceId))
            """)
    long countTrashInScope(@Param("datasourceId") String datasourceId);

    long countByBlobId(String blobId);
}
