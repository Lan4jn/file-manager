package com.lan4jn.file.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.repository.OperationLogRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.service.AppInfoService;
import com.lan4jn.file.service.AuthorizationService;
import com.lan4jn.file.service.OperationLogService;
import com.lan4jn.file.service.PermissionAssertService;
import com.lan4jn.file.service.StorageDatasourceAdminService;
import com.lan4jn.file.service.StorageHealthService;
import com.lan4jn.file.service.StorageTrashService;
import com.lan4jn.file.storage.StorageConfiguration;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import com.lan4jn.file.storage.replication.StorageReconcileService;
import com.lan4jn.file.storage.replication.StorageReplicationEngine;
import com.lan4jn.file.storage.replication.StorageReplicationService;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import com.sun.security.auth.module.NTSystem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.AbstractTestExecutionListener;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

@SpringBootTest(classes = LocalControlServerTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
@TestExecutionListeners(listeners = LocalControlServerTest.DiscoveryCleanupCheck.class,
        mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
class LocalControlServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREFIX = "/internal/control";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @TempDir static Path temp;
    @Autowired AppInfoService appInfo;
    @Autowired DynamicStorageRegistry storage;
    @Autowired ZoneRoutingStorageProvider routing;
    @Autowired OperationLogRepository audit;
    @Autowired StorageReplicationTaskRepository tasks;
    @Autowired StorageZoneRepository zones;
    @Autowired StorageReplicationEngine replication;

    private JsonNode discovery;
    private int port;
    private String token;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {StorageDatasourceEntity.class, OperationLog.class})
    @EnableJpaRepositories(basePackageClasses = StorageDatasourceRepository.class)
    @ComponentScan(basePackages = "com.lan4jn.file.control")
    @ComponentScan(basePackages = "com.lan4jn.file.service", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "com\\.lan4jn\\.file\\.service\\.(BucketService|LocalStorageOperations|PermissionResolverService)"))
    @Import({DynamicStorageRegistry.class, StorageDatasourceConfigCodec.class, StorageConfiguration.class,
            StorageDatasourceAdminService.class, OperationLogService.class, PermissionAssertService.class,
            StorageHealthService.class, StorageTrashService.class, AppInfoService.class, AuthorizationService.class,
            StorageReplicationProperties.class, StorageReplicationEngine.class, StorageReconcileService.class,
            StorageReplicationService.class})
    static class Config {
        @Bean
        StorageSecretProtector storageSecretProtector() {
            return new StorageSecretProtector("isolated-local-control-test");
        }
    }

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + temp.resolve("control.db"));
        properties.add("spring.datasource.hikari.jdbc-url", () -> "jdbc:sqlite:" + temp.resolve("control.db"));
        properties.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        properties.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        properties.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        properties.add("spring.sql.init.mode", () -> "never");
        properties.add("storage.type", () -> "fs");
        properties.add("storage.local.root-dir", () -> temp.resolve("legacy").toString());
        properties.add("storage.local.min-free-space-bytes", () -> 0);
        properties.add("storage.routing.enabled", () -> true);
        properties.add("storage.replication.enabled", () -> true);
        properties.add("storage.control.enabled", () -> true);
        properties.add("storage.control.host", () -> "127.0.0.1");
        properties.add("storage.control.port", () -> 0);
        properties.add("storage.control.token-file", () -> tokenFile().toString());
    }

    @BeforeEach
    void discover() throws Exception {
        assertThat(tokenFile()).isRegularFile();
        discovery = JSON.readTree(Files.readString(tokenFile()));
        port = discovery.path("port").asInt();
        token = discovery.path("token").asText();
        assertThat(port).isBetween(1, 65535);
        assertThat(token).matches("[0-9a-f]{64}");
    }

    static class DiscoveryCleanupCheck extends AbstractTestExecutionListener {
        @Override
        public int getOrder() {
            return 2000; // afterTestClass is reversed; run after @DirtiesContext closes the context.
        }

        @Override
        public void afterTestClass(TestContext testContext) {
            assertThat(tokenFile()).doesNotExist();
        }
    }

    @Test
    void discoversAnAuthenticatedLoopbackListenerWithPrivateDiscoveryFile() throws Exception {
        assertThat(discovery.path("pid").asLong()).isEqualTo(ProcessHandle.current().pid());
        if (Files.getFileAttributeView(tokenFile(), PosixFileAttributeView.class) != null) {
            assertThat(Files.getPosixFilePermissions(tokenFile())).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        } else {
            AclFileAttributeView acl = Files.getFileAttributeView(tokenFile(), AclFileAttributeView.class);
            NTSystem identity = new NTSystem();
            var user = tokenFile().getFileSystem().getUserPrincipalLookupService()
                    .lookupPrincipalByName(identity.getDomain() + "\\" + identity.getName());
            assertThat(acl.getAcl()).singleElement().satisfies(entry -> {
                assertThat(entry.type()).isEqualTo(AclEntryType.ALLOW);
                assertThat(entry.principal()).isEqualTo(user);
                assertThat(entry.permissions()).contains(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA);
                assertThat(entry.flags()).isEmpty();
            });
        }
        assertThat(request("GET", "/ping", null, null).statusCode()).isEqualTo(401);
        assertThat(request("GET", "/ping", null, "wrong-token").statusCode()).isEqualTo(401);
        JsonNode ping = send("GET", "/ping", null);
        assertThat(ping.path("ok").asBoolean()).isTrue();
        assertThat(ping.path("mode").asText()).isEqualTo("online");
        assertThat(ping.path("version").asText()).isEqualTo(appInfo.getCurrentVersion());
        assertThat(ping.path("pid").asLong()).isEqualTo(ProcessHandle.current().pid());
        assertThat(send("GET", "/health", null).path("providerType").asText()).isEqualTo("router");
        assertThat(request("POST", "/ping", null, token).statusCode()).isEqualTo(405);
        assertThat(request("GET", "/ping-extra", null, token).statusCode()).isEqualTo(404);
    }

    @Test
    void neverReturnsTheRemoteAgentTokenInDatasourceResponses() throws Exception {
        String secret = "remote-local-control-test-token";
        String endpoint = "http://127.0.0.1:1";
        JsonNode saved = send("POST", "/datasources", Map.of("type", "REMOTE_AGENT", "name", "Remote local control",
                "enabled", false, "config", Map.of("endpoint", endpoint, "dataToken", secret)));
        String id = saved.path("id").asText();
        assertThat(id).isNotBlank();
        String path = "/datasources/" + id;
        JsonNode read = send("GET", path, null);
        JsonNode listed = send("GET", "/datasources", null);
        assertThat(listed).anySatisfy(row -> assertThat(row.path("id").asText()).isEqualTo(id));
        for (JsonNode row : List.of(saved, read)) {
            assertThat(row.path("type").asText()).isEqualTo("REMOTE_AGENT");
            JsonNode config = row.path("config");
            assertThat(config.path("endpoint").asText()).isEqualTo(endpoint);
            assertThat(config.path("dataTokenConfigured").asBoolean()).isTrue();
            assertThat(config.has("dataToken")).isFalse();
        }
        for (JsonNode response : List.of(saved, read, listed)) {
            assertThat(response.toString()).doesNotContain(secret, "enc:v1:");
        }
    }

    @Test
    void reportsReplicationOverviewOnlyWithLocalControlAuthentication() throws Exception {
        String path = "/replication/overview";
        String zone = "/zones/example";
        Map<String, String> routes = Map.ofEntries(Map.entry(path, "GET"),
                Map.entry(zone + "/replicas", "GET,POST"),
                Map.entry(zone + "/replicas/replica", "PUT,DELETE"),
                Map.entry(zone + "/replication-tasks?status=&page=0&size=20", "GET"),
                Map.entry(zone + "/replication-tasks/retry-dead", "POST"),
                Map.entry(zone + "/reconcile", "POST"), Map.entry(zone + "/recover", "POST"));
        for (var route : routes.entrySet()) {
            for (String method : route.getValue().split(",")) {
                assertThat(request(method, route.getKey(), null, null).statusCode())
                        .as("%s %s", method, route.getKey()).isEqualTo(401);
            }
        }
        assertThat(request("GET", path, null, "wrong-token").statusCode()).isEqualTo(401);
        JsonNode overview = send("GET", path, null);
        assertThat(overview.path("replicaCount").isIntegralNumber()).isTrue();
        assertThat(overview.path("pendingTaskCount").isIntegralNumber()).isTrue();
        assertThat(overview.path("deadTaskCount").isIntegralNumber()).isTrue();
    }

    @Test
    void managesDatasourcesAndHotReloadsTheBusinessRouterWithoutJwt() throws Exception {
        String firstDefault = defaultDatasourceId();
        Path root = Files.createDirectory(temp.resolve("managed-root"));
        Map<String, Object> config = Map.of("rootDir", root.toString(), "minFreeSpaceBytes", 0);
        Map<String, Object> input = Map.of("name", "Managed", "type", "FS", "config", config);
        assertThat(send("POST", "/datasources/test", input).path("healthy").asBoolean()).isTrue();
        JsonNode source = send("POST", "/datasources", input);
        String id = source.path("id").asText();
        String resource = "/datasources/" + id;
        assertThat(id).isNotBlank();
        assertThat(source.path("config").path("rootDir").asText()).isEqualTo(root.toString());
        assertThat(send("GET", resource, null).path("name").asText()).isEqualTo("Managed");
        assertThat(storage.getProvider(id).providerType()).isEqualTo("fs");
        assertThat(send("PUT", resource, Map.of("name", "Renamed")).path("name").asText()).isEqualTo("Renamed");
        assertThat(storage.getManagedDatasource(id).entity().getName()).isEqualTo("Renamed");
        assertThat(send("GET", "/datasources", null)).anySatisfy(row ->
                assertThat(row.path("id").asText()).isEqualTo(id));
        assertThat(send("POST", resource + "/default", null).path("defaultSource").asBoolean()).isTrue();
        assertThat(defaultDatasourceId()).isEqualTo(id);
        send("POST", "/datasources/" + firstDefault + "/default", null);

        Files.createDirectory(root.resolve("existing-private-physical"));
        assertThat(send("GET", resource + "/scan-zones", null)).anySatisfy(row -> {
            assertThat(row.path("physicalName").asText()).isEqualTo("existing-private-physical");
            assertThat(row.path("alreadyImported").isBoolean()).isTrue();
            assertThat(row.path("alreadyImported").asBoolean()).isFalse();
        });
        JsonNode imported = send("POST", resource + "/import-zones", Map.of("items", List.of(Map.of(
                "physicalName", "existing-private-physical", "displayName", "Imported")))).get(0);
        String importedId = imported.path("zoneId").asText();
        assertThat(routing.bucketExists(importedId)).isTrue();

        JsonNode zone = send("POST", "/zones", Map.of("datasourceId", id, "displayName", "Created zone",
                "physicalName", "created-private-physical", "description", "Internal example"));
        String zoneId = zone.path("zoneId").asText();
        assertThat(Files.isDirectory(root.resolve("created-private-physical"))).isTrue();
        assertThat(routing.bucketExists(zoneId)).isTrue();
        send("POST", resource + "/toggle", Map.of("enabled", false));
        assertThat(storage.getManagedDatasource(id).entity().isEnabled()).isFalse();
        assertThat(routing.listBuckets()).noneSatisfy(bucket -> assertThat(bucket.name()).isEqualTo(zoneId));
        assertThat(send("GET", "/zones", null)).anySatisfy(row -> {
            assertThat(row.path("zoneId").asText()).isEqualTo(zoneId);
            assertThat(row.path("displayName").asText()).isEqualTo("Created zone");
            assertThat(row.path("physicalName").asText()).isEqualTo("created-private-physical");
            assertThat(row.path("datasourceId").asText()).isEqualTo(id);
            assertThat(row.path("datasourceName").asText()).isEqualTo("Renamed");
            assertThat(row.path("datasourceType").asText()).isEqualTo("FS");
            assertThat(row.path("description").asText()).isEqualTo("Internal example");
            assertThat(row.path("readOnly").isBoolean()).isTrue();
            assertThat(row.path("objectCount").isNumber()).isTrue();
            assertThat(row.path("totalSize").isNumber()).isTrue();
        });
        send("POST", resource + "/toggle", Map.of("enabled", true));
        assertThat(routing.bucketExists(zoneId)).isTrue();
        assertThat(request("DELETE", "/zones/" + zoneId + "?keepPhysicalData=invalid", null, token).statusCode())
                .isEqualTo(400);
        send("DELETE", "/zones/" + importedId + "?keepPhysicalData=true", null);
        assertThat(routing.bucketExists(importedId)).isFalse();
        assertThat(root.resolve("existing-private-physical")).isDirectory();
        send("DELETE", "/zones/" + zoneId + "?keepPhysicalData=false", null);
        assertThat(routing.bucketExists(zoneId)).isFalse();
        assertThat(root.resolve("created-private-physical")).doesNotExist();
        send("DELETE", resource, null);
        assertThat(send("GET", "/datasources", null)).noneSatisfy(row ->
                assertThat(row.path("id").asText()).isEqualTo(id));
        assertThat(audit.findAll()).anySatisfy(log -> {
            assertThat(log.getOperatorUsername()).isEqualTo("local-agent");
            assertThat(log.getAction()).isEqualTo("CREATE");
            assertThat(log.getTargetId()).isEqualTo(id);
        }).anySatisfy(log -> {
            assertThat(log.getOperatorUsername()).isEqualTo("local-agent");
            assertThat(log.getTargetId()).isEqualTo(zoneId);
            assertThat(log.getAction()).isEqualTo("DELETE");
        });
    }

    @Test
    void updatesOnlyZoneMetadataAndRejectsNewWritesWhenReadOnly() throws Exception {
        Path primary = Files.createDirectory(temp.resolve("zone-edit-primary"));
        Path backup = Files.createDirectory(temp.resolve("zone-edit-backup"));
        String datasourceId = createFsSource("Zone edit primary", primary);
        String backupId = createFsSource("Zone edit backup", backup);
        String zoneId = createZone(datasourceId, "unchanged-physical");
        String path = "/zones/" + zoneId;
        byte[] existing = {1, 2, 3};
        routing.putObject(zoneId, "existing.bin", new ByteArrayInputStream(existing), existing.length,
                "application/octet-stream");
        JsonNode replica = send("POST", path + "/replicas", replicaBody(backupId, "zone-backup", "ASYNC", 1, true));
        try {
            var input = Map.of("name", "文件区新名称", "description", "说明 ♻", "readOnly", true);
            assertThat(request("PUT", path, input, null).statusCode()).isEqualTo(401);
            JsonNode updated = send("PUT", path, input);
            assertThat(updated.path("zoneId").asText()).isEqualTo(zoneId);
            assertThat(updated.path("datasourceId").asText()).isEqualTo(datasourceId);
            assertThat(updated.path("physicalName").asText()).isEqualTo("unchanged-physical");
            assertThat(updated.path("displayName").asText()).isEqualTo("文件区新名称");
            assertThat(updated.path("description").asText()).isEqualTo("说明 ♻");
            assertThat(updated.path("readOnly").booleanValue()).isTrue();
            assertThat(send("GET", path + "/replicas", null)).containsExactly(replica);
            assertThat(primary.resolve("unchanged-physical/existing.bin")).hasBinaryContent(existing);
            assertThat(primary.resolve("文件区新名称")).doesNotExist();
            try (var downloaded = routing.getObject(zoneId, "existing.bin", null, null)) {
                assertThat(downloaded.readAllBytes()).isEqualTo(existing);
            }
            assertThatThrownBy(() -> routing.putObject(zoneId, "blocked.bin", new ByteArrayInputStream(existing),
                    existing.length, "application/octet-stream")).isInstanceOf(StorageException.class)
                    .hasMessageContaining("只读");
            assertThat(primary.resolve("unchanged-physical/blocked.bin")).doesNotExist();
            assertThat(request("POST", path + "/recover", Map.of("replicaId", replica.path("id").asText()), token)
                    .statusCode()).isEqualTo(409);
            assertThat(audit.findAll()).anySatisfy(log -> {
                assertThat(log.getTargetId()).isEqualTo(zoneId);
                assertThat(log.getOperatorUsername()).isEqualTo("local-agent");
                assertThat(log.getModule()).isEqualTo("ZONE");
                assertThat(log.getAction()).isEqualTo("UPDATE");
                assertThat(log.getSuccess()).isTrue();
            });
            JsonNode writable = send("PUT", path, JSON.readTree(
                    "{\"name\":\"文件区新名称\",\"description\":null,\"readOnly\":false}"));
            assertThat(writable.path("description").isNull() || writable.path("description").isMissingNode()).isTrue();
            assertThat(writable.path("readOnly").isBoolean()).isTrue();
            assertThat(writable.path("readOnly").booleanValue()).isFalse();
            routing.putObject(zoneId, "allowed.bin", new ByteArrayInputStream(existing), existing.length,
                    "application/octet-stream");
            assertThat(primary.resolve("unchanged-physical/allowed.bin")).hasBinaryContent(existing);
        } finally {
            send("DELETE", path + "/replicas/" + replica.path("id").asText(), null);
        }
    }

    @Test
    void rejectsInvalidZoneUpdatesWithoutChangingMetadataOrIdentity() throws Exception {
        String datasourceId = defaultDatasourceId();
        String zoneId = createZone(datasourceId, "strict-update-zone");
        createZone(datasourceId, "duplicate-update-name");
        String path = "/zones/" + zoneId;
        String validPrefix = "{\"name\":\"changed\",\"readOnly\":true";
        var payloads = List.of("{}", "null", "[]", "{\"name\":\"changed\"}", "{\"readOnly\":true}",
                "{\"name\":null,\"readOnly\":true}", "{\"name\":\"  \",\"readOnly\":true}",
                "{\"name\":10,\"readOnly\":true}", "{\"name\":\"changed\",\"readOnly\":\"true\"}",
                "{\"name\":\"changed\",\"readOnly\":1}", "{\"name\":\"changed\",\"readOnly\":null}",
                validPrefix + ",\"name\":\"duplicate-key\"}", validPrefix + ",\"description\":true}",
                validPrefix + ",\"id\":\"other\"}", validPrefix + ",\"zoneId\":\"other\"}",
                validPrefix + ",\"datasourceId\":\"other\"}", validPrefix + ",\"physicalName\":\"other\"}",
                validPrefix + ",\"replicas\":[]}", validPrefix + ",\"displayName\":\"other\"}", validPrefix + "} {}");
        for (String payload : payloads) {
            assertThat(client.send(buildRequest("PUT", path, payload, token), HttpResponse.BodyHandlers.ofString())
                    .statusCode()).as(payload).isEqualTo(400);
        }
        assertThat(request("PUT", path + "?physicalName=other", Map.of("name", "changed", "readOnly", true), token)
                .statusCode()).isEqualTo(400);
        assertThat(request("PUT", path, Map.of("name", "duplicate-update-name", "readOnly", true), token)
                .statusCode()).isEqualTo(409);
        assertThat(request("PUT", "/zones/does-not-exist", Map.of("name", "changed", "readOnly", false), token)
                .statusCode()).isEqualTo(404);
        var unchanged = zones.findById(zoneId).orElseThrow();
        assertThat(unchanged.getName()).isEqualTo("strict-update-zone");
        assertThat(unchanged.getPhysicalName()).isEqualTo("strict-update-zone");
        assertThat(unchanged.getDatasourceId()).isEqualTo(datasourceId);
        assertThat(unchanged.isReadOnly()).isFalse();
    }

    @Test
    void editsTheLatestZoneIdentityAfterPrimaryMaintenanceReleasesTheZone() throws Exception {
        String source = defaultDatasourceId();
        String nextSource = createFsSource("After maintenance", Files.createDirectory(temp.resolve("another-primary")));
        String zoneId = createZone(source, "original-primary-physical");
        var request = buildRequest("PUT", "/zones/" + zoneId, "{\"name\":\"edited\",\"readOnly\":false}", token);
        var response = replication.withPrimaryMaintenance(zoneId, () -> {
            CompletableFuture<HttpResponse<String>> update = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            assertThatThrownBy(() -> update.get(750, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            var primary = zones.findById(zoneId).orElseThrow();
            primary.setDatasourceId(nextSource);
            primary.setPhysicalName("latest-primary-physical");
            zones.saveAndFlush(primary);
            return update;
        }).get(10, TimeUnit.SECONDS);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode edited = JSON.readTree(response.body());
        assertThat(edited.path("datasourceId").asText()).isEqualTo(nextSource);
        assertThat(edited.path("physicalName").asText()).isEqualTo("latest-primary-physical");
        var persisted = zones.findById(zoneId).orElseThrow();
        assertThat(persisted.getName()).isEqualTo("edited");
        assertThat(persisted.getDatasourceId()).isEqualTo(nextSource);
        assertThat(persisted.getPhysicalName()).isEqualTo("latest-primary-physical");
    }

    @Test
    void managesReplicationAndAuditsTheSixWritesAsLocalAgent() throws Exception {
        Path primary = Files.createDirectory(temp.resolve("replication-primary"));
        Path backup = Files.createDirectory(temp.resolve("replication-backup"));
        String primaryId = createFsSource("Replication primary", primary);
        String backupId = createFsSource("Replication backup", backup);
        String zoneId = createZone(primaryId, "replication-zone");
        String otherZoneId = createZone(primaryId, "other-replication-zone");
        String zone = "/zones/" + zoneId;
        String replicas = zone + "/replicas";
        String taskPath = zone + "/replication-tasks";

        assertThat(send("GET", replicas, null).isArray()).isTrue();
        assertThat(send("GET", replicas, null)).isEmpty();
        JsonNode created = send("POST", replicas, replicaBody(backupId, "old-backup", "ASYNC", 23, false));
        String replicaId = created.path("id").asText();
        assertThat(replicaId).isNotBlank();
        assertReplica(created, zoneId, backupId, "old-backup", "ASYNC", 23, false);
        String replica = replicas + "/" + replicaId;
        var updatedBody = replicaBody(backupId, "new-backup", "SYNC", 7, true);
        String wrongZoneReplica = "/zones/" + otherZoneId + "/replicas/" + replicaId;
        assertThat(request("PUT", wrongZoneReplica, updatedBody, token).statusCode()).isEqualTo(400);
        assertThat(request("DELETE", wrongZoneReplica, null, token).statusCode()).isEqualTo(400);
        assertThat(send("GET", replicas, null)).containsExactly(created);
        assertReplica(send("PUT", replica, updatedBody), zoneId, backupId, "new-backup", "SYNC", 7, true);
        assertThat(send("GET", replicas, null)).singleElement().satisfies(row -> {
            assertThat(row.path("id").asText()).isEqualTo(replicaId);
            assertReplica(row, zoneId, backupId, "new-backup", "SYNC", 7, true);
        });

        seedTask(zoneId, replicaId, Status.DEAD, "older.txt", 11);
        seedTask(zoneId, replicaId, Status.DEAD, "newer.txt", 22);
        seedTask(zoneId, replicaId, Status.FAILED, "failed.txt", 33);
        JsonNode overview = send("GET", "/replication/overview", null);
        assertThat(overview.path("replicaCount").asLong(-1)).isEqualTo(1);
        assertThat(overview.path("pendingTaskCount").asLong(-1)).isEqualTo(1);
        assertThat(overview.path("deadTaskCount").asLong(-1)).isEqualTo(2);
        JsonNode all = send("GET", taskPath + "?status=&page=0&size=20", null);
        assertThat(all.path("total").asLong(-1)).isEqualTo(3);
        assertThat(all.path("items")).hasSize(3);
        JsonNode page = send("GET", taskPath + "?status=DEAD&page=1&size=1", null);
        assertThat(page.path("total").asLong(-1)).isEqualTo(2);
        assertThat(page.path("totalPages").asInt(-1)).isEqualTo(2);
        assertThat(page.path("page").asInt(-1)).isEqualTo(1);
        assertThat(page.path("size").asInt(-1)).isEqualTo(1);
        assertThat(page.path("items")).singleElement().satisfies(item -> {
            assertThat(item.path("objectKey").asText()).isEqualTo("older.txt");
            assertThat(item.path("status").asText()).isEqualTo("DEAD");
        });
        assertThat(send("POST", taskPath + "/retry-dead", null).path("retriedCount").asInt(-1)).isEqualTo(2);
        assertThat(send("GET", taskPath + "?status=DEAD", null).path("items").isArray()).isTrue();
        assertThat(send("GET", taskPath + "?status=PENDING", null).path("total").asLong(-1)).isEqualTo(2);
        assertThat(send("GET", "/replication/overview", null).path("deadTaskCount").asLong(-1)).isZero();

        Path primaryZone = primary.resolve("replication-zone");
        Path backupZone = Files.createDirectory(backup.resolve("new-backup"));
        Files.writeString(primaryZone.resolve("stable.txt"), "same");
        Files.writeString(backupZone.resolve("stable.txt"), "same");
        JsonNode reconciled = send("POST", zone + "/reconcile", null);
        assertThat(reconciled.path("zoneId").asText()).isEqualTo(zoneId);
        assertThat(reconciled.path("checkedReplicaCount").asInt(-1)).isEqualTo(1);
        assertThat(reconciled.path("comparedObjectCount").asLong(-1)).isEqualTo(1);
        assertThat(reconciled.path("repairTasksQueued").asLong(-1)).isZero();
        assertThat(reconciled.path("deleteTasksQueued").asLong(-1)).isZero();
        assertThat(reconciled.path("failures").isArray()).isTrue();
        assertThat(reconciled.path("failures")).isEmpty();

        Files.writeString(backupZone.resolve("stable.txt"), "diff");
        Files.writeString(backupZone.resolve("restored.txt"), "recovered");
        var recoverBody = Map.of("replicaId", replicaId, "verifySha256", false);
        String recoverPath = zone + "/recover";
        String expectedDestination = "expectedDatasourceId=" + backupId + "&expectedPhysicalName=new-backup";
        assertAll(
                () -> assertThat(request("POST", recoverPath + "?expectedDatasourceId=" + backupId
                        + "&expectedPhysicalName=stale-backup", recoverBody, token).statusCode())
                        .as("reject stale physical name").isEqualTo(409),
                () -> assertThat(request("POST", recoverPath + "?expectedDatasourceId=" + primaryId
                        + "&expectedPhysicalName=new-backup", recoverBody, token).statusCode())
                        .as("reject stale datasource").isEqualTo(409),
                () -> assertThat(request("POST", recoverPath + "?expectedDatasourceId=" + backupId,
                        recoverBody, token).statusCode()).as("require both expected fields").isEqualTo(400),
                () -> assertThat(request("POST", recoverPath + "?" + expectedDestination + "&expectedPhysicalName=new-backup",
                        recoverBody, token).statusCode()).as("reject duplicate expectation").isEqualTo(400),
                () -> assertThat(request("POST", recoverPath + "?unknown=1", recoverBody, token).statusCode())
                        .as("reject unknown recovery query").isEqualTo(400),
                () -> assertThat(primaryZone.resolve("restored.txt")).doesNotExist());
        JsonNode recovered = send("POST", recoverPath + "?" + expectedDestination, recoverBody);
        assertThat(recovered.path("zoneId").asText()).isEqualTo(zoneId);
        assertThat(recovered.path("replicaId").asText()).isEqualTo(replicaId);
        assertThat(recovered.path("successCount").asLong(-1)).isEqualTo(1);
        assertThat(recovered.path("skippedCount").asLong(-1)).isEqualTo(1);
        assertThat(recovered.path("bytesCopied").asLong(-1)).isEqualTo(9);
        assertThat(recovered.path("failures").isArray()).isTrue();
        assertThat(recovered.path("failures")).isEmpty();
        assertThat(primaryZone.resolve("restored.txt")).hasContent("recovered");
        assertThat(primaryZone.resolve("stable.txt")).hasContent("same");
        JsonNode verifyByDefault = send("POST", zone + "/recover", Map.of("replicaId", replicaId));
        assertThat(verifyByDefault.path("failures")).singleElement().satisfies(failure ->
                assertThat(failure.path("objectKey").asText()).isEqualTo("stable.txt"));
        assertThat(primaryZone.resolve("stable.txt")).hasContent("same");
        assertThat(request("DELETE", replica, null, token).statusCode()).as("delete during incomplete recovery")
                .isEqualTo(409);
        Path alternate = Files.createDirectory(temp.resolve("alternate-replication-backup"));
        String alternateId = createFsSource("Alternate replication backup", alternate);
        JsonNode tasksBeforeEdit = send("GET", taskPath, null).path("items");
        assertThat(tasksBeforeEdit).hasSize(3);
        assertAll(
                () -> assertThat(request("PUT", replica, replicaBody(backupId, "different-backup", "SYNC", 7, true),
                        token).statusCode()).as("change physical name during incomplete recovery").isEqualTo(409),
                () -> assertThat(request("PUT", replica, replicaBody(alternateId, "new-backup", "SYNC", 7, true),
                        token).statusCode()).as("change datasource during incomplete recovery").isEqualTo(409),
                () -> assertThat(send("GET", taskPath, null).path("items")).isEqualTo(tasksBeforeEdit));
        JsonNode paused = send("PUT", replica, replicaBody(backupId, "new-backup", "SYNC", 17, false));
        assertReplica(paused, zoneId, backupId, "new-backup", "SYNC", 17, false);
        JsonNode resumed = send("PUT", replica, replicaBody(backupId, "new-backup", "SYNC", 17, true));
        assertReplica(resumed, zoneId, backupId, "new-backup", "SYNC", 17, true);
        assertThat(send("GET", taskPath, null).path("items")).isEqualTo(tasksBeforeEdit);
        Files.writeString(backupZone.resolve("stable.txt"), "same");
        JsonNode finished = send("POST", zone + "/recover", Map.of("replicaId", replicaId));
        assertThat(finished.path("failures").isArray()).isTrue();
        assertThat(finished.path("failures")).isEmpty();
        assertThat(send("DELETE", replica, null).path("deleted").booleanValue()).isTrue();
        assertThat(send("GET", replicas, null)).isEmpty();
        assertThat(send("GET", taskPath, null).path("total").asLong(-1)).isZero();

        assertThat(audit.findAll().stream().filter(log -> "REPLICATION".equals(log.getModule()))
                .filter(log -> zoneId.equals(log.getTargetId())).filter(log -> Boolean.TRUE.equals(log.getSuccess())))
                .allSatisfy(log -> assertThat(log.getOperatorUsername()).isEqualTo("local-agent"))
                .extracting(OperationLog::getAction)
                .containsExactlyInAnyOrder("CREATE_REPLICA", "UPDATE_REPLICA", "UPDATE_REPLICA", "UPDATE_REPLICA",
                        "RETRY_DEAD", "RECONCILE", "RECOVER", "RECOVER", "DELETE_REPLICA");
        assertThat(audit.findAll()).anySatisfy(log -> {
            assertThat(log.getModule()).isEqualTo("REPLICATION");
            assertThat(log.getAction()).isEqualTo("RECOVER");
            assertThat(log.getTargetId()).isEqualTo(zoneId);
            assertThat(log.getOperatorUsername()).isEqualTo("local-agent");
            assertThat(log.getSuccess()).isFalse();
        });
    }

    @Test
    void protectsThePrimaryZoneAndReplicaDatasourceUntilTheReplicaIsUnlinked() throws Exception {
        Path backup = Files.createDirectory(temp.resolve("protected-backup"));
        Path replacement = Files.createDirectory(temp.resolve("new-protected-backup"));
        String backupId = createFsSource("Protected backup", backup);
        String zoneId = createZone(defaultDatasourceId(), "protected-primary-zone");
        String zone = "/zones/" + zoneId;
        String source = "/datasources/" + backupId;
        String replicaId = send("POST", zone + "/replicas", replicaBody(backupId, "backup", "ASYNC", 10, true))
                .path("id").asText();
        assertThat(replicaId).isNotBlank();
        assertAll(
                () -> assertThat(request("PUT", source, Map.of("readOnly", true), token).statusCode())
                        .as("set enabled replica's datasource read-only").isEqualTo(409),
                () -> assertThat(request("PUT", source, Map.of("config",
                        Map.of("rootDir", replacement.toString())), token).statusCode()).as("replace backup root").isEqualTo(409),
                () -> assertThat(request("DELETE", source, null, token).statusCode()).as("delete backup datasource").isEqualTo(409),
                () -> assertThat(request("DELETE", zone + "?keepPhysicalData=true", null, token).statusCode())
                        .as("detach primary zone").isEqualTo(409));
        assertThat(send("GET", source, null).path("config").path("rootDir").asText()).isEqualTo(backup.toString());
        assertThat(routing.bucketExists(zoneId)).isTrue();
        assertThat(send("DELETE", zone + "/replicas/" + replicaId, null).path("deleted").booleanValue()).isTrue();
        send("DELETE", source, null);
        send("DELETE", zone + "?keepPhysicalData=true", null);
        assertThat(routing.bucketExists(zoneId)).isFalse();
    }

    @Test
    void rejectsInvalidReplicationQueriesAndMutationBodies() throws Exception {
        String zoneId = createZone(defaultDatasourceId(), "replication-validation-zone");
        String zone = "/zones/" + zoneId;
        assertThat(request("POST", "/replication/overview", null, token).statusCode()).isEqualTo(405);
        assertThat(request("GET", zone + "/replication-tasks/retry-dead", null, token).statusCode()).isEqualTo(405);
        assertThat(request("POST", zone + "/reconcile/extra", null, token).statusCode()).isEqualTo(404);
        for (String query : List.of("status=bogus", "page=-1", "page=abc", "size=0", "size=101",
                "page=0&page=1", "unknown=1", "page=2147483647&size=100")) {
            assertThat(request("GET", zone + "/replication-tasks?" + query, null, token).statusCode())
                    .as(query).isEqualTo(400);
        }
        String replicas = zone + "/replicas";
        Path backup = Files.createDirectory(temp.resolve("replication-validation-backup"));
        String backupId = createFsSource("Validation backup", backup);
        for (Map<String, ?> body : List.<Map<String, ?>>of(Map.of(),
                replicaBody(backupId, "backup", "UNKNOWN", 10, true),
                replicaBody(backupId, "backup", "ASYNC", -1, true),
                replicaBody(backupId, " backup", "ASYNC", 10, true),
                Map.of("replicaDatasourceId", backupId, "replicaPhysicalName", "backup", "enabled", "true"))) {
            assertThat(request("POST", replicas, body, token).statusCode()).as("%s", body).isEqualTo(400);
        }
        assertThat(send("GET", replicas, null)).isEmpty();
        String replicaId = send("POST", replicas, replicaBody(backupId, "backup", "ASYNC", 10, true))
                .path("id").asText();
        assertThat(replicaId).isNotBlank();
        for (Map<String, ?> body : List.<Map<String, ?>>of(Map.of(),
                Map.of("replicaId", replicaId, "verifySha256", "false"))) {
            assertThat(request("POST", zone + "/recover", body, token).statusCode()).as("%s", body).isEqualTo(400);
        }
        assertThat(send("DELETE", replicas + "/" + replicaId, null).path("deleted").booleanValue()).isTrue();
    }

    private String createFsSource(String name, Path root) throws Exception {
        return send("POST", "/datasources", Map.of("name", name, "type", "FS",
                "config", Map.of("rootDir", root.toString(), "minFreeSpaceBytes", 0))).path("id").asText();
    }

    private String createZone(String datasourceId, String physicalName) throws Exception {
        return send("POST", "/zones", Map.of("datasourceId", datasourceId, "physicalName", physicalName,
                "displayName", physicalName)).path("zoneId").asText();
    }

    private static Map<String, Object> replicaBody(String datasourceId, String physicalName, String mode, int priority,
                                                   boolean enabled) {
        return Map.of("replicaDatasourceId", datasourceId, "replicaPhysicalName", physicalName,
                "syncMode", mode, "priority", priority, "enabled", enabled);
    }

    private static void assertReplica(JsonNode replica, String zoneId, String datasourceId, String physicalName,
                                      String mode, int priority, boolean enabled) {
        assertThat(replica.path("zoneId").asText()).isEqualTo(zoneId);
        assertThat(replica.path("replicaDatasourceId").asText()).isEqualTo(datasourceId);
        assertThat(replica.path("replicaPhysicalName").asText()).isEqualTo(physicalName);
        assertThat(replica.path("syncMode").asText()).isEqualTo(mode);
        assertThat(replica.path("priority").asInt(-1)).isEqualTo(priority);
        assertThat(replica.path("enabled").isBoolean()).isTrue();
        assertThat(replica.path("enabled").booleanValue()).isEqualTo(enabled);
    }

    private void seedTask(String zoneId, String replicaId, Status status, String key, long created) {
        var task = new StorageReplicationTaskEntity();
        task.setZoneId(zoneId);
        task.setReplicaId(replicaId);
        task.setOperation(StorageReplicationTaskEntity.Operation.PUT);
        task.setObjectKey(key);
        task.setStatus(status);
        task.setCreateTime(created);
        tasks.saveAndFlush(task);
    }

    private String defaultDatasourceId() {
        return storage.listManagedDatasources().stream().map(DynamicStorageRegistry.ManagedDatasource::entity)
                .filter(StorageDatasourceEntity::isDefaultSource).findFirst().orElseThrow().getId();
    }

    private static Path tokenFile() {
        return temp.resolve("discovery/local-control.token");
    }

    private JsonNode send(String method, String path, Object input) throws Exception {
        var response = request(method, path, input, token);
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> request(String method, String path, Object input, String suppliedToken) throws Exception {
        return client.send(buildRequest(method, path, input == null ? null : JSON.writeValueAsString(input),
                suppliedToken), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest buildRequest(String method, String path, String json, String suppliedToken) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + path))
                .timeout(Duration.ofSeconds(10));
        if (suppliedToken != null) {
            request.header("X-Local-Control-Token", suppliedToken);
        }
        var body = json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json);
        return request.header("Content-Type", "application/json").method(method, body).build();
    }
}
