package com.lan4jn.file.repository;

import com.lan4jn.file.entity.StorageZoneEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface StorageZoneRepository extends JpaRepository<StorageZoneEntity, String> {

    Optional<StorageZoneEntity> findByDatasourceIdAndPhysicalName(String datasourceId, String physicalName);

    List<StorageZoneEntity> findAllByDatasourceId(String datasourceId);

    long countByDatasourceId(String datasourceId);

    boolean existsByDatasourceIdAndNameAndIdNot(String datasourceId, String name, String id);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update StorageZoneEntity z
               set z.name = :name, z.description = :description, z.readOnly = :readOnly, z.updateTime = :updateTime
             where z.id = :id
            """)
    int updateMetadata(String id, String name, String description, boolean readOnly, long updateTime);
}
