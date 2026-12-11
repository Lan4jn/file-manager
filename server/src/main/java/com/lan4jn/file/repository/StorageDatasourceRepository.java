package com.lan4jn.file.repository;

import com.lan4jn.file.entity.StorageDatasourceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface StorageDatasourceRepository extends JpaRepository<StorageDatasourceEntity, String> {

    boolean existsByNameAndIdNot(String name, String id);

    List<StorageDatasourceEntity> findAllByDefaultSourceTrue();
}
