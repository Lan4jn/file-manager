package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.config.MinioConfig;
import com.lan4jn.file.config.SqliteStorageStartupLease;
import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.control.LocalControlProperties;
import com.lan4jn.file.control.LocalControlServer;
import com.lan4jn.file.entity.BucketStatsSnapshot;
import com.lan4jn.file.entity.Permission;
import com.lan4jn.file.entity.Role;
import com.lan4jn.file.entity.RoleBucketPermission;
import com.lan4jn.file.entity.StorageBucketEntity;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageObjectEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.entity.TransferUploadSession;
import com.lan4jn.file.entity.User;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.repository.BucketStatsSnapshotRepository;
import com.lan4jn.file.repository.OperationLogRepository;
import com.lan4jn.file.repository.RoleBucketPermissionRepository;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.repository.TransferUploadSessionRepository;
import com.lan4jn.file.repository.UserRepository;
import com.lan4jn.file.service.AppInfoService;
import com.lan4jn.file.service.LocalStorageOperations;
import com.lan4jn.file.service.OperationLogService;
import com.lan4jn.file.service.PermissionAssertService;
import com.lan4jn.file.service.PermissionResolverService;
import com.lan4jn.file.service.StorageDatasourceAdminService;
import com.lan4jn.file.service.StorageHealthService;
import com.lan4jn.file.service.StorageTrashService;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import com.lan4jn.file.storage.replication.StorageReconcileService;
import com.lan4jn.file.storage.replication.StorageReplicationEngine;
import com.lan4jn.file.storage.replication.StorageReplicationService;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import com.lan4jn.file.storage.StorageConfiguration;
import org.junit.jupiter.api.io.TempDir;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StorageAgentOnlineIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final String TOKEN = "aa98d9a9a1b3823304dab843598878dd760f62276820e316c8f0798b49106004b";
    private static final String API = "/agent/api";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @TempDir Path temp;

    @Test
    void configuresProbesAndImportsARemoteAgentWithoutDisclosingItsCredentials() throws Exception {
        String secret = "remote-agent-gateway-test-token-fixture-only";
        Path tokenFile = Files.writeString(temp.resolve("remote-private-token.txt"), secret);
        String reference = "file:" + tokenFile;
        Path remoteRoot = Files.createDirectory(temp.resolve("remote-data"));
        Files.createDirectory(remoteRoot.resolve("remote-physical"));
        AgentProperties data = properties();
        data.getData().setEnabled(true);
        data.getData().setRootDir(remoteRoot);
        data.getData().setToken(secret);
        data.getData().setTokenFile(temp.resolve("remote-data.token"));
        data.getData().setMinFreeSpaceBytes(0);
        try (var main = onlineMain(); var agent = agent(properties(), null); var remote = agent(data, null)) {
            agent.start();
            remote.start();
            String base = base(agent);
            String endpoint = base(remote);
            assertThat(ok(client, base, "GET", "/info", null).path("controlMode").asText()).isEqualTo("online");
            Map<String, String> config = Map.of("endpoint", endpoint, "dataToken", secret);
            var datasources = main.getBean(StorageDatasourceRepository.class);
            long countBeforeProbe = datasources.count();
            JsonNode unsavedProbe = ok(client, base, "POST", "/datasources/test",
                    Map.of("type", "REMOTE_AGENT", "config", config));
            assertThat(unsavedProbe.path("healthy").asBoolean()).isTrue();
            assertThat(datasources.count()).isEqualTo(countBeforeProbe);

            JsonNode saved = ok(client, base, "POST", "/datasources", Map.of("type", "REMOTE_AGENT",
                    "name", "Remote agent gateway", "config", config));
            String id = saved.path("id").asText();
            assertThat(id).isNotBlank();
            assertThat(datasources.findById(id).orElseThrow().getConfigJson()).contains("enc:v1:").doesNotContain(secret);
            String path = "/datasources/" + id;
            JsonNode updated = ok(client, base, "PUT", path,
                    Map.of("name", "Remote agent gateway edited", "config", Map.of("dataToken", reference)));
            assertThat(datasources.findById(id).orElseThrow().getConfigJson()).contains("remote-private-token.txt")
                    .doesNotContain(secret);
            JsonNode savedProbe = ok(client, base, "POST", "/datasources/test", Map.of("id", id));
            assertThat(savedProbe.path("healthy").asBoolean()).isTrue();
            JsonNode read = ok(client, base, "GET", path, null);
            assertThat(read.path("name").asText()).isEqualTo("Remote agent gateway edited");
            JsonNode listed = ok(client, base, "GET", "/datasources", null);
            assertThat(listed).anySatisfy(row -> assertThat(row.path("id").asText()).isEqualTo(id));
            for (JsonNode row : List.of(saved, updated, read)) {
                assertThat(row.path("type").asText()).isEqualTo("REMOTE_AGENT");
                assertThat(row.path("healthy").asBoolean()).isTrue();
                JsonNode masked = row.path("config");
                assertThat(masked.path("endpoint").asText()).isEqualTo(endpoint);
                assertThat(masked.path("dataTokenConfigured").asBoolean()).isTrue();
                assertThat(masked.path("dataTokenDisplay").asText()).isEqualTo("******");
                assertThat(masked.has("dataToken")).isFalse();
            }
            JsonNode scanned = ok(client, base, "GET", path + "/scan-zones", null);
            assertThat(scanned).singleElement().satisfies(row -> {
                assertThat(row.path("physicalName").asText()).isEqualTo("remote-physical");
                assertThat(row.path("alreadyImported").isBoolean()).isTrue();
                assertThat(row.path("alreadyImported").booleanValue()).isFalse();
            });
            JsonNode imported = ok(client, base, "POST", path + "/import-zones", Map.of("items", List.of(Map.of(
                    "physicalName", "remote-physical", "displayName", "Imported remote zone"))));
            assertThat(imported).singleElement().satisfies(row -> {
                assertThat(row.path("datasourceType").asText()).isEqualTo("REMOTE_AGENT");
                assertThat(main.getBean(ZoneRoutingStorageProvider.class).bucketExists(row.path("zoneId").asText())).isTrue();
            });
            for (JsonNode response : List.of(unsavedProbe, saved, updated, savedProbe, read, listed, scanned, imported)) {
                assertThat(response.toString()).doesNotContain(secret, "remote-private-token.txt", "enc:v1:");
            }
        }
    }

    @Test
    void forwardsAllNineReplicationRoutesToTheOnlineMain() throws Exception {
        try (var main = onlineMain(); var agent = agent(properties(), null)) {
            agent.start();
            String base = base(agent);
            assertThat(ok(client, base, "GET", "/info", null).path("controlMode").asText()).isEqualTo("online");
            exerciseReplicationRoutes(base, main.getBean(StorageReplicationTaskRepository.class));
        }
    }

    @Test
    void rejectsRecoveryWhenReplicationIsDisabledWithoutChangingFilesOrReplicaState() throws Exception {
        try (var main = onlineMain(false); var agent = agent(properties(), null)) {
            agent.start();
            String base = base(agent);
            Path primary = Files.createDirectory(temp.resolve("disabled-replication-primary"));
            Path backup = Files.createDirectory(temp.resolve("disabled-replication-backup"));
            String primaryId = ok(client, base, "POST", "/datasources", source("Disabled primary", primary))
                    .path("id").asText();
            String backupId = ok(client, base, "POST", "/datasources", source("Disabled backup", backup))
                    .path("id").asText();
            String zoneId = ok(client, base, "POST", "/zones", Map.of("datasourceId", primaryId,
                    "physicalName", "primary", "name", "Disabled replication zone")).path("zoneId").asText();
            String zone = "/zones/" + zoneId;
            String replicaId = ok(client, base, "POST", zone + "/replicas", Map.of("replicaDatasourceId", backupId,
                    "replicaPhysicalName", "backup", "syncMode", "ASYNC", "priority", 10, "enabled", true))
                    .path("id").asText();
            assertThat(replicaId).isNotBlank();
            Path backupZone = Files.createDirectory(backup.resolve("backup"));
            Files.writeString(backupZone.resolve("must-not-restore.txt"), "recovery disabled");
            var response = request(client, base, "POST", API + zone + "/recover", Map.of("replicaId", replicaId),
                    "X-Agent-Token", TOKEN);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
            assertThat(primary.resolve("primary/must-not-restore.txt")).doesNotExist();
            // Deleting an otherwise valid replica would be refused if the request left an incomplete-recovery marker.
            assertThat(ok(client, base, "DELETE", zone + "/replicas/" + replicaId, null).path("deleted").booleanValue())
                    .isTrue();
        }
    }

    private void exerciseReplicationRoutes(String base, StorageReplicationTaskRepository onlineTasks) throws Exception {
        JsonNode initial = ok(client, base, "GET", "/replication/overview", null);
        assertThat(initial.path("replicaCount").asLong(-1)).isZero();
        assertThat(initial.path("pendingTaskCount").asLong(-1)).isZero();
        assertThat(initial.path("deadTaskCount").asLong(-1)).isZero();
        Path primary = Files.createDirectory(temp.resolve("agent-replication-primary"));
        Path backup = Files.createDirectory(temp.resolve("agent-replication-backup"));
        String primaryId = ok(client, base, "POST", "/datasources", source("Agent replication primary", primary))
                .path("id").asText();
        String backupId = ok(client, base, "POST", "/datasources", source("Agent replication backup", backup))
                .path("id").asText();
        String zoneId = ok(client, base, "POST", "/zones", Map.of("datasourceId", primaryId,
                "physicalName", "primary-zone", "name", "Agent replication zone")).path("zoneId").asText();
        assertThat(zoneId).isNotBlank();
        String zone = "/zones/" + zoneId;
        String replicas = zone + "/replicas";
        String tasks = zone + "/replication-tasks";
        assertThat(ok(client, base, "GET", replicas, null)).isEmpty();
        JsonNode created = ok(client, base, "POST", replicas, Map.of("replicaDatasourceId", backupId,
                "replicaPhysicalName", "old-agent-backup", "syncMode", "SYNC", "priority", 27, "enabled", false));
        String replicaId = created.path("id").asText();
        assertThat(replicaId).isNotBlank();
        assertThat(created.path("replicaDatasourceId").asText()).isEqualTo(backupId);
        assertThat(created.path("replicaPhysicalName").asText()).isEqualTo("old-agent-backup");
        assertThat(created.path("enabled").isBoolean()).isTrue();
        assertThat(created.path("enabled").booleanValue()).isFalse();
        String replica = replicas + "/" + replicaId;
        JsonNode updated = ok(client, base, "PUT", replica, Map.of("replicaDatasourceId", backupId,
                "replicaPhysicalName", "agent-backup", "syncMode", "ASYNC", "priority", 3, "enabled", true));
        assertThat(updated.path("id").asText()).isEqualTo(replicaId);
        assertThat(updated.path("syncMode").asText()).isEqualTo("ASYNC");
        assertThat(updated.path("priority").asInt(-1)).isEqualTo(3);
        assertThat(updated.path("enabled").booleanValue()).isTrue();
        assertThat(ok(client, base, "GET", replicas, null)).containsExactly(updated);
        assertThat(ok(client, base, "GET", "/replication/overview", null).path("replicaCount").asLong(-1)).isEqualTo(1);
        assertThat(request(client, base, "GET", API + tasks + "?status=UNKNOWN", null,
                "X-Agent-Token", TOKEN).statusCode()).isEqualTo(400);
        assertThat(request(client, base, "GET", API + tasks + "?page=2147483647&size=100", null,
                "X-Agent-Token", TOKEN).statusCode()).isEqualTo(400);
        assertThat(request(client, base, "POST", API + zone + "/recover", Map.of(),
                "X-Agent-Token", TOKEN).statusCode()).isEqualTo(400);

        Path primaryZone = primary.resolve("primary-zone");
        Path backupZone = Files.createDirectory(backup.resolve("agent-backup"));
        Files.writeString(primaryZone.resolve("to-replicate.txt"), "queue for repair");
        JsonNode reconciled = ok(client, base, "POST", zone + "/reconcile", null);
        assertThat(reconciled.path("zoneId").asText()).isEqualTo(zoneId);
        assertThat(reconciled.path("checkedReplicaCount").asInt(-1)).isEqualTo(1);
        assertThat(reconciled.path("repairTasksQueued").asLong(-1)).isEqualTo(1);
        var task = onlineTasks.findAll().get(0);
        task.setStatus(Status.DEAD);
        onlineTasks.saveAndFlush(task);
        String status = "DEAD";
        JsonNode page = ok(client, base, "GET", tasks + "?status=" + status + "&page=0&size=1", null);
        assertThat(page.path("page").asInt(-1)).isZero();
        assertThat(page.path("size").asInt(-1)).isEqualTo(1);
        assertThat(page.path("total").asLong(-1)).isEqualTo(1);
        assertThat(page.path("items")).singleElement().satisfies(item -> {
            assertThat(item.path("status").asText()).isEqualTo(status);
            assertThat(item.path("objectKey").asText()).isEqualTo("to-replicate.txt");
        });
        assertThat(ok(client, base, "POST", tasks + "/retry-dead", null).path("retriedCount").asLong(-1))
                .isEqualTo(1);
        assertThat(ok(client, base, "GET", tasks + "?status=DEAD", null).path("total").asLong(-1)).isZero();

        Files.writeString(backupZone.resolve("to-replicate.txt"), "same size bytes!");
        Files.writeString(backupZone.resolve("from-replica.txt"), "recovered through agent");
        String recover = zone + "/recover?expectedDatasourceId=" + backupId + "&expectedPhysicalName=";
        var recoverBody = Map.of("replicaId", replicaId, "verifySha256", false);
        assertThat(request(client, base, "POST", API + recover + "stale-backup", recoverBody,
                "X-Agent-Token", TOKEN).statusCode()).isEqualTo(409);
        assertThat(primaryZone.resolve("from-replica.txt")).doesNotExist();
        JsonNode recovered = ok(client, base, "POST", recover + "agent-backup", recoverBody);
        assertThat(recovered.path("replicaId").asText()).isEqualTo(replicaId);
        assertThat(recovered.path("successCount").asLong(-1)).isEqualTo(1);
        assertThat(recovered.path("skippedCount").asLong(-1)).isEqualTo(1);
        assertThat(recovered.path("failures").isArray()).isTrue();
        assertThat(recovered.path("failures")).isEmpty();
        assertThat(primaryZone.resolve("from-replica.txt")).hasContent("recovered through agent");
        assertThat(primaryZone.resolve("to-replicate.txt")).hasContent("queue for repair");
        assertThat(ok(client, base, "DELETE", replica, null).path("deleted").booleanValue()).isTrue();
        assertThat(ok(client, base, "GET", replicas, null)).isEmpty();
        assertThat(ok(client, base, "GET", tasks, null).path("total").asLong(-1)).isZero();
    }

    @Test
    void forwardsTheWholeOnlineWorkflowAndHotReloadsTheMainRegistry() throws Exception {
        AgentProperties properties = properties();
        try (ConfigurableApplicationContext main = onlineMain(); var agent = agent(properties, null)) {
            agent.start();
            assertThat(properties.getControlTokenFile()).isRegularFile();
            var registry = main.getBean(DynamicStorageRegistry.class);
            var routing = main.getBean(ZoneRoutingStorageProvider.class);
            String base = base(agent);
            JsonNode info = ok(client, base, "GET", "/info", null);
            assertThat(info.path("controlMode").asText()).isEqualTo("online");
            assertThat(info.path("mainServerOnline").asBoolean()).isTrue();
            assertThat(info.path("mainServerPid").asLong()).isEqualTo(ProcessHandle.current().pid());
            assertThat(ok(client, base, "GET", "/health", null).path("providerType").asText()).isEqualTo("router");
            String originalDefault = defaultId(ok(client, base, "GET", "/datasources", null));
            Path root = Files.createDirectory(temp.resolve("online-root"));
            Map<String, Object> input = source("Online FS", root);
            assertThat(ok(client, base, "POST", "/datasources/test", input).path("healthy").asBoolean()).isTrue();
            String id = ok(client, base, "POST", "/datasources", input).path("id").asText();
            assertThat(id).isNotBlank();
            assertThat(registry.getProvider(id).providerType()).isEqualTo("fs");
            String path = "/datasources/" + id;
            assertThat(ok(client, base, "GET", path, null).path("name").asText()).isEqualTo("Online FS");
            assertThat(ok(client, base, "PUT", path, Map.of("name", "在线测试")).path("name").asText()).isEqualTo("在线测试");
            assertThat(registry.getManagedDatasource(id).entity().getName()).isEqualTo("在线测试");
            ok(client, base, "POST", path + "/default", null);
            assertThat(defaultId(ok(client, base, "GET", "/datasources", null))).isEqualTo(id);
            ok(client, base, "POST", "/datasources/" + originalDefault + "/default", null);
            Path existing = Files.createDirectory(root.resolve("existing-zone"));
            assertThat(ok(client, base, "GET", path + "/scan-zones", null)).anySatisfy(row -> {
                assertThat(row.path("physicalName").asText()).isEqualTo("existing-zone");
                assertThat(row.path("alreadyImported").asBoolean()).isFalse();
            });
            String imported = ok(client, base, "POST", path + "/import-zones", Map.of("items", List.of(Map.of(
                    "physicalName", "existing-zone", "displayName", "存量文件区")))).get(0).path("zoneId").asText();
            assertThat(routing.bucketExists(imported)).isTrue();
            String created = ok(client, base, "POST", "/zones", Map.of("datasourceId", id, "name", "新增区",
                    "physicalName", "new-zone", "description", "在线创建", "readOnly", true)).path("zoneId").asText();
            assertThat(routing.bucketExists(created)).isTrue();
            assertThat(root.resolve("new-zone")).isDirectory();
            assertThat(ok(client, base, "GET", "/zones", null)).anySatisfy(zone -> {
                assertThat(zone.path("zoneId").asText()).isEqualTo(created);
                assertThat(zone.path("displayName").asText()).isEqualTo("新增区");
                assertThat(zone.path("physicalName").asText()).isEqualTo("new-zone");
                assertThat(zone.path("datasourceId").asText()).isEqualTo(id);
                assertThat(zone.path("datasourceName").asText()).isEqualTo("在线测试");
                assertThat(zone.path("datasourceType").asText()).isEqualTo("FS");
                assertThat(zone.path("readOnly").asBoolean()).isTrue();
                assertThat(zone.path("description").asText()).isEqualTo("在线创建");
                assertThat(zone.path("objectCount").isNumber()).isTrue();
                assertThat(zone.path("totalSize").isNumber()).isTrue();
            });
            ok(client, base, "POST", path + "/toggle", Map.of("enabled", false));
            assertThat(registry.getManagedDatasource(id).entity().isEnabled()).isFalse();
            ok(client, base, "POST", path + "/toggle", Map.of("enabled", true));
            assertThat(registry.getManagedDatasource(id).entity().isEnabled()).isTrue();
            assertThat(request(client, base, "DELETE", API + "/zones/" + imported, null,
                    "X-Agent-Token", TOKEN).statusCode()).isEqualTo(400);
            ok(client, base, "DELETE", "/zones/" + imported + "?keepPhysicalData=true", null);
            ok(client, base, "DELETE", "/zones/" + created + "?keepPhysicalData=true", null);
            assertThat(existing).isDirectory();
            assertThat(routing.bucketExists(imported)).isFalse();
            assertThat(routing.bucketExists(created)).isFalse();
            ok(client, base, "DELETE", path, null);
            assertThat(ok(client, base, "GET", "/datasources", null)).noneSatisfy(row ->
                    assertThat(row.path("id").asText()).isEqualTo(id));
        }
    }

    @Test
    void preservesTheExactUnicodeIdentityOfLegacyZonesWhenForwarding() throws Exception {
        String decomposed = "cafe\u0301";
        String composed = "caf\u00e9";
        Path legacy = Files.createDirectory(temp.resolve("legacy"));
        Path intended = Files.createDirectory(legacy.resolve(decomposed));
        Files.createDirectory(legacy.resolve(composed));
        try (var main = onlineMain(); var agent = agent(properties(), null)) {
            var routing = main.getBean(ZoneRoutingStorageProvider.class);
            assertThat(routing.bucketExists(decomposed)).isTrue();
            assertThat(routing.bucketExists(composed)).isTrue();
            agent.start();
            ok(client, base(agent), "DELETE", "/zones/" + URLEncoder.encode(decomposed, StandardCharsets.UTF_8)
                    + "?keepPhysicalData=true", null);
            assertThat(routing.bucketExists(decomposed)).isFalse();
            assertThat(routing.bucketExists(composed)).isTrue();
            assertThat(intended).isDirectory();
        }
    }

    private AgentProperties properties() {
        AgentProperties properties = new AgentProperties();
        properties.setPort(0);
        properties.getSsl().setEnabled(false);
        properties.setControlTokenFile(temp.resolve("control.token"));
        return properties;
    }

    private StandardEnvironment environment(boolean replicationEnabled) {
        var environment = new StandardEnvironment();
        String jdbcUrl = "jdbc:sqlite:" + temp.resolve("agent.db");
        environment.getPropertySources().addFirst(new MapPropertySource("storageAgentTest", Map.ofEntries(
                Map.entry("spring.datasource.url", jdbcUrl),
                Map.entry("spring.datasource.hikari.jdbc-url", jdbcUrl),
                Map.entry("spring.datasource.driver-class-name", "org.sqlite.JDBC"),
                Map.entry("spring.jpa.database-platform", "com.lan4jn.file.config.StorageSqliteDialect"),
                Map.entry("spring.jpa.hibernate.ddl-auto", "update"),
                Map.entry("spring.sql.init.mode", "never"),
                Map.entry("jwt.secret", "isolated-storage-agent-server-test-secret"),
                Map.entry("storage.type", "fs"),
                Map.entry("storage.local.root-dir", temp.resolve("legacy").toString()),
                Map.entry("storage.local.min-free-space-bytes", "0"),
                Map.entry("storage.routing.enabled", "true"),
                Map.entry("storage.replication.enabled", Boolean.toString(replicationEnabled)),
                Map.entry("storage.control.enabled", "true"),
                Map.entry("storage.control.port", "0"),
                Map.entry("storage.control.token-file", properties().getControlTokenFile().toString())
        )));
        return environment;
    }

    private ConfigurableApplicationContext onlineMain() {
        return onlineMain(true);
    }

    private ConfigurableApplicationContext onlineMain(boolean replicationEnabled) {
        var isolated = environment(replicationEnabled);
        return new SpringApplicationBuilder(OnlineConfiguration.class).web(WebApplicationType.NONE)
                .environment(isolated).initializers(context -> context.getEnvironment().getPropertySources()
                        .addFirst(isolated.getPropertySources().get("storageAgentTest")), new SqliteStorageStartupLease())
                .registerShutdownHook(false).run("--spring.config.location=optional:classpath:/isolated-agent-test/");
    }

    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class, JacksonAutoConfiguration.class})
    // Explicit maintenance operations only; this context does not enable scheduling.
    @EnableConfigurationProperties(StorageReplicationProperties.class)
    @Import({DynamicStorageRegistry.class, StorageSecretProtector.class, StorageDatasourceConfigCodec.class,
            StorageConfiguration.class, MinioConfig.class, LocalStorageOperations.class, StorageDatasourceAdminService.class,
            StorageHealthService.class, OperationLogService.class, StorageTrashService.class,
            LocalControlServer.class, LocalControlProperties.class, AppInfoService.class,
            PermissionAssertService.class, PermissionResolverService.class, StorageReplicationEngine.class,
            StorageReplicationService.class, StorageReconcileService.class})
    @ComponentScan(basePackageClasses = LocalStorageOperations.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = "com\\.lan4jn\\.file\\.service\\.BucketService"))
    @EnableJpaRepositories(basePackageClasses = StorageDatasourceRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {
                    BucketStatsSnapshotRepository.class, OperationLogRepository.class, RoleBucketPermissionRepository.class,
                    StorageBucketRepository.class, StorageDatasourceRepository.class, StorageObjectRepository.class,
                    StorageReplicationTaskRepository.class, StorageZoneRepository.class, StorageZoneReplicaRepository.class,
                    TransferUploadSessionRepository.class, UserRepository.class}))
    @TestConfiguration(proxyBeanMethods = false)
    static class OnlineConfiguration {
        @Bean
        static PersistenceManagedTypes storageManagedTypes() {
            Class<?>[] entities = {BucketStatsSnapshot.class, OperationLog.class, Permission.class, Role.class,
                    RoleBucketPermission.class, StorageBucketEntity.class, StorageDatasourceEntity.class,
                    StorageObjectEntity.class, StorageReplicationTaskEntity.class, StorageZoneEntity.class,
                    StorageZoneReplicaEntity.class, TransferUploadSession.class, User.class};
            return PersistenceManagedTypes.of(Arrays.stream(entities).map(Class::getName).toArray(String[]::new));
        }
    }

    private StorageAgentServer agent(AgentProperties properties, AgentTls tls) {
        return new StorageAgentServer(properties, TOKEN, tls,
                new AgentStorageGateway(properties, JSON), JSON);
    }

    private static String defaultId(JsonNode datasources) {
        for (JsonNode row : datasources) {
            if (row.path("defaultSource").asBoolean()) {
                return row.path("id").asText();
            }
        }
        throw new AssertionError("No default datasource");
    }

    private static Map<String, Object> source(String name, Path root) {
        return Map.of("name", name, "type", "FS", "config", Map.of("rootDir", root.toString(), "minFreeSpaceBytes", 0));
    }

    private static String base(StorageAgentServer agent) {
        return "http://127.0.0.1:" + agent.getPort();
    }

    private static JsonNode ok(HttpClient client, String base, String method, String path, Object body) throws Exception {
        var response = request(client, base, method, API + path, body, "Authorization", "Bearer " + TOKEN);
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json; charset=UTF-8");
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> request(HttpClient client, String base, String method, String path,
                                                Object body, String authHeader, String authValue) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30));
        if (authHeader != null) {
            builder.header(authHeader, authValue);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
