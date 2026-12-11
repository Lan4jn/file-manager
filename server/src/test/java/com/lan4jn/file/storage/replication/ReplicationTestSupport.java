package com.lan4jn.file.storage.replication;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.agent.AgentProperties;
import com.lan4jn.file.agent.AgentStorageGateway;
import com.lan4jn.file.agent.StorageAgentServer;
import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.repository.StorageBucketRepository;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageObjectRepository;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.StorageZoneReplicaRepository;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.MinioStorageProvider;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.StorageDatasourceType;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false)
@ContextConfiguration(classes = ReplicationTestSupport.JpaConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext
@Execution(ExecutionMode.SAME_THREAD)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
abstract class ReplicationTestSupport {
    static final String PRIMARY = "primary";
    static final String BACKUP = "backup";
    static final String PRIMARY_BUCKET = "primary-files";
    static final String BACKUP_BUCKET = "backup-files";
    static final String CONTENT_TYPE = "text/plain";
    static final String DATA_TOKEN = "replication-test-only-data-token-7ae03b1a73174277";

    @TempDir Path temp;

    @Autowired StorageDatasourceRepository datasources;
    @Autowired StorageZoneRepository zones;
    @Autowired StorageZoneReplicaRepository replicas;
    @Autowired StorageReplicationTaskRepository tasks;
    @Autowired StorageBucketRepository buckets;
    @Autowired StorageObjectRepository objects;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired DynamicStorageRegistry registry;
    @Autowired StorageDatasourceConfigCodec configs;
    @Autowired ObjectMapper json;

    final MutableClock clock = new MutableClock();
    StorageReplicationProperties properties;
    StorageReplicationEngine engine;
    PrimaryCircuitBreaker breaker;
    ZoneRoutingStorageProvider routing;
    String zone;
    Path primaryRoot;
    Path backupRoot;
    private StorageAgentServer agent;

    static void isolatedSqlite(DynamicPropertyRegistry properties, Path databaseDirectory) {
        Path database = databaseDirectory.resolve("replication.sqlite").toAbsolutePath();
        properties.add("replication.test.jdbc-url", () -> "jdbc:sqlite:" + database);
        properties.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        properties.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        properties.add("spring.sql.init.mode", () -> "never");
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("spring.liquibase.enabled", () -> "false");
    }

    @BeforeEach
    void setUpReplication() throws IOException {
        tasks.deleteAllInBatch();
        replicas.deleteAllInBatch();
        zones.deleteAllInBatch();
        objects.deleteAllInBatch();
        buckets.deleteAllInBatch();
        datasources.deleteAllInBatch();
        // 登记真实 FS 默认源，避免 registry 引导任何传统数据源配置。
        saveSource(DynamicStorageRegistry.DEFAULT_DATASOURCE_ID, StorageDatasourceType.FS,
                localConfig(Files.createDirectory(temp.resolve("unused-default-root"))));
        primaryRoot = Files.createDirectory(temp.resolve(PRIMARY));
        backupRoot = Files.createDirectory(temp.resolve(BACKUP));
        saveSource(PRIMARY, StorageDatasourceType.FS, localConfig(primaryRoot));
        registry.reloadAll();

        properties = new StorageReplicationProperties();
        properties.setEnabled(true);
        properties.setCircuitFailureThreshold(1);
        properties.setCircuitOpenDurationMs(60_000);
        engine = newEngine();
        breaker = new PrimaryCircuitBreaker(properties, clock);
        var reads = new ReplicationReadRouter(properties, registry, replicas, tasks, breaker);
        routing = new ZoneRoutingStorageProvider(registry, zones, engine, reads);
        zone = routing.createZone(PRIMARY, "文件区", PRIMARY_BUCKET, null, false).getId();
    }

    @AfterEach
    void closeBackup() {
        try {
            // 缓存按 ID 钉住本地加密根；从数据库注销后再驱逐，避免上个用例的根目录泄漏。
            datasources.deleteById(BACKUP);
            registry.evictDatasource(BACKUP);
        } finally {
            if (agent != null) {
                agent.close();
            }
        }
    }

    final StorageReplicationEngine newEngine() {
        return new StorageReplicationEngine(properties, replicas, tasks, zones, registry, transactionManager, clock);
    }

    final void encryptedBackup() {
        saveSource(BACKUP, StorageDatasourceType.LOCAL_ENCRYPTED, Map.of("rootDir", backupRoot.toString(),
                "minFreeSpaceBytes", 0, "encryptionEnabled", true, "activeKeyId", "replication-test-key",
                "masterKey", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="));
        registry.reloadDatasource(BACKUP);
        backup().createBucket(BACKUP_BUCKET);
    }

    final void remoteBackup() throws Exception {
        Files.createDirectory(backupRoot.resolve(BACKUP_BUCKET));
        var config = new AgentProperties();
        config.setPort(0);
        config.setTokenFile(temp.resolve("control.token"));
        config.setControlTokenFile(temp.resolve("main.token"));
        config.getSsl().setEnabled(false);
        config.getData().setEnabled(true);
        config.getData().setRootDir(backupRoot);
        config.getData().setToken(DATA_TOKEN);
        config.getData().setTokenFile(temp.resolve("data.token"));
        config.getData().setMinFreeSpaceBytes(0);
        var gateway = new AgentStorageGateway(config, json);
        agent = new StorageAgentServer(config, "replication-test-only-control-token-1c03c196", null, gateway, json);
        agent.start();
        saveSource(BACKUP, StorageDatasourceType.REMOTE_AGENT, Map.of(
                "endpoint", "http://127.0.0.1:" + agent.getPort(), "dataToken", DATA_TOKEN));
        registry.reloadDatasource(BACKUP);
    }

    final StorageZoneReplicaEntity relation(StorageZoneReplicaEntity.SyncMode mode) {
        var row = new StorageZoneReplicaEntity();
        row.setZoneId(zone);
        row.setReplicaDatasourceId(BACKUP);
        row.setReplicaPhysicalName(BACKUP_BUCKET);
        row.setSyncMode(mode);
        row.setPriority(1);
        row.setEnabled(true);
        row.setCreateTime(clock.millis());
        row.setUpdateTime(clock.millis());
        return replicas.saveAndFlush(row);
    }

    final void enableSource(String id, boolean enabled) {
        var source = datasources.findById(id).orElseThrow();
        source.setEnabled(enabled);
        datasources.saveAndFlush(source);
        registry.reloadDatasource(id);
    }

    final ObjectStorageProvider primary() {
        return registry.getProvider(PRIMARY);
    }

    final ObjectStorageProvider backup() {
        return registry.getProvider(BACKUP);
    }

    final void put(String key, String body) {
        put(routing, zone, key, body.getBytes(StandardCharsets.UTF_8));
    }

    static void put(ObjectStorageProvider provider, String bucket, String key, byte[] body) {
        provider.putObject(bucket, key, new ByteArrayInputStream(body), body.length, CONTENT_TYPE);
    }

    static byte[] bytes(ObjectStorageProvider provider, String bucket, String key, Long offset, Long length)
            throws IOException {
        try (var data = provider.getObject(bucket, key, offset, length)) {
            return data.readAllBytes();
        }
    }

    static String text(ObjectStorageProvider provider, String bucket, String key) throws IOException {
        return new String(bytes(provider, bucket, key, null, null), StandardCharsets.UTF_8);
    }

    final void drain() {
        for (int i = 0; i < 32; i++) {
            if (!engine.runOne()) {
                return;
            }
        }
        throw new AssertionError("手动运行 32 次后仍未清空到期复制任务");
    }

    private void saveSource(String id, StorageDatasourceType type, Map<String, Object> config) {
        var row = new StorageDatasourceEntity();
        row.setId(id);
        row.setName(id);
        row.setType(type.name());
        row.setConfigJson(configs.prepareAdminConfig(type, null, config, true));
        row.setDefaultSource(DynamicStorageRegistry.DEFAULT_DATASOURCE_ID.equals(id));
        row.setEnabled(true);
        datasources.saveAndFlush(row);
    }

    private static Map<String, Object> localConfig(Path path) {
        return Map.of("rootDir", path.toString(), "minFreeSpaceBytes", 0);
    }

    static final class MutableClock extends Clock {
        private long current = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            assertThat(zone).isEqualTo(ZoneOffset.UTC);
            return this;
        }
        @Override public Instant instant() { return Instant.ofEpochMilli(current); }
        @Override public long millis() { return current; }
        void advance(long millis) { current += millis; }
    }

    // 由 @ContextConfiguration 显式注册的 lite 配置；不进入主应用组件扫描。
    @EntityScan(basePackageClasses = {StorageDatasourceEntity.class, OperationLog.class})
    @EnableJpaRepositories(basePackageClasses = StorageDatasourceRepository.class)
    static class JpaConfig {
        // 不使用应用 spring.datasource.*：没有 @TempDir URL 就启动失败，不存在默认库回退。
        @Bean DataSource dataSource(@Value("${replication.test.jdbc-url}") String jdbcUrl) {
            var datasource = new SQLiteDataSource();
            datasource.setUrl(jdbcUrl);
            return datasource;
        }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean StorageDatasourceConfigCodec configs(ObjectMapper json) {
            return new StorageDatasourceConfigCodec(json,
                    new StorageSecretProtector("replication-test-config-secret", ignored -> null));
        }
        @Bean DynamicStorageRegistry registry(ApplicationContext context, StorageDatasourceRepository datasources,
                StorageZoneRepository zones, StorageDatasourceConfigCodec configs) {
            var storage = new StorageProperties();
            storage.setType("fs");
            return new DynamicStorageRegistry(datasources, zones, configs, new StandardEnvironment(), storage,
                    context.getBeanProvider(MinioStorageProvider.class),
                    context.getBeanProvider(LocalEncryptedStorageProvider.class),
                    context.getBeanProvider(StorageBucketRepository.class),
                    context.getBeanProvider(StorageObjectRepository.class),
                    context.getBeanProvider(PlatformTransactionManager.class));
        }
    }
}
