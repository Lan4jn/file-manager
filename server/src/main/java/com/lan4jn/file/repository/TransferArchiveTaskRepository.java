package com.lan4jn.file.repository;

import com.lan4jn.file.entity.TransferArchiveTask;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface TransferArchiveTaskRepository extends JpaRepository<TransferArchiveTask, Long> {
    Optional<TransferArchiveTask> findByIdAndOwnerUsername(Long id, String ownerUsername);

    List<TransferArchiveTask> findByStatusOrderByCreateTimeAsc(String status);

    List<TransferArchiveTask> findByArchiveLocationIsNotNullAndExpireTimeLessThanEqual(long now);

    @Query("""
            select distinct task.archiveLocation from TransferArchiveTask task
            where task.archiveLocation is not null and task.status in :statuses
            and (task.expireTime is null or task.expireTime > :now)
            """)
    List<String> findUnexpiredArchiveLocations(@Param("statuses") List<String> statuses, @Param("now") long now);

    @Modifying
    @Transactional
    @Query("""
            update TransferArchiveTask task set task.archiveLocation = null
            where task.id = :id and task.archiveLocation = :location and task.expireTime <= :now
            """)
    void clearExpiredArchiveLocation(@Param("id") Long id, @Param("location") String location, @Param("now") long now);
}
