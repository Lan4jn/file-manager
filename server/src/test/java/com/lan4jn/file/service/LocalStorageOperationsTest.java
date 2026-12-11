package com.lan4jn.file.service;

import com.lan4jn.file.storage.fs.RawFsStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class LocalStorageOperationsTest {
    @TempDir Path root;

    @Test
    void rejectsManagedOperationsWhenTheBusinessProviderIsNotRouted() {
        var provider = new RawFsStorageProvider(root, false, 0, 7);
        provider.createBucket("legacy-bucket");
        var operations = new LocalStorageOperations(null, new BucketService(provider), null,
                mock(OperationLogService.class), null, null);

        assertThatThrownBy(() -> operations.datasource(StorageDatasourceAdminService::listDatasources))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("未启用文件区路由");
        assertThatThrownBy(operations::listZones).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未启用文件区路由");
        assertThatThrownBy(() -> operations.deleteZone("legacy-bucket", false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("未启用文件区路由");
        assertThatThrownBy(operations::replicationOverview).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未启用文件区路由");
        assertThat(provider.bucketExists("legacy-bucket")).isTrue();
    }
}
