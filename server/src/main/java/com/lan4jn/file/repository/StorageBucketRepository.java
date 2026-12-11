package com.lan4jn.file.repository;

import com.lan4jn.file.entity.StorageBucketEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface StorageBucketRepository extends JpaRepository<StorageBucketEntity, String> {

    Optional<StorageBucketEntity> findByBucketNameAndStatus(String bucketName, String status);

    List<StorageBucketEntity> findAllByStatus(String status);

    // A null datasourceId selects legacy buckets (IS NULL in the derived query).
    List<StorageBucketEntity> findAllByDatasourceId(String datasourceId);

    boolean existsByDatasourceId(String datasourceId);
}
