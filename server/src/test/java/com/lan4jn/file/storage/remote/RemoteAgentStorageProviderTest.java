package com.lan4jn.file.storage.remote;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.agent.AgentProperties;
import com.lan4jn.file.agent.AgentStorageGateway;
import com.lan4jn.file.agent.AgentTls;
import com.lan4jn.file.agent.ScopedTransferTicket;
import com.lan4jn.file.agent.StorageAgentServer;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.routing.StorageDatasourceConfig;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RemoteAgentStorageProviderTest {
    private static final String DATA_TOKEN = "test-data-token-2c891d75ae244bfdb0da63f132980545";
    private static final String MANAGE_TOKEN = "test-manage-token-15203496ddae42efba532287bdc73657";
    private static final String PASSWORD = "test-keystore";

    @TempDir
    static Path temp;

    private static StorageAgentServer agent;
    private static String endpoint;
    private static String pin;
    private static HttpClient browser;

    @BeforeAll
    static void startAgent() throws Exception {
        AgentProperties properties = tlsProperties("current", null);
        AgentTls tls = AgentTls.load(properties);
        pin = tls.certSha256();
        agent = start(properties, tls);
        endpoint = "https://127.0.0.1:" + agent.getPort();

        KeyStore trust = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(temp.resolve("current.p12"))) {
            trust.load(input, PASSWORD.toCharArray());
        }
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, managers.getTrustManagers(), null);
        browser = HttpClient.newBuilder().sslContext(context).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterAll
    static void stopAgent() {
        if (agent != null) {
            agent.close();
        }
    }

    @Test
    void acceptsThePinnedLeafAndRejectsWrongPinHostnameAndToken() {
        try (var good = provider(endpoint, pin, null, DATA_TOKEN, false);
             var wrongPin = provider(endpoint, "00:".repeat(31) + "00", null, DATA_TOKEN, false);
             var wrongHost = provider(endpoint.replace("127.0.0.1", "localhost"), pin, null, DATA_TOKEN, false);
             var wrongToken = provider(endpoint, pin, null, MANAGE_TOKEN, false)) {
            assertThat(good.healthCheck().healthy()).isTrue();
            assertThat(wrongPin.healthCheck().healthy()).isFalse();
            assertThat(wrongHost.healthCheck().healthy()).isFalse();
            assertThat(wrongToken.healthCheck().healthy()).isFalse();
            assertThatThrownBy(() -> wrongToken.bucketExists("missing")).isInstanceOf(StorageException.class);
        }
    }

    @Test
    void connectsOverHttpOutsideTheOldHostAllowlistWithTheDataToken() throws Exception {
        // This loopback alias exercises the removed exact host allowlist without relying on LAN/DNS access.
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.2", 0), 0);
        server.createContext("/agent/data/v1/health", exchange -> {
            try (exchange) {
                if (!("Bearer " + DATA_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                byte[] body = bytes("{\"healthy\":true}");
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        String http = "http://127.0.0.2:" + server.getAddress().getPort();
        try (var withoutPin = provider(http, null, null, DATA_TOKEN, false);
             var withBlankPin = provider(http, " ", null, DATA_TOKEN, false);
             var withIgnoredPin = provider(http, "not-a-fingerprint", null, DATA_TOKEN, false);
             var withWrongToken = provider(http, null, null, MANAGE_TOKEN, false)) {
            assertThat(withoutPin.healthCheck().healthy()).isTrue();
            assertThat(withBlankPin.healthCheck().healthy()).isTrue();
            assertThat(withIgnoredPin.healthCheck().healthy()).isTrue();
            assertThat(withWrongToken.healthCheck().healthy()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requiresAPinForHttpsEvenOnLoopback() {
        assertThatThrownBy(() -> provider(endpoint, null, null, DATA_TOKEN, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
        assertThatThrownBy(() -> provider(endpoint, " ", null, DATA_TOKEN, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
    }

    @Test
    void rejectsExpiredLeafEvenWithMatchingPin() throws Exception {
        AgentProperties properties = tlsProperties("expired", "2020/01/01 00:00:00");
        AgentTls tls = AgentTls.load(properties);
        try (var expired = start(properties, tls);
             var remote = provider("https://127.0.0.1:" + expired.getPort(), tls.certSha256(), null, DATA_TOKEN, false)) {
            assertThat(remote.healthCheck().healthy()).isFalse();
            assertThatThrownBy(remote::listBuckets).isInstanceOf(StorageException.class);
        }
    }

    @Test
    void streamsObjectCrudAndPreservesLiteralKeysAndRanges() throws Exception {
        try (var remote = provider(endpoint, pin, null, DATA_TOKEN, false)) {
            String zone = "object-zone";
            String key = "目录 +/测试+#% .txt";
            assertThat(remote.bucketExists(zone)).isFalse();
            remote.createBucket(zone);
            assertThat(remote.bucketExists(zone)).isTrue();
            assertThat(remote.listBuckets()).extracting(StorageBucketInfo::name).contains(zone);
            assertThat(remote.objectExists(zone, key)).isFalse();
            assertThatThrownBy(() -> remote.statObject(zone, key)).isInstanceOf(StorageObjectNotFoundException.class);
            assertThatThrownBy(() -> remote.getObject(zone, key, null, null))
                    .isInstanceOf(StorageObjectNotFoundException.class);
            byte[] content = new byte[128 * 1024];
            for (int i = 0; i < content.length; i++) {
                content[i] = (byte) (i % 251);
            }
            try (var upload = new UploadStream(content)) {
                remote.putObject(zone, key, upload, content.length, "text/plain");
                assertThat(upload.closed).isFalse();
            }
            assertThat(remote.objectExists(zone, key)).isTrue();
            assertThat(remote.statObject(zone, key).size()).isEqualTo(content.length);
            assertThat(remote.listObjects(zone, "目录 +/", true)).extracting(StorageObjectSummary::objectName)
                    .contains(key);
            assertThat(read(remote, zone, key, null, null)).isEqualTo(content);
            assertThat(read(remote, zone, key, 8190L, 12L)).isEqualTo(Arrays.copyOfRange(content, 8190, 8202));
            assertThat(read(remote, zone, key, null, 3L)).isEqualTo(Arrays.copyOfRange(content, 0, 3));
            assertThat(read(remote, zone, key, (long) content.length - 3, null))
                    .isEqualTo(Arrays.copyOfRange(content, content.length - 3, content.length));
            assertThat(read(remote, zone, key, (long) content.length, 0L)).isEmpty();
            assertThat(read(remote, zone, key, (long) content.length, null)).isEmpty();
            assertThatThrownBy(() -> read(remote, zone, key, (long) content.length, 1L))
                    .isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> read(remote, zone, key, (long) content.length - 1, 2L))
                    .isInstanceOf(StorageException.class);
            put(remote, zone, "empty.bin", "");
            assertThat(read(remote, zone, "empty.bin", 0L, null)).isEmpty();
            remote.copyObject(zone, key, zone, "copy.txt");
            assertThat(read(remote, zone, "copy.txt", null, null)).isEqualTo(content);
            remote.deleteObject(zone, "copy.txt");
            assertThat(remote.objectExists(zone, "copy.txt")).isFalse();

            remote.createBucket("empty-zone");
            remote.deleteBucket("empty-zone");
            assertThat(remote.bucketExists("empty-zone")).isFalse();
        }
    }

    @Test
    void recoversReadButDoesNotReplayCreateWhenAPooledTlsConnectionBreaks() throws Exception {
        var properties = new AgentProperties();
        properties.getSsl().setKeyStore(temp.resolve("current.p12").toUri().toString());
        properties.getSsl().setKeyStorePassword(PASSWORD);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(AgentTls.load(properties).context()));
        var sockets = new ConcurrentLinkedQueue<InetSocketAddress>();
        var missingChecks = new AtomicInteger();
        var creates = new AtomicInteger();
        String zones = "/agent/data/v1/zones/";
        server.createContext(zones + "existing-zone", exchange -> {
            try (exchange) {
                exchange.getRequestBody().read();
                sockets.add(exchange.getRemoteAddress());
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.createContext(zones + "replacement-zone", exchange -> {
            try (exchange) {
                exchange.getRequestBody().read();
                if ("HEAD".equals(exchange.getRequestMethod())) {
                    sockets.add(exchange.getRemoteAddress());
                    // The first check reaches the old socket but loses the connection before any response.
                    if (missingChecks.incrementAndGet() > 1) {
                        exchange.sendResponseHeaders(404, -1);
                    }
                } else if ("POST".equals(exchange.getRequestMethod()) && creates.incrementAndGet() > 1) {
                    exchange.sendResponseHeaders(204, -1);
                }
            }
        });
        server.start();
        try (var remote = provider("https://127.0.0.1:" + server.getAddress().getPort(), pin, null, DATA_TOKEN, false)) {
            assertThat(remote.bucketExists("existing-zone")).isTrue();
            assertThat(remote.bucketExists("replacement-zone")).isFalse();
            var used = List.copyOf(sockets);
            assertThat(used).hasSize(3);
            assertThat(used.get(1)).isEqualTo(used.get(0));
            assertThat(used.get(2)).isNotEqualTo(used.get(1));

            assertThatThrownBy(() -> remote.createBucket("replacement-zone")).isInstanceOf(StorageException.class);
            assertThat(creates.get()).isOne();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsALiveDownloadStreamAndNeverFollowsRedirects() throws Exception {
        var properties = new AgentProperties();
        properties.getSsl().setKeyStore(temp.resolve("current.p12").toUri().toString());
        properties.getSsl().setKeyStorePassword(PASSWORD);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(AgentTls.load(properties).context()));
        var finishResponse = new CountDownLatch(1);
        var followed = new AtomicInteger();
        server.createContext("/agent/data/v1/health", exchange -> {
            try (exchange) {
                exchange.getRequestBody().read(); // Mark the empty GET body at EOF for JDK HttpsServer keep-alive.
                exchange.getResponseHeaders().set("Location", "/unexpected");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/unexpected", exchange -> {
            try (exchange) {
                followed.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.createContext("/agent/data/v1/zones/stream-zone/object", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 2);
                var body = exchange.getResponseBody();
                body.write('A');
                body.flush();
                try {
                    if (finishResponse.await(10, TimeUnit.SECONDS)) {
                        body.write('B');
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        server.start();
        try (var remote = provider("https://127.0.0.1:" + server.getAddress().getPort(), pin, null, DATA_TOKEN, false)) {
            assertThat(remote.healthCheck().healthy()).isFalse();
            assertThat(followed.get()).isZero();
            try (InputStream stream = remote.getObject("stream-zone", "stream.txt", null, null)) {
                assertThat(stream.read()).isEqualTo('A');
                finishResponse.countDown();
                assertThat(stream.read()).isEqualTo('B');
                assertThat(stream.read()).isEqualTo(-1);
            }
        } finally {
            finishResponse.countDown();
            server.stop(0);
        }
    }

    @Test
    void completesAndAbortsMultipartWithTypedUploadNotFound() throws Exception {
        try (var remote = provider(endpoint, pin, null, DATA_TOKEN, false)) {
            String zone = "multipart-zone";
            String key = "pieces.bin";
            remote.createBucket(zone);
            String id = remote.createMultipartUpload(zone, key, "application/octet-stream", 7, 4);
            try (var first = new UploadStream(bytes("abcd"))) {
                assertThat(remote.uploadPart(zone, key, id, 1, first, 4)).isNotBlank();
                assertThat(first.closed).isFalse();
            }
            assertThat(remote.uploadPart(zone, key, id, 2, new UploadStream(bytes("efg")), 3)).isNotBlank();
            List<StorageMultipartPart> parts = remote.listParts(zone, key, id);
            assertThat(parts).extracting(StorageMultipartPart::partNumber).containsExactly(1, 2);
            assertThat(parts).extracting(StorageMultipartPart::size).containsExactly(4L, 3L);
            assertThat(remote.completeMultipartUpload(zone, key, id, parts)).isNotBlank();
            assertThat(read(remote, zone, key, null, null)).isEqualTo(bytes("abcdefg"));

            String aborted = remote.createMultipartUpload(zone, "abort.bin", null, 1, 1);
            remote.abortMultipartUpload(zone, "abort.bin", aborted);
            assertThatThrownBy(() -> remote.listParts(zone, "abort.bin", aborted))
                    .isInstanceOf(StorageMultipartUploadNotFoundException.class);
            assertThat(remote.objectExists(zone, "abort.bin")).isFalse();
        }
    }

    @Test
    void atomicallyRenamesMovesAndChecksDirectoryListings() throws Exception {
        try (var remote = provider(endpoint, pin, null, DATA_TOKEN, false)) {
            remote.createBucket("atomic-source");
            remote.createBucket("atomic-target");
            assertThat(remote.supportsAtomicNamespaceOps()).isTrue();
            put(remote, "atomic-source", "old/nested.txt", "original");
            assertThat(remote.isDirectory("atomic-source", "old")).isTrue();
            remote.renameObject("atomic-source", "old/", "renamed/");
            assertThat(remote.objectExists("atomic-source", "old/")).isFalse();
            remote.moveObject("atomic-source", "renamed/", "atomic-target", "moved/");
            assertThat(remote.objectExists("atomic-source", "renamed/")).isFalse();
            assertThat(read(remote, "atomic-target", "moved/nested.txt", null, null)).isEqualTo(bytes("original"));
            var listing = remote.listObjects("atomic-target", "moved/", true);
            put(remote, "atomic-target", "moved/late.txt", "late");
            assertThatThrownBy(() -> remote.deleteDirectoryIfUnchanged("atomic-target", "moved/", listing))
                    .isInstanceOf(StorageException.class);
            assertThat(remote.objectExists("atomic-target", "moved/late.txt")).isTrue();
            remote.deleteDirectoryIfUnchanged("atomic-target", "moved/",
                    remote.listObjects("atomic-target", "moved/", true));
            assertThat(remote.objectExists("atomic-target", "moved/")).isFalse();
        }
    }

    @Test
    void reportsRestoresAndPurgesTrash() throws Exception {
        try (var remote = provider(endpoint, pin, null, DATA_TOKEN, false)) {
            String zone = "trash-zone";
            String key = "sample.txt";
            remote.createBucket(zone);
            put(remote, zone, key, "trash");
            assertThat(remote.supportsTrash()).isTrue();
            assertThat(remote.trashRetentionDays()).isPositive();
            remote.deleteObject(zone, key);
            assertThat(remote.objectExists(zone, key)).isFalse();
            assertThat(remote.summarizeTrash(zone).size()).isEqualTo(5L);
            assertThat(remote.listTrash(zone)).extracting(TrashEntry::originalKey).containsExactly(key);
            String id = remote.listTrash(zone).get(0).id();
            assertThat(remote.restoreTrash(id, TrashRestoreStrategy.ASK, "tester").restored()).isTrue();
            assertThat(read(remote, zone, key, null, null)).isEqualTo(bytes("trash"));
            remote.deleteObject(zone, key);
            assertThat(remote.purgeTrash(remote.listTrash(zone).get(0).id())).isTrue();
            assertThat(remote.purgeTrash(id)).isFalse();
            put(remote, zone, "second.txt", "remove");
            remote.deleteObject(zone, "second.txt");
            assertThat(remote.emptyTrash(zone)).isOne();
            assertThat(remote.listTrash(zone)).isEmpty();
        }
    }

    @Test
    void collectsOnlyInactiveRemoteUploadCandidates() {
        try (var remote = provider(endpoint, pin, null, DATA_TOKEN, false)) {
            String zone = "gc-zone";
            remote.createBucket(zone);
            String active = remote.createMultipartUpload(zone, "active.bin", null, 1, 1);
            String stale = remote.createMultipartUpload(zone, "stale.bin", null, 1, 1);
            remote.collectGarbage(Instant.now().plus(Duration.ofDays(2)), active::equals);
            assertThat(remote.listParts(zone, "active.bin", active)).isEmpty();
            assertThatThrownBy(() -> remote.listParts(zone, "stale.bin", stale))
                    .isInstanceOf(StorageMultipartUploadNotFoundException.class);
            remote.abortMultipartUpload(zone, "active.bin", active);
        }
    }

    @Test
    void reservesClockSkewAtTheTicketLifetimeCeiling() {
        try (var direct = provider(endpoint, pin, endpoint, DATA_TOKEN, false)) {
            long before = Instant.now().getEpochSecond();
            URI url = URI.create(direct.getPresignedUploadUrl("direct-zone", "limited.txt", 900));
            long after = Instant.now().getEpochSecond();
            String ticket = url.getQuery().substring("ticket=".length());
            assertThat(ScopedTransferTicket.verify(DATA_TOKEN, ticket, "PUT").exp())
                    .isBetween(before + 895, after + 895);
        }
    }

    @Test
    void servesScopedPublicTicketsAndFallsBackWithoutAPublicUrl() throws Exception {
        try (var direct = provider(endpoint, pin, endpoint, DATA_TOKEN, false);
             var proxy = provider(endpoint, pin, null, DATA_TOKEN, false);
             var readOnly = provider(endpoint, pin, endpoint, DATA_TOKEN, true)) {
            String zone = "direct-zone";
            String key = "ticket +%.txt";
            direct.createBucket(zone);
            assertThat(direct.supportsPresignedUrl()).isTrue();
            assertThat(proxy.supportsPresignedUrl()).isFalse();
            assertThatThrownBy(() -> proxy.getPresignedDownloadUrl(zone, key, "download.txt", 60))
                    .isInstanceOf(UnsupportedOperationException.class);
            String upload = direct.getPresignedUploadUrl(zone, key, 60);
            assertThat(upload).doesNotContain(DATA_TOKEN);
            var uploaded = browser.send(HttpRequest.newBuilder(URI.create(upload))
                    .PUT(HttpRequest.BodyPublishers.ofString("tickets")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(uploaded.statusCode()).isEqualTo(200);
            String limited = direct.getPresignedUploadUrl(zone, "limited.txt", 60, 2);
            var rejected = browser.send(HttpRequest.newBuilder(URI.create(limited))
                    .PUT(HttpRequest.BodyPublishers.ofString("too large")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(rejected.statusCode()).isEqualTo(413);
            assertThat(direct.objectExists(zone, "limited.txt")).isFalse();
            assertThatThrownBy(() -> direct.getPresignedUploadUrl(zone, "limited.txt", 901))
                    .isInstanceOf(IllegalArgumentException.class);
            String download = direct.getPresignedDownloadUrl(zone, key, "download.txt", 60);
            assertThat(download).doesNotContain(DATA_TOKEN);
            var response = browser.send(HttpRequest.newBuilder(URI.create(download)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("tickets");
            assertThat(response.headers().firstValue("Content-Disposition")).hasValueSatisfying(
                    value -> assertThat(value).contains("download.txt"));
            assertThat(read(proxy, zone, key, null, null)).isEqualTo(bytes("tickets"));
            assertThat(readOnly.supportsAtomicNamespaceOps()).isFalse();
            assertThat(readOnly.supportsTrash()).isFalse();
            assertThatThrownBy(() -> readOnly.getPresignedUploadUrl(zone, "blocked.txt", 60))
                    .isInstanceOf(StorageException.class);
            assertThatThrownBy(() -> readOnly.deleteObject(zone, key)).isInstanceOf(StorageException.class);
            assertThat(read(readOnly, zone, key, null, null)).isEqualTo(bytes("tickets"));
        }
    }

    private static StorageAgentServer start(AgentProperties properties, AgentTls tls) throws Exception {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        var server = new StorageAgentServer(properties, MANAGE_TOKEN, tls,
                new AgentStorageGateway(properties, json), json);
        try {
            server.start();
            return server;
        } catch (Exception e) {
            server.close();
            throw e;
        }
    }

    private static AgentProperties tlsProperties(String name, String startDate) throws Exception {
        Path store = temp.resolve(name + ".p12");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        var keytool = Path.of(System.getProperty("java.home"), "bin", executable).toString();
        var command = new ArrayList<>(List.of(keytool, "-genkeypair", "-alias", "agent", "-keyalg", "RSA",
                "-keysize", "2048", "-validity", "7", "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", PASSWORD));
        if (startDate != null) {
            command.addAll(List.of("-startdate", startDate));
        }
        Path output = temp.resolve(name + "-keytool.log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(output)).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        AgentProperties properties = new AgentProperties();
        properties.setPort(0);
        properties.setControlTokenFile(temp.resolve(name + "-unused-control-token"));
        properties.getSsl().setKeyStore(store.toUri().toString());
        properties.getSsl().setKeyStorePassword(PASSWORD);
        properties.getData().setEnabled(true);
        properties.getData().setToken(DATA_TOKEN);
        properties.getData().setRootDir(Files.createDirectory(temp.resolve(name + "-storage")));
        properties.getData().setMinFreeSpaceBytes(0);
        return properties;
    }

    private static RemoteAgentStorageProvider provider(String endpoint, String pin, String publicUrl, String token,
                                                        boolean readOnly) {
        return new RemoteAgentStorageProvider(new StorageDatasourceConfig.RemoteAgent(endpoint, pin, token, publicUrl,
                5000, 5000, 5000), readOnly);
    }

    private static void put(RemoteAgentStorageProvider remote, String zone, String key, String content) {
        byte[] data = bytes(content);
        remote.putObject(zone, key, new ByteArrayInputStream(data), data.length, "text/plain");
    }

    private static byte[] read(RemoteAgentStorageProvider remote, String zone, String key, Long offset, Long length)
            throws Exception {
        try (InputStream input = remote.getObject(zone, key, offset, length)) {
            return input.readAllBytes();
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static final class UploadStream extends ByteArrayInputStream {
        private boolean closed;

        private UploadStream(byte[] data) {
            super(data);
        }

        @Override
        public byte[] readAllBytes() {
            throw new AssertionError("上传不得调用 readAllBytes()");
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
