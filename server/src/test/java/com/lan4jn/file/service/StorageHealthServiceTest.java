package com.lan4jn.file.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.dto.DatasourceHealthDTO;
import com.lan4jn.file.dto.StorageHealthDTO;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry.ManagedDatasource;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StorageHealthServiceTest {

    @Test
    void isolatesFailedProbesAndNeverSerializesBackendErrorOrConfiguration() throws Exception {
        DynamicStorageRegistry registry = mock(DynamicStorageRegistry.class);
        StorageZoneRepository zones = mock(StorageZoneRepository.class);
        ObjectStorageProvider disk = mock(ObjectStorageProvider.class);
        ObjectStorageProvider minio = mock(ObjectStorageProvider.class);
        StorageDatasourceConfigCodec config = mock(StorageDatasourceConfigCodec.class);
        StorageTrashService trash = mock(StorageTrashService.class);
        when(disk.healthCheck()).thenReturn(new StorageHealth("fs", true, false, "OK", 40L, 100L));
        when(minio.healthCheck()).thenThrow(new IllegalStateException("secret-from-remote-error"));
        when(registry.listManagedDatasources()).thenReturn(List.of(
                new ManagedDatasource(source("disk", "FS", true, true), disk, null),
                new ManagedDatasource(source("s3", "MINIO", true, false), minio, null),
                new ManagedDatasource(source("disabled", "MINIO", false, false), null, null),
                new ManagedDatasource(source("offline", "MINIO", true, false), null, "persisted-secret-error")));
        when(zones.countByDatasourceId("disk")).thenReturn(2L);
        var beans = new StaticListableBeanFactory(Map.of("registry", registry, "zones", zones, "config", config));
        StorageHealthService service = new StorageHealthService(new ZoneRoutingStorageProvider(registry, zones),
                new StorageProperties(), trash, beans.getBeanProvider(DynamicStorageRegistry.class),
                beans.getBeanProvider(StorageZoneRepository.class), beans.getBeanProvider(StorageDatasourceConfigCodec.class));

        StorageHealthDTO health = service.getHealth();

        assertThat(health.providerType()).isEqualTo("router");
        assertThat(health.healthy()).isFalse();
        assertThat(health.usableSpaceBytes()).isEqualTo(40L);
        assertThat(health.datasources()).extracting(DatasourceHealthDTO::id)
                .containsExactly("disk", "s3", "disabled", "offline");
        assertThat(health.datasources()).extracting(DatasourceHealthDTO::healthy)
                .containsExactly(true, false, false, false);
        assertThat(health.datasources().get(0).zoneCount()).isEqualTo(2);
        assertThat(new ObjectMapper().writeValueAsString(health)).doesNotContain(
                "secret-from-config", "secret-from-remote-error", "persisted-secret-error", "secretKey", "configJson");
    }

    private static StorageDatasourceEntity source(String id, String type, boolean enabled, boolean defaultSource) {
        StorageDatasourceEntity result = new StorageDatasourceEntity();
        result.setId(id);
        result.setName(id);
        result.setType(type);
        result.setEnabled(enabled);
        result.setDefaultSource(defaultSource);
        result.setReadOnly(!enabled);
        result.setConfigJson("{\"secretKey\":\"secret-from-config\"}");
        return result;
    }
}
