package com.lan4jn.file.controller;

import com.lan4jn.file.common.GlobalExceptionHandler;
import com.lan4jn.file.config.JwtAuthenticationFilter;
import com.lan4jn.file.config.SecurityConfig;
import com.lan4jn.file.config.Sha512PasswordEncoder;
import com.lan4jn.file.rbac.PermissionCodes;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.TransferUploadSessionRepository;
import com.lan4jn.file.service.BearerIdentityService;
import com.lan4jn.file.service.ConfigService;
import com.lan4jn.file.service.FileService;
import com.lan4jn.file.service.FileTransferService;
import com.lan4jn.file.service.OperationLogService;
import com.lan4jn.file.service.PermissionAssertService;
import com.lan4jn.file.service.PermissionResolverService;
import com.lan4jn.file.service.PermissionSnapshot;
import com.lan4jn.file.service.StorageDatasourceAdminService;
import com.lan4jn.file.service.StorageHealthService;
import com.lan4jn.file.service.StorageTrashService;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.userdetails.User;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest
@ContextConfiguration(classes = StorageAdminControllerTest.StorageTestConfiguration.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, Sha512PasswordEncoder.class,
        GlobalExceptionHandler.class, PermissionAssertService.class, StorageHealthService.class,
        StorageTrashService.class})
class StorageAdminControllerTest {
    private static final String HEALTH = "/api/admin/storage/health";
    private static final String ADMIN = "storage-admin";
    private static final String NON_ADMIN = "storage-user";
    private static final String REMOTE_DETAIL = "https://access:secret@internal.example.invalid:9000";

    @Autowired private MockMvc mockMvc;
    @MockBean private BearerIdentityService bearerIdentity;
    @MockBean private PermissionResolverService permissions;
    @MockBean private ObjectStorageProvider provider;
    @MockBean private StorageObjectRepository objects;
    @MockBean private TransferUploadSessionRepository uploads;
    @MockBean private OperationLogService audit;
    @MockBean private ConfigService configService;
    @MockBean private FileService fileService;
    @MockBean private FileTransferService fileTransferService;
    @MockBean private StorageDatasourceAdminService datasourceAdminService;

    @DynamicPropertySource
    static void configureStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.min-free-space-bytes", () -> 1024L);
        registry.add("storage.local.encryption.active-key-id", () -> "primary-2026");
        registry.add("storage.local.encryption.master-key", () -> "master-value-private");
        registry.add("storage.local.encryption.master-key-file", () -> "key-file-path-private");
        registry.add("storage.local.encryption.key-ring.old", () -> "key-ring-value-private");
    }

    @BeforeEach
    void setUpIdentity() {
        when(bearerIdentity.resolve(ADMIN)).thenReturn(User.withUsername(ADMIN).password("unused").roles("ADMIN").build());
        when(bearerIdentity.resolve(NON_ADMIN))
                .thenReturn(User.withUsername(NON_ADMIN).password("unused").roles("USER").build());
    }

    @ParameterizedTest
    @CsvSource({
            "POST,/api/file/buckets",
            "DELETE,/api/file/buckets"
    })
    void bucketCollectionRejectsRemovedMethods(String method, String path) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN)
                        .param("bucketName", "zone-a")
                        .contentType("application/json").content("{\"bucketName\":\"zone-a\"}"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string(HttpHeaders.ALLOW, containsString("GET")))
                .andExpect(jsonPath("$.code").value(405));
        verifyNoInteractions(fileService);
    }

    @ParameterizedTest
    @CsvSource({
            "GET,/api/file/zone-datasources",
            "GET,/api/file/buckets/datasources",
            "GET,/api/admin/datasources",
            "POST,/api/admin/datasources",
            "GET,/api/admin/datasources/source-a",
            "PUT,/api/admin/datasources/source-a",
            "DELETE,/api/admin/datasources/source-a",
            "POST,/api/admin/datasources/source-a/toggle",
            "POST,/api/admin/datasources/source-a/default",
            "POST,/api/admin/datasources/test",
            "GET,/api/admin/datasources/source-a/scan-zones",
            "POST,/api/admin/datasources/source-a/import-zones"
    })
    void removedDatasourceRoutesReturnNotFound(String method, String path) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN)
                        .contentType("application/json").content("{\"enabled\":true}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
        verifyNoInteractions(fileService, datasourceAdminService);
    }

    @ParameterizedTest
    @CsvSource({
            "POST,zones/zone-a/replicas",
            "PUT,zones/zone-a/replicas/replica-a",
            "DELETE,zones/zone-a/replicas/replica-a",
            "POST,zones/zone-a/replication-tasks/retry-dead",
            "POST,zones/zone-a/reconcile",
            "POST,zones/zone-a/recover"
    })
    void replicationWritesAreNotRegisteredOnTheBusinessMvcPort(String method, String path) throws Exception {
        for (String prefix : Set.of("/internal/control/", "/agent/api/", "/api/admin/storage/")) {
            mockMvc.perform(request(HttpMethod.valueOf(method), prefix + path)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN)
                            .contentType("application/json").content("{}"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value(404));
        }
    }

    @Test
    void localControlPingIsNotRegisteredOnTheBusinessMvcPort() throws Exception {
        mockMvc.perform(get("/internal/control/ping").header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void requiresAuthentication() throws Exception {
        mockMvc.perform(get(HEALTH)).andExpect(status().isForbidden());
        verifyNoInteractions(provider, objects);
    }

    @Test
    void requiresAdminRoleEvenWithConfigPermission() throws Exception {
        when(permissions.resolveByUsername(NON_ADMIN)).thenReturn(new PermissionSnapshot(2L, NON_ADMIN, false,
                Set.of("USER"), Set.of(), Set.of(PermissionCodes.API_CONFIG_MANAGE), Map.of()));

        mockMvc.perform(authenticated(NON_ADMIN)).andExpect(status().isForbidden());
        verifyNoInteractions(provider, objects);
    }

    @Test
    void requiresConfigPermissionEvenForAdminWithConfigMenu() throws Exception {
        when(permissions.resolveByUsername(ADMIN)).thenReturn(new PermissionSnapshot(1L, ADMIN, false,
                Set.of("ADMIN"), Set.of(PermissionCodes.MENU_CONFIG), Set.of(), Map.of()));

        mockMvc.perform(authenticated(ADMIN)).andExpect(status().isForbidden());
        verifyNoInteractions(provider, objects);
    }

    @Test
    void suppressesUnexpectedPermissionStoreFailures() throws Exception {
        when(permissions.resolveByUsername(ADMIN)).thenThrow(new IllegalStateException("identity-store-secret"));

        mockMvc.perform(authenticated(ADMIN))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(content().string(not(containsString("identity-store-secret"))));
        verifyNoInteractions(provider, objects);
    }

    @ParameterizedTest
    @ValueSource(strings = {PermissionCodes.API_CONFIG_MANAGE, PermissionCodes.SYSTEM_CONFIG_ACCESS})
    void minioReturnsCompleteShapeWithoutLocalMetrics(String code) throws Exception {
        permit(false, code);
        when(provider.providerType()).thenReturn("minio");
        when(provider.healthCheck()).thenReturn(new StorageHealth("minio", true, false, "OK", null, null));

        mockMvc.perform(authenticated(ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.providerType").value("minio"))
                .andExpect(jsonPath("$.data.healthy").value(true))
                .andExpect(jsonPath("$.data.encryptionEnabled").value(false))
                .andExpect(jsonPath("$.data.activeKeyId").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.usableSpaceBytes").value(nullValue()))
                .andExpect(jsonPath("$.data.totalSpaceBytes").value(nullValue()))
                .andExpect(jsonPath("$.data.minFreeSpaceBytes").value(nullValue()))
                .andExpect(jsonPath("$.data.supportsTrash").value(false))
                .andExpect(jsonPath("$.data.trashItemCount").value(0))
                .andExpect(jsonPath("$.data.trashPlainSizeBytes").value(0))
                .andExpect(jsonPath("$.data.trashStoredSizeBytes").value(0))
                .andExpect(jsonPath("$.data.stagingFileCount").value(0))
                .andExpect(jsonPath("$.data.stagingTotalBytes").value(0))
                .andExpect(jsonPath("$.data.message").isNotEmpty());
        verifyNoInteractions(objects);
    }

    @Test
    void localReturnsSpaceEncryptionAndGlobalStatsButNoKeyMaterial() throws Exception {
        permit(true);
        when(provider.providerType()).thenReturn("local");
        when(provider.supportsTrash()).thenReturn(true);
        when(provider.healthCheck()).thenReturn(new StorageHealth("local", true, true, "OK", 2048L, 4096L, 4, 55));
        when(objects.trashTotals("TRASHED")).thenReturn(Collections.singletonList(new Object[]{2L, 12L, 58L}));

        mockMvc.perform(authenticated(ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.providerType").value("local"))
                .andExpect(jsonPath("$.data.healthy").value(true))
                .andExpect(jsonPath("$.data.encryptionEnabled").value(true))
                .andExpect(jsonPath("$.data.activeKeyId").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.usableSpaceBytes").value(2048))
                .andExpect(jsonPath("$.data.totalSpaceBytes").value(4096))
                .andExpect(jsonPath("$.data.minFreeSpaceBytes").value(1024))
                .andExpect(jsonPath("$.data.supportsTrash").value(true))
                .andExpect(jsonPath("$.data.trashItemCount").value(2))
                .andExpect(jsonPath("$.data.trashPlainSizeBytes").value(12))
                .andExpect(jsonPath("$.data.trashStoredSizeBytes").value(58))
                .andExpect(jsonPath("$.data.stagingFileCount").value(4))
                .andExpect(jsonPath("$.data.stagingTotalBytes").value(55))
                .andExpect(jsonPath("$.data.message").isNotEmpty())
                .andExpect(content().string(not(containsString("primary-2026"))))
                .andExpect(content().string(not(containsString("master-value-private"))))
                .andExpect(content().string(not(containsString("key-file-path-private"))))
                .andExpect(content().string(not(containsString("key-ring-value-private"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void suppressesRawHealthDetailsWhetherReturnedOrThrown(boolean throwsException) throws Exception {
        permit(false, PermissionCodes.API_CONFIG_MANAGE);
        when(provider.providerType()).thenReturn("minio");
        if (throwsException) {
            when(provider.healthCheck()).thenThrow(new StorageException(REMOTE_DETAIL));
        } else {
            when(provider.healthCheck()).thenReturn(new StorageHealth("minio", false, false, REMOTE_DETAIL, null, null));
        }

        mockMvc.perform(authenticated(ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.healthy").value(false))
                .andExpect(jsonPath("$.data.message").isNotEmpty())
                .andExpect(content().string(not(containsString("internal.example.invalid"))))
                .andExpect(content().string(not(containsString("access:secret"))));
    }

    @Test
    void reportsUnavailableTrashStatsWithoutLeakingDatabaseFailures() throws Exception {
        permit(false, PermissionCodes.API_CONFIG_MANAGE);
        when(provider.providerType()).thenReturn("local");
        when(provider.supportsTrash()).thenReturn(true);
        when(provider.healthCheck()).thenReturn(new StorageHealth("local", true, false, "OK", 2048L, 4096L, 4, 55));
        when(objects.trashTotals("TRASHED")).thenThrow(new IllegalStateException("database-credentials-private"));

        mockMvc.perform(authenticated(ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.healthy").value(false))
                .andExpect(jsonPath("$.data.activeKeyId").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.stagingFileCount").value(4))
                .andExpect(jsonPath("$.data.message").isNotEmpty())
                .andExpect(content().string(not(containsString("database-credentials-private"))));
    }

    private void permit(boolean superAdmin, String... codes) {
        when(permissions.resolveByUsername(ADMIN)).thenReturn(new PermissionSnapshot(1L, ADMIN, superAdmin,
                Set.of("ADMIN"), Set.of(), Set.of(codes), Map.of()));
    }

    private static MockHttpServletRequestBuilder authenticated(String token) {
        return get(HEALTH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(StorageProperties.class)
    @ComponentScan(basePackages = "com.lan4jn.file", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "com\\.lan4jn\\.file\\.(controller\\.(File|Storage.*)Controller|control\\..*Controller)"))
    static class StorageTestConfiguration {
    }
}
