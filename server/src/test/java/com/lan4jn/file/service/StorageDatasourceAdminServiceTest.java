package com.lan4jn.file.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.dto.ImportZonesRequest;
import com.lan4jn.file.dto.ImportZonesRequest.ImportZoneItem;
import com.lan4jn.file.dto.ScannedPhysicalZoneDTO;
import com.lan4jn.file.dto.StorageDatasourceSaveRequest;
import com.lan4jn.file.dto.StorageDatasourceTestRequest;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.rbac.PermissionCodes;
import com.lan4jn.file.repository.OperationLogRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.StorageConfiguration;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = StorageDatasourceAdminServiceTest.Config.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class StorageDatasourceAdminServiceTest {
    private static final String ENV_ACCESS = "resolved-access-for-test";
    private static final String FILE_SECRET = "resolved-secret-for-test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(new byte[32]);

    @TempDir
    static Path database;
    @TempDir
    Path roots;

    @Autowired
    StorageDatasourceAdminService service;
    @Autowired
    DynamicStorageRegistry registry;
    @Autowired
    ZoneRoutingStorageProvider routing;
    @Autowired
    StorageDatasourceRepository sources;
    @Autowired
    StorageZoneRepository zones;
    @Autowired
    OperationLogRepository audit;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    StorageSecretProtector protector;
    @MockBean
    PermissionResolverService permissions;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {StorageDatasourceEntity.class, OperationLog.class})
    @EnableJpaRepositories(basePackageClasses = StorageDatasourceRepository.class)
    @Import({DynamicStorageRegistry.class, StorageDatasourceConfigCodec.class, StorageConfiguration.class,
            StorageDatasourceAdminService.class, OperationLogService.class, PermissionAssertService.class})
    static class Config {
        @Bean
        StorageSecretProtector storageSecretProtector() {
            return new StorageSecretProtector("stage3-sqlite-only-test", Map.of("TEST_ACCESS", ENV_ACCESS)::get);
        }
    }

    @DynamicPropertySource
    static void isolatedSqlite(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + database.resolve("datasource-admin.db"));
        properties.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        properties.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        properties.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        properties.add("spring.sql.init.mode", () -> "never");
        properties.add("storage.type", () -> "fs");
        properties.add("storage.routing.enabled", () -> "true");
    }

    @BeforeEach
    void prepare() throws Exception {
        zones.deleteAllInBatch();
        sources.deleteAllInBatch();
        audit.deleteAllInBatch();
        var initial = new StorageDatasourceEntity();
        initial.setId("default");
        initial.setName("default");
        initial.setType("FS");
        initial.setEnabled(true);
        initial.setDefaultSource(true);
        initial.setConfigJson(mapper.createObjectNode()
                .put("rootDir", Files.createDirectories(database.resolve("legacy-root")).toString())
                .put("minFreeSpaceBytes", 0).toString());
        sources.saveAndFlush(initial);
        registry.reloadAll();
        authenticate(Set.of("ADMIN"), Set.of(PermissionCodes.API_DATASOURCE_MANAGE), false);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void managesDefaultsAndUpdatesTheLiveRegistryAfterCommit() throws Exception {
        Path root = Files.createDirectory(roots.resolve("first"));
        var first = service.createDatasource(fs("First", root));
        assertThat(first.healthy()).isTrue();
        assertThat(first.config()).containsEntry("rootDir", root.toString());
        assertThat(registry.getProvider(first.id()).providerType()).isEqualTo("fs");
        assertThatThrownBy(() -> service.createDatasource(fs("First", root))).hasMessageContaining("名称");
        assertThat(service.setDefaultDatasource(first.id()).defaultSource()).isTrue();
        assertThat(registry.getManagedDatasource("default").entity().isDefaultSource()).isFalse();
        var invalid = fs("First", root);
        invalid.setDefaultSource(false);
        assertThatThrownBy(() -> service.updateDatasource(first.id(), invalid)).hasMessageContaining("默认");
        assertThatThrownBy(() -> service.toggleDatasource(first.id(), false)).hasMessageContaining("默认");
        assertThatThrownBy(() -> service.deleteDatasource(first.id())).hasMessageContaining("默认");
        service.setDefaultDatasource("default");
        assertThat(service.updateDatasource(first.id(), fs("Renamed", root)).name()).isEqualTo("Renamed");
        assertThat(registry.getManagedDatasource(first.id()).entity().getName()).isEqualTo("Renamed");
        assertThat(service.toggleDatasource(first.id(), false).healthy()).isFalse();
        assertThatThrownBy(() -> registry.getProvider(first.id())).isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> service.setDefaultDatasource(first.id())).hasMessageContaining("启用");
        assertThat(service.toggleDatasource(first.id(), true).enabled()).isTrue();
        service.deleteDatasource(first.id());
        assertThat(service.listDatasources()).extracting(source -> source.id()).containsExactly("default");
        assertThatThrownBy(() -> registry.getManagedDatasource(first.id())).isInstanceOf(StorageException.class);
        assertThat(audit.findAll()).extracting(OperationLog::getAction)
                .contains("CREATE", "UPDATE", "TOGGLE", "DEFAULT", "DELETE", "LIST");
    }

    @Test
    void masksStoredMinioSecretsAndUsesPlaintextOrReferencesInConnectionProbes() throws Exception {
        var failLocation = new AtomicBoolean();
        HttpServer minio = minio(failLocation);
        try {
            String endpoint = "http://127.0.0.1:" + minio.getAddress().getPort();
            Path file = Files.writeString(roots.resolve("credentials.txt"), FILE_SECRET + "\nunused");
            Map<String, Object> refs = Map.of("endpoint", endpoint, "accessKey", "env:TEST_ACCESS",
                    "secretKey", "file:" + file);
            assertThat(service.testConnection(testRequest(null, "MINIO", refs)).healthy()).isTrue();
            assertThat(sources.count()).isEqualTo(1);
            var created = service.createDatasource(request("Credential store", "MINIO", Map.of("endpoint", endpoint,
                    "accessKey", "test-plaintext-access", "secretKey", "test-plaintext-secret")));
            String stored = sources.findById(created.id()).orElseThrow().getConfigJson();
            assertThat(stored).contains("enc:v1:").doesNotContain("test-plaintext");
            assertThat(protector.resolve(mapper.readTree(stored).get("secretKey").asText()))
                    .isEqualTo("test-plaintext-secret");
            assertThat(created.config()).containsEntry("accessKeyDisplay", "******")
                    .containsEntry("secretKeyDisplay", "******").containsEntry("secretKeyConfigured", true)
                    .doesNotContainKeys("accessKey", "secretKey", "keyRing");
            assertThat(mapper.writeValueAsString(created)).doesNotContain("test-plaintext", "enc:v1:");
            service.updateDatasource(created.id(), request("Changed", "MINIO",
                    Map.of("accessKey", "******", "secretKey", " ")));
            assertThat(sources.findById(created.id()).orElseThrow().getConfigJson()).isEqualTo(stored);
            assertThat(service.testConnection(testRequest(created.id(), null, Map.of())).healthy()).isTrue();
            assertThatThrownBy(() -> service.testConnection(testRequest(created.id(), null,
                    Map.of("endpoint", "http://127.0.0.1:1"))))
                    .hasMessageContaining("重新填写访问凭据");
            service.updateDatasource(created.id(), request("References", "MINIO", refs));
            assertThat(sources.findById(created.id()).orElseThrow().getConfigJson())
                    .contains("env:TEST_ACCESS", "file:").doesNotContain(FILE_SECRET, ENV_ACCESS);
            assertThat(mapper.writeValueAsString(service.getDatasource(created.id())))
                    .doesNotContain(FILE_SECRET, ENV_ACCESS);
            var failed = service.testConnection(testRequest(created.id(), null,
                    Map.of("secretKey", "env:MISSING_TEST_SECRET")));
            assertThat(failed.healthy()).isFalse();
            assertThat(failed.message()).doesNotContain("MISSING_TEST_SECRET", FILE_SECRET, "Exception");
            assertThat(service.scanPhysicalZones(created.id())).containsExactly(
                    new ScannedPhysicalZoneDTO("existing-bucket", false, null, "existing-bucket"));
            assertThat(service.importPhysicalZones(created.id(), new ImportZonesRequest(List.of(
                    new ImportZoneItem("existing-bucket", "Existing MinIO", null, true)))))
                    .singleElement().satisfies(zone -> {
                        assertThat(zone.getDisplayName()).isEqualTo("Existing MinIO");
                        assertThat(zone.getDatasourceType()).isEqualTo("MINIO");
                    });
            failLocation.set(true);
            assertThatThrownBy(() -> service.importPhysicalZones(created.id(), new ImportZonesRequest(List.of(
                    new ImportZoneItem("other-bucket", "Other", null, false)))))
                    .hasMessageContaining("无法检查要导入的物理名称")
                    .hasMessageNotContaining(FILE_SECRET)
                    .hasNoCause();
        } finally {
            minio.stop(0);
        }
    }

    @Test
    void scansAndImportsExistingDirectoriesAtomicallyWithUniqueZoneIds() throws Exception {
        Path firstRoot = Files.createDirectory(roots.resolve("first-root"));
        Path secondRoot = Files.createDirectory(roots.resolve("second-root"));
        Path existing = Files.createDirectory(firstRoot.resolve("existing"));
        Files.writeString(existing.resolve("hello.txt"), "already on disk");
        var firstRequest = fs("Source One", firstRoot);
        firstRequest.setReadOnly(true);
        var first = service.createDatasource(firstRequest);
        var second = service.createDatasource(fs("Source Two", secondRoot));
        assertThat(service.scanPhysicalZones(first.id())).containsExactly(
                new ScannedPhysicalZoneDTO("existing", false, null, "existing"));
        var item = new ImportZoneItem("existing", "Same display", "Already on disk", false);
        var invalid = new ImportZoneItem("missing", "Missing", null, false);
        assertThatThrownBy(() -> service.importPhysicalZones(first.id(), new ImportZonesRequest(List.of(item, invalid))))
                .hasMessageContaining("物理");
        assertThat(zones.countByDatasourceId(first.id())).isZero();
        var imported = service.importPhysicalZones(first.id(), new ImportZonesRequest(List.of(item))).get(0);
        var created = routing.createZone(second.id(), "Same display", "existing", null, false);
        assertThat(imported.getName()).isEqualTo(imported.getZoneId()).isNotEqualTo(created.getId());
        assertThat(imported.getDatasourceName()).isEqualTo("Source One");
        assertThat(service.getDatasource(first.id()).zoneCount()).isEqualTo(1);
        assertThat(service.scanPhysicalZones(first.id())).containsExactly(
                new ScannedPhysicalZoneDTO("existing", true, imported.getZoneId(), "Same display"));
        try (var data = routing.getObject(imported.getZoneId(), "hello.txt", null, null)) {
            assertThat(new String(data.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("already on disk");
        }
        assertThatThrownBy(() -> service.deleteDatasource(first.id())).hasMessageContaining("文件区");
    }

    @Test
    void doesNotDeleteDisabledDatasourceWithUnregisteredTrashOrExposeMasterKey() throws Exception {
        Path root = Files.createDirectory(roots.resolve("encrypted"));
        Path file = Files.writeString(roots.resolve("master.txt"), MASTER_KEY);
        var created = service.createDatasource(request("Encrypted", "LOCAL_ENCRYPTED", Map.of(
                "rootDir", root.toString(), "minFreeSpaceBytes", 0, "masterKeyFile", file.toString())));
        assertThat(created.healthy()).isTrue();
        assertThat(created.config()).containsEntry("masterKeyConfigured", true)
                .doesNotContainKeys("masterKey", "keyRing");
        assertThat(mapper.writeValueAsString(created)).doesNotContain(MASTER_KEY);
        var provider = registry.getProvider(created.id());
        provider.createBucket("orphaned");
        provider.putObject("orphaned", "file.txt", new ByteArrayInputStream(new byte[]{42}), 1, "text/plain");
        provider.deleteObject("orphaned", "file.txt");
        service.toggleDatasource(created.id(), false);
        assertThatThrownBy(() -> service.deleteDatasource(created.id())).hasMessageContaining("回收站");
    }

    @Test
    void validatesNewConfigurationsAndSwitchesDefaultsOnSave() throws Exception {
        assertThatThrownBy(() -> service.createDatasource(request("Unknown", "INVALID", Map.of())))
                .hasMessageContaining("类型");
        assertThatThrownBy(() -> service.createDatasource(request("Missing path", "FS", Map.of())))
                .hasMessageContaining("rootDir");
        assertThatThrownBy(() -> service.createDatasource(request("Missing secret", "MINIO", Map.of(
                "endpoint", "https://storage.example.invalid", "accessKey", "not-a-real-credential"))))
                .hasMessageContaining("secretKey");
        assertThat(service.listDatasources()).hasSize(1);
        var request = fs("Set on creation", Files.createDirectory(roots.resolve("new-default")));
        request.setDefaultSource(true);
        request.setEnabled(false);
        assertThatThrownBy(() -> service.createDatasource(request)).hasMessageContaining("必须已启用");
        request.setEnabled(true);
        var created = service.createDatasource(request);
        assertThat(created.defaultSource()).isTrue();
        assertThat(service.getDatasource("default").defaultSource()).isFalse();
        var update = new StorageDatasourceSaveRequest();
        update.setDefaultSource(true);
        assertThat(service.updateDatasource("default", update).defaultSource()).isTrue();
        assertThat(registry.getManagedDatasource(created.id()).entity().isDefaultSource()).isFalse();
    }

    @Test
    void doesNotDeleteDisabledFsDatasourceWithUnregisteredTrash() throws Exception {
        var created = service.createDatasource(fs("Raw trash", Files.createDirectory(roots.resolve("raw-trash"))));
        var provider = registry.getProvider(created.id());
        provider.createBucket("orphaned");
        provider.putObject("orphaned", "file.txt", new ByteArrayInputStream(new byte[]{42}), 1, "text/plain");
        provider.deleteObject("orphaned", "file.txt");
        service.toggleDatasource(created.id(), false);
        assertThatThrownBy(() -> service.deleteDatasource(created.id())).hasMessageContaining("回收站");
        assertThat(sources.existsById(created.id())).isTrue();
    }

    @Test
    void doesNotDeleteFsDatasourceWhenTrashMetadataIsUnreadable() throws Exception {
        Path root = Files.createDirectory(roots.resolve("damaged-trash"));
        var created = service.createDatasource(fs("Damaged trash", root));
        Path entry = Files.createDirectories(root.resolve(".trash").resolve("damaged-entry"));
        Files.writeString(entry.resolve("payload"), "keep me");
        assertThatThrownBy(() -> service.deleteDatasource(created.id())).hasMessageContaining("回收站");
        assertThat(Files.readString(entry.resolve("payload"))).isEqualTo("keep me");
    }

    @Test
    void rejectsUnavailableDefaultWithoutChangingTheExistingDefault() throws Exception {
        var request = fs("Unmounted", roots.resolve("not-mounted"));
        request.setDefaultSource(true);
        assertThatThrownBy(() -> service.createDatasource(request)).hasMessageContaining("不能设为默认");
        assertThat(service.listDatasources()).extracting(source -> source.id()).containsExactly("default");
        request.setDefaultSource(false);
        var unavailable = service.createDatasource(request);
        assertThat(unavailable.healthy()).isFalse();
        assertThatThrownBy(() -> service.setDefaultDatasource(unavailable.id())).hasMessageContaining("不能设为默认");
        assertThat(registry.getManagedDatasource("default").entity().isDefaultSource()).isTrue();
    }

    @Test
    void preventsRedirectingARegisteredZoneToADifferentRoot() throws Exception {
        Path firstRoot = Files.createDirectory(roots.resolve("original-root"));
        var created = service.createDatasource(fs("Cannot redirect", firstRoot));
        routing.createZone(created.id(), "Reports", "reports", null, false);
        Path otherRoot = Files.createDirectory(roots.resolve("other-root"));
        Files.createDirectory(otherRoot.resolve("reports"));
        assertThatThrownBy(() -> service.updateDatasource(created.id(), fs("Cannot redirect", otherRoot)))
                .hasMessageContaining("不能更改存储位置");
        assertThat(service.getDatasource(created.id()).config()).containsEntry("rootDir", firstRoot.toString());
    }

    @Test
    void preservesKeyAndMetadataWhenAnEncryptedZoneHasData() throws Exception {
        Path root = Files.createDirectory(roots.resolve("encrypted-active"));
        var created = service.createDatasource(request("Encrypted active", "LOCAL_ENCRYPTED", Map.of(
                "rootDir", root.toString(), "minFreeSpaceBytes", 0, "masterKey", MASTER_KEY)));
        var zone = routing.createZone(created.id(), "Reports", "reports", null, false);
        routing.putObject(zone.getId(), "file.txt", new ByteArrayInputStream(new byte[]{42}), 1, "text/plain");
        byte[] changedKey = new byte[32];
        changedKey[0] = 1;
        var replacement = request("Encrypted active", "LOCAL_ENCRYPTED", Map.of(
                "masterKey", Base64.getEncoder().encodeToString(changedKey)));
        assertThatThrownBy(() -> service.updateDatasource(created.id(), replacement)).hasMessageContaining("已有密钥");
        routing.deleteZone(zone.getId(), true);
        assertThatThrownBy(() -> service.deleteDatasource(created.id())).hasMessageContaining("加密物理文件区");
        var imported = service.importPhysicalZones(created.id(), new ImportZonesRequest(List.of(
                new ImportZoneItem("reports", "Restored reports", null, false)))).get(0);
        try (var data = routing.getObject(imported.getZoneId(), "file.txt", null, null)) {
            assertThat(data.read()).isEqualTo(42);
        }
    }

    @Test
    void requiresBothAdminRoleAndApiPermissionOrSuperAdmin() {
        authenticate(Set.of("USER"), Set.of(PermissionCodes.API_DATASOURCE_MANAGE), false);
        assertThatThrownBy(() -> service.listDatasources()).isInstanceOf(SecurityException.class);
        authenticate(Set.of("ADMIN"), Set.of(), false);
        assertThatThrownBy(() -> service.listDatasources()).isInstanceOf(SecurityException.class);
        authenticate(Set.of(), Set.of(), true);
        assertThat(service.listDatasources()).isNotEmpty();
        assertThat(audit.findAll()).extracting(OperationLog::getSuccess).contains(false, true);
    }

    private void authenticate(Set<String> roles, Set<String> apis, boolean superAdmin) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("operator", ""));
        when(permissions.resolveByUsername("operator")).thenReturn(
                new PermissionSnapshot(1L, "operator", superAdmin, roles, Set.of(), apis, Map.of()));
    }

    private StorageDatasourceSaveRequest fs(String name, Path root) {
        return request(name, "FS", Map.of("rootDir", root.toString(), "minFreeSpaceBytes", 0));
    }

    private StorageDatasourceSaveRequest request(String name, String type, Map<String, Object> config) {
        return mapper.convertValue(Map.of("name", name, "type", type, "config", config),
                StorageDatasourceSaveRequest.class);
    }

    private StorageDatasourceTestRequest testRequest(String id, String type, Map<String, Object> config) {
        var body = mapper.createObjectNode();
        if (id != null) {
            body.put("id", id);
        }
        if (type != null) {
            body.put("type", type);
        }
        body.set("config", mapper.valueToTree(config));
        return mapper.convertValue(body, StorageDatasourceTestRequest.class);
    }

    private static HttpServer minio(AtomicBoolean failLocation) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] response = """
                <ListAllMyBucketsResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <Owner><ID>test</ID><DisplayName>test</DisplayName></Owner>
                  <Buckets><Bucket><Name>existing-bucket</Name><CreationDate>2024-01-01T00:00:00.000Z</CreationDate></Bucket></Buckets>
                </ListAllMyBucketsResult>
                """.getBytes(StandardCharsets.UTF_8);
        server.createContext("/", exchange -> {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
            } else {
                String query = exchange.getRequestURI().getRawQuery();
                boolean location = query != null && query.contains("location");
                boolean denied = location && failLocation.get();
                byte[] body = denied ? ("<Error><Code>AccessDenied</Code><Message>" + FILE_SECRET
                        + "</Message></Error>").getBytes(StandardCharsets.UTF_8)
                        : location ? "<LocationConstraint>us-east-1</LocationConstraint>".getBytes(StandardCharsets.UTF_8)
                        : response;
                exchange.getResponseHeaders().set("Content-Type", "application/xml");
                exchange.sendResponseHeaders(denied ? 403 : 200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        return server;
    }
}
