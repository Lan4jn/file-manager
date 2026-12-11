package com.lan4jn.file.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.agent.AgentProperties;
import com.lan4jn.file.agent.AgentStorageGateway;
import com.lan4jn.file.agent.ScopedTransferTicket;
import com.lan4jn.file.agent.StorageAgentServer;
import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.dto.ImportZonesRequest;
import com.lan4jn.file.dto.MultipartUploadInitRequest;
import com.lan4jn.file.dto.ScannedPhysicalZoneDTO;
import com.lan4jn.file.dto.TransferUploadSessionRequest;
import com.lan4jn.file.dto.StorageDatasourceSaveRequest;
import com.lan4jn.file.dto.StorageDatasourceTestRequest;
import com.lan4jn.file.dto.StorageHealthResponse;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.repository.StorageDatasourceRepository;
import com.lan4jn.file.repository.StorageReplicationTaskRepository;
import com.lan4jn.file.repository.TransferUploadSessionRepository;
import com.lan4jn.file.storage.StorageConfiguration;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import com.lan4jn.file.storage.replication.StorageReplicationEngine;
import com.lan4jn.file.storage.replication.StorageReplicationService;
import com.lan4jn.file.storage.replication.StorageReconcileService;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.StorageDatasourceConfigCodec;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = RemoteAgentMainServiceIntegrationTest.MainServiceConfiguration.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class RemoteAgentMainServiceIntegrationTest {
    private static final String TOKEN = "remote-test-only-token-7a61af3ef6634c918cb7cb289254265c";
    private static final String CONTROL_TOKEN = "control-test-only-token-a14275ffd54641879902aa0fada7c147";
    private static final String PUBLIC_URL = "http://download.internal/remote";
    private static final String PHYSICAL_ZONE = "agent-physical";

    @TempDir static Path isolatedMain;
    @TempDir Path temp;

    @Autowired StorageDatasourceAdminService admin;
    @Autowired StorageDatasourceRepository datasources;
    @Autowired ZoneRoutingStorageProvider routing;
    @Autowired StorageHealthService health;
    @Autowired ObjectMapper json;
    @Autowired TransferUploadSessionRepository uploads;
    @Autowired StorageReplicationService replication;
    @Autowired StorageReplicationTaskRepository tasks;
    @MockBean OperationLogService audit;
    @MockBean PermissionAssertService permissions;

    @Test
    void probesHotLoadsAndImportsAnAgentThenRoutesObjectsAndAggregatesTrash() throws Exception {
        Path remoteRoot = Files.createDirectory(temp.resolve("remote"));
        Files.createDirectory(remoteRoot.resolve(PHYSICAL_ZONE));
        try (StorageAgentServer agent = startAgent(remoteRoot)) {
            String endpoint = "http://127.0.0.1:" + agent.getPort();
            var probe = new StorageDatasourceTestRequest();
            probe.setType("REMOTE_AGENT");
            probe.setConfig(Map.of("endpoint", endpoint, "dataToken", TOKEN));
            assertThat(admin.asLocalAgent(() -> admin.testConnection(probe)).healthy()).isTrue();
            assertThat(datasources.findAll()).noneSatisfy(row -> assertThat(row.getType()).isEqualTo("REMOTE_AGENT"));

            var request = new StorageDatasourceSaveRequest();
            request.setName("Remote integration");
            request.setType("REMOTE_AGENT");
            request.setConfig(Map.of("endpoint", endpoint, "dataToken", TOKEN));
            var created = admin.asLocalAgent(() -> admin.createDatasource(request));
            assertThat(created.healthy()).isTrue();
            assertThat(created.config()).containsEntry("dataTokenDisplay", "******").doesNotContainKey("dataToken");
            assertThat(datasources.findById(created.id()).orElseThrow().getConfigJson()).contains("enc:v1:")
                    .doesNotContain(TOKEN);

            assertThat(admin.asLocalAgent(() -> admin.scanPhysicalZones(created.id())))
                    .extracting(ScannedPhysicalZoneDTO::physicalName).containsExactly(PHYSICAL_ZONE);
            var imported = admin.asLocalAgent(() -> admin.importPhysicalZones(created.id(), new ImportZonesRequest(
                    List.of(new ImportZonesRequest.ImportZoneItem(PHYSICAL_ZONE, "远端文件区", null, false)))));
            String zoneId = imported.get(0).getZoneId();
            assertThat(imported.get(0).getDatasourceType()).isEqualTo("REMOTE_AGENT");
            assertThat(routing.getPublicObjectBase(zoneId)).isEmpty();
            assertThat(routing.supportsPresignedUrl(zoneId)).isFalse();
            var publicAccess = new StorageDatasourceSaveRequest();
            publicAccess.setConfig(Map.of("publicUrl", PUBLIC_URL));
            assertThat(admin.asLocalAgent(() -> admin.updateDatasource(created.id(), publicAccess)).healthy()).isTrue();
            assertThat(routing.getPublicObjectBase(zoneId)).isEmpty();
            assertThat(routing.supportsPresignedUrl(zoneId)).isTrue();
            String uploadUrl = routing.getPresignedUploadUrl(zoneId, "new.txt", 60, 128L);
            String ticketPrefix = PUBLIC_URL + "/agent/data/v1/direct/upload?ticket=";
            assertThat(uploadUrl).startsWith(ticketPrefix).doesNotContain(TOKEN);
            var upload = ScopedTransferTicket.verify(TOKEN, uploadUrl.substring(ticketPrefix.length()), "PUT");
            assertThat(upload.zone()).isEqualTo(PHYSICAL_ZONE);
            assertThat(upload.key()).isEqualTo("new.txt");
            assertThat(upload.maxSize()).isEqualTo(128L);
            byte[] bytes = "through the remote datasource".getBytes(StandardCharsets.UTF_8);
            routing.putObject(zoneId, "sample.txt", new ByteArrayInputStream(bytes), bytes.length, "text/plain");
            try (var downloaded = routing.getObject(zoneId, "sample.txt", 8L, 3L)) {
                assertThat(new String(downloaded.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("the");
            }
            assertThat(remoteRoot.resolve(PHYSICAL_ZONE).resolve("sample.txt")).hasBinaryContent(bytes);
            routing.deleteObject(zoneId, "sample.txt");
            assertThat(routing.listTrash(null)).extracting(TrashEntry::zoneName).containsExactly(zoneId);
            assertThatThrownBy(() -> routing.deleteZone(zoneId, true)).isInstanceOf(StorageException.class)
                    .hasMessageContaining("回收站");

            var diagnostic = StorageHealthResponse.from(health.getHealth());
            assertThat(diagnostic.supportsTrash()).isTrue();
            assertThat(diagnostic.trashItemCount()).isEqualTo(1);
            assertThat(diagnostic.datasources()).anySatisfy(source -> {
                assertThat(source.id()).isEqualTo(created.id());
                assertThat(source.type()).isEqualTo("REMOTE_AGENT");
                assertThat(source.healthy()).isTrue();
                assertThat(source.zoneCount()).isEqualTo(1);
            });
            assertThat(json.writeValueAsString(diagnostic)).doesNotContain(TOKEN, endpoint, PUBLIC_URL,
                    "certSha256", "dataToken", "activeKeyId");

            assertThat(routing.updateZone(zoneId, "改为只读", null, true)).hasValueSatisfying(zone -> {
                assertThat(zone.isReadOnly()).isTrue();
                assertThat(zone.getPhysicalName()).isEqualTo(PHYSICAL_ZONE);
                assertThat(zone.getDatasourceId()).isEqualTo(created.id());
            });
            assertThatThrownBy(() -> routing.getPresignedUploadUrl(zoneId, "blocked.txt", 60, 128L))
                    .isInstanceOf(StorageException.class).hasMessageContaining("只读");
            byte[] priorUpload = "issued before read-only".getBytes(StandardCharsets.UTF_8);
            var directUpload = HttpRequest.newBuilder(URI.create(endpoint + uploadUrl.substring(PUBLIC_URL.length())))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(priorUpload)).build();
            assertThat(HttpClient.newHttpClient().send(directUpload, HttpResponse.BodyHandlers.discarding()).statusCode())
                    .isEqualTo(200);
            assertThat(remoteRoot.resolve(PHYSICAL_ZONE).resolve("new.txt")).hasBinaryContent(priorUpload);
            assertThat(routing.updateZone(zoneId, "远端文件区", null, false)).hasValueSatisfying(zone ->
                    assertThat(zone.isReadOnly()).isFalse());

            var update = new StorageDatasourceSaveRequest();
            update.setReadOnly(true);
            assertThat(admin.asLocalAgent(() -> admin.updateDatasource(created.id(), update)).healthy()).isTrue();
            assertThat(routing.supportsTrash(zoneId)).isFalse();
            assertThat(routing.listTrash(null)).isEmpty();
            String downloadPrefix = PUBLIC_URL + "/agent/data/v1/direct/download?ticket=";
            String downloadUrl = routing.getPresignedDownloadUrl(zoneId, "sample.txt", "receipt.txt", 60);
            assertThat(downloadUrl).startsWith(downloadPrefix).doesNotContain(TOKEN);
            var download = ScopedTransferTicket.verify(TOKEN, downloadUrl.substring(downloadPrefix.length()), "GET");
            assertThat(download.zone()).isEqualTo(PHYSICAL_ZONE);
            assertThat(download.key()).isEqualTo("sample.txt");
            assertThat(download.fileName()).isEqualTo("receipt.txt");
            assertThatThrownBy(() -> routing.getPresignedUploadUrl(zoneId, "new.txt", 60, 128L))
                    .isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> routing.deleteObject(zoneId, "other.txt")).isInstanceOf(StorageException.class);
        }
    }

    @Test
    void confirmsAnAlreadyIssuedRemoteDirectUploadAndQueuesItsReplicationAfterZoneTurnsReadOnly() throws Exception {
        byte[] content = "old direct ticket".getBytes(StandardCharsets.UTF_8);
        Path root = Files.createDirectory(temp.resolve("direct-primary"));
        try (var agent = startAgent(root)) {
            String endpoint = "http://127.0.0.1:" + agent.getPort();
            String zoneId = createRemoteZone(endpoint, "direct primary", "direct-primary");
            String backupId = createBackup("direct backup");
            var replica = replication.addReplica(zoneId, backupId, "old-direct-backup",
                    com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode.ASYNC, 1, true);
            var config = mock(ConfigService.class);
            when(config.getUploadTransportPriority()).thenReturn(List.of("DIRECT"));
            var fileService = new FileService(routing, config);
            org.springframework.test.util.ReflectionTestUtils.setField(fileService, "presignedExpirySeconds", 60);
            var tickets = new TransferSessionService();
            var proxy = new TransferProxyService(config, fileService, permissions, tickets, null, null);
            setOperator("uploader");
            var request = new TransferUploadSessionRequest();
            request.setBucket(zoneId);
            request.setFileName("direct.txt");
            request.setSize((long) content.length);
            var prior = proxy.createUploadSession(request);
            assertThat(prior.getUploadToken()).isNotBlank();
            routing.updateZone(zoneId, "direct locked", null, true);
            assertThatThrownBy(() -> proxy.createUploadSession(request)).isInstanceOf(IllegalStateException.class);
            var put = HttpRequest.newBuilder(URI.create(prior.getUploadUrl())).PUT(HttpRequest.BodyPublishers
                    .ofByteArray(content)).build();
            assertThat(HttpClient.newHttpClient().send(put, HttpResponse.BodyHandlers.discarding()).statusCode())
                    .isEqualTo(200);
            setOperator("different-owner");
            assertThatThrownBy(() -> proxy.completeUpload(prior.getUploadToken())).isInstanceOf(SecurityException.class);
            setOperator("uploader");
            assertThatThrownBy(() -> proxy.completeUpload(tickets.issueFileDownloadToken("uploader", zoneId,
                    prior.getObjectName(), "direct.txt"))).isInstanceOf(IllegalArgumentException.class);
            assertThat(proxy.completeUpload(prior.getUploadToken()).getSize()).isEqualTo(content.length);
            assertThat(root.resolve("direct-primary/direct.txt")).hasBinaryContent(content);
            assertThat(tasks.findByZoneIdAndStatus(zoneId, com.lan4jn.file.entity.StorageReplicationTaskEntity.Status.PENDING))
                    .singleElement().satisfies(task -> {
                        assertThat(task.getReplicaId()).isEqualTo(replica.getId());
                        assertThat(task.getObjectKey()).isEqualTo("direct.txt");
                        assertThat(task.getOperation()).isEqualTo(com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation.PUT);
                    });
        }
    }

    @Test
    void continuesOnlyExistingMultipartSessionsAfterZoneTurnsReadOnly() throws Exception {
        byte[] content = "existing multipart".getBytes(StandardCharsets.UTF_8);
        Path root = Files.createDirectory(temp.resolve("multipart-primary"));
        try (var agent = startAgent(root)) {
            String zoneId = createRemoteZone("http://127.0.0.1:" + agent.getPort(), "multipart primary", "parts-primary");
            String backupId = createBackup("multipart backup");
            replication.addReplica(zoneId, backupId, "old-multipart-backup",
                    com.lan4jn.file.entity.StorageZoneReplicaEntity.SyncMode.ASYNC, 1, true);
            var fileService = new FileService(routing, mock(ConfigService.class));
            var multipart = new TransferMultipartUploadService(routing, uploads, fileService, permissions, 5L * 1024 * 1024,
                    1, 60_000L);
            setOperator("uploader");
            var existing = multipartRequest(zoneId, "finish.bin", "known-file", content.length);
            var id = multipart.initSession(existing).getSessionId();
            var abortId = multipart.initSession(multipartRequest(zoneId, "abort.bin", "abort-file", content.length)).getSessionId();
            var expiryId = multipart.initSession(multipartRequest(zoneId, "expire.bin", "expire-file", content.length)).getSessionId();
            var expired = uploads.findById(expiryId).orElseThrow();
            expired.setExpireTime(0L);
            uploads.saveAndFlush(expired);
            routing.updateZone(zoneId, "multipart locked", null, true);
            assertThatThrownBy(() -> multipart.initSession(multipartRequest(zoneId, "new.bin", "new-file", content.length)))
                    .isInstanceOf(StorageException.class).hasMessageContaining("只读");
            setOperator("different-owner");
            assertThatThrownBy(() -> multipart.uploadPart(id, 1, new ByteArrayInputStream(content), content.length))
                    .isInstanceOf(SecurityException.class);
            setOperator("uploader");
            assertThatThrownBy(() -> multipart.uploadPart(expiryId, 1, new ByteArrayInputStream(content), content.length))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("过期");
            multipart.uploadPart(id, 1, new ByteArrayInputStream(content), content.length);
            assertThat(multipart.initSession(existing).getUploadedParts()).hasSize(1);
            assertThat(multipart.completeSession(id, null).getSize()).isEqualTo(content.length);
            multipart.abortSession(abortId);
            assertThat(root.resolve("parts-primary/finish.bin")).hasBinaryContent(content);
            assertThat(root.resolve("parts-primary/abort.bin")).doesNotExist();
            assertThat(uploads.findById(abortId).orElseThrow().getStatus()).isEqualTo("ABORTED");
            assertThat(tasks.findByZoneIdAndStatus(zoneId, com.lan4jn.file.entity.StorageReplicationTaskEntity.Status.PENDING))
                    .singleElement().satisfies(task -> assertThat(task.getObjectKey()).isEqualTo("finish.bin"));
        }
    }

    private String createRemoteZone(String endpoint, String sourceName, String zoneName) {
        var request = new StorageDatasourceSaveRequest();
        request.setName(sourceName);
        request.setType("REMOTE_AGENT");
        request.setConfig(Map.of("endpoint", endpoint, "publicUrl", endpoint, "dataToken", TOKEN));
        var source = admin.asLocalAgent(() -> admin.createDatasource(request));
        return routing.createZone(source.id(), zoneName, zoneName, null, false).getId();
    }

    private String createBackup(String name) throws Exception {
        var request = new StorageDatasourceSaveRequest();
        request.setName(name);
        request.setType("FS");
        request.setConfig(Map.of("rootDir", Files.createDirectory(temp.resolve(name)).toString(), "minFreeSpaceBytes", 0));
        return admin.asLocalAgent(() -> admin.createDatasource(request)).id();
    }

    private void setOperator(String username) {
        when(permissions.currentSnapshot()).thenReturn(new PermissionSnapshot(1L, username, false, Set.of(), Set.of(),
                Set.of(), Map.of()));
    }

    private static MultipartUploadInitRequest multipartRequest(String zoneId, String fileName, String fingerprint, long size) {
        var request = new MultipartUploadInitRequest();
        request.setBucket(zoneId);
        request.setFileName(fileName);
        request.setFileFingerprint(fingerprint);
        request.setSize(size);
        return request;
    }
    private StorageAgentServer startAgent(Path root) throws Exception {
        var config = new AgentProperties();
        config.setPort(0);
        config.setTokenFile(temp.resolve("control.token"));
        config.setControlTokenFile(temp.resolve("main.token"));
        config.getSsl().setEnabled(false);
        config.getData().setEnabled(true);
        config.getData().setRootDir(root);
        config.getData().setToken(TOKEN);
        config.getData().setTokenFile(temp.resolve("data.token"));
        config.getData().setMinFreeSpaceBytes(0);
        var gateway = new AgentStorageGateway(config, json);
        var server = new StorageAgentServer(config, CONTROL_TOKEN, null, gateway, json);
        try {
            server.start();
            return server;
        } catch (Exception failure) {
            server.close();
            throw failure;
        }
    }

    @DynamicPropertySource
    static void useIsolatedStorage(DynamicPropertyRegistry properties) throws Exception {
        Path root = Files.createDirectories(isolatedMain.resolve("main"));
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + isolatedMain.resolve("main.db"));
        properties.add("spring.datasource.hikari.jdbc-url", () -> "jdbc:sqlite:" + isolatedMain.resolve("main.db"));
        properties.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        properties.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        properties.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        properties.add("spring.sql.init.mode", () -> "never");
        properties.add("storage.type", () -> "fs");
        properties.add("storage.routing.enabled", () -> "true");
        properties.add("storage.replication.enabled", () -> "true");
        properties.add("storage.fs.root-dir", root::toString);
        properties.add("storage.fs.min-free-space-bytes", () -> "0");
        properties.add("storage.local.root-dir", root::toString);
        properties.add("jwt.secret", () -> "main-integration-test-only-secret-key");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {StorageDatasourceEntity.class, OperationLog.class})
    @EnableJpaRepositories(basePackageClasses = StorageDatasourceRepository.class)
    @Import({DynamicStorageRegistry.class, StorageDatasourceConfigCodec.class, StorageSecretProtector.class,
            StorageConfiguration.class, StorageDatasourceAdminService.class, StorageTrashService.class,
            StorageHealthService.class, StorageReplicationProperties.class, StorageReplicationEngine.class, StorageReconcileService.class, StorageReplicationService.class})
    static class MainServiceConfiguration {
    }
}
