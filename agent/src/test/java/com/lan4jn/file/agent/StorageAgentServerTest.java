package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class StorageAgentServerTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final String TOKEN = "aa98d9a9a1b3823304dab843598878dd760f62276820e316c8f0798b49106004b";
    private static final String API = "/agent/api";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @TempDir Path temp;

    @Test
    void servesAdminPingOnWildcardWithoutTls() throws Exception {
        AgentProperties properties = properties();
        properties.setBind("0.0.0.0");
        try (var agent = agent(properties, null)) {
            agent.start();
            JsonNode ping = ok(client, base(agent), "GET", "/ping", null);
            assertThat(ping.path("tlsEnabled").asBoolean()).isFalse();
        }
    }

    @Test
    void authenticatesEveryApiAndThrottlesConsecutiveFailures() throws Exception {
        try (var agent = agent(properties(), null)) {
            agent.start();
            var url = base(agent);
            var denied = request(client, url, "GET", API + "/fs/browse", null, null, null);
            assertThat(denied.statusCode()).isEqualTo(401);
            assertThat(JSON.readTree(denied.body()).path("error").asText()).isNotBlank();
            JsonNode info = ok(client, url, "GET", "/info", null);
            assertThat(info.path("version").asText()).isEqualTo("2.0-beta-build162");
            assertThat(info.path("hostName").asText()).isNotBlank();
            assertThat(info.path("osName").asText()).isEqualTo(System.getProperty("os.name"));
            assertThat(info.path("osArch").asText()).isEqualTo(System.getProperty("os.arch"));
            assertThat(info.path("mainServerOnline").asBoolean()).isFalse();
            assertThat(info.path("mainServerPid").isNull()).isTrue();
            assertThat(info.path("controlMode").asText()).isEqualTo("offline");
            assertThat(info.path("tlsEnabled").asBoolean()).isFalse();
            assertThat(info.path("certSha256").isNull()).isTrue();
            assertThat(Files.exists(temp.resolve("agent.db"))).isFalse();
            assertThat(request(client, url, "GET", API + "/info", null, "X-Agent-Token", TOKEN).statusCode())
                    .isEqualTo(200);
            for (int i = 0; i < 10; i++) {
                assertThat(request(client, url, "GET", API + "/info", null, "X-Agent-Token", "incorrect").statusCode())
                        .isEqualTo(401);
            }
            var limited = request(client, url, "GET", API + "/info", null, "X-Agent-Token", "incorrect");
            assertThat(limited.statusCode()).isEqualTo(429);
            assertThat(limited.headers().firstValue("Retry-After")).isPresent();
        }
    }

    @Test
    void servesTheCertificateWhoseSha256FingerprintItReports() throws Exception {
        Path store = temp.resolve("agent-tls.p12");
        String password = "test-keystore";
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", executable);
        Path output = temp.resolve("keytool.log");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "agent-tls",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "7", "-dname", "CN=localhost",
                "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass", password).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(output)).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(store)) {
            trusted.load(input, password.toCharArray());
        }
        TrustManagerFactory trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(trusted);
        SSLContext tlsClient = SSLContext.getInstance("TLS");
        tlsClient.init(null, trustManager.getTrustManagers(), null);
        var https = HttpClient.newBuilder().sslContext(tlsClient).build();
        AgentProperties properties = properties();
        properties.getSsl().setEnabled(true);
        properties.getSsl().setKeyStore(store.toUri().toString());
        properties.getSsl().setKeyStorePassword(password);
        properties.getSsl().setKeyStoreType("PKCS12");
        try (var agent = agent(properties, AgentTls.load(properties.getSsl()))) {
            agent.start();
            String url = "https://127.0.0.1:" + agent.getPort();
            var response = request(https, url, "GET", API + "/info", null, "Authorization", "Bearer " + TOKEN);
            assertThat(response.statusCode()).isEqualTo(200);
            byte[] peer = response.sslSession().orElseThrow().getPeerCertificates()[0].getEncoded();
            assertThat(peer).isEqualTo(trusted.getCertificate("agent-tls").getEncoded());
            String fingerprint = HexFormat.ofDelimiter(":").withUpperCase()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(peer));
            JsonNode info = JSON.readTree(response.body());
            assertThat(info.path("tlsEnabled").asBoolean()).isTrue();
            assertThat(info.path("certSha256").asText()).isEqualTo(fingerprint);
        }
    }

    @Test
    void browsesOnlyImmediateDirectoriesIncludingSpacesAndUnicode() throws Exception {
        Path root = Files.createDirectory(temp.resolve("host root 中文 +"));
        Path first = Files.createDirectories(root.resolve("a-目录").resolve("deep")).getParent();
        Path second = Files.createDirectory(root.resolve("z-目录"));
        Path secret = Files.writeString(root.resolve("do-not-list.txt"), "private content");
        try (var agent = agent(properties(), null)) {
            agent.start();
            String base = base(agent);
            JsonNode roots = ok(client, base, "GET", "/fs/browse", null);
            assertThat(roots.path("roots")).isNotEmpty();
            assertThat(roots.path("currentPath").isNull()).isTrue();
            assertThat(roots.path("parentPath").isNull()).isTrue();
            assertThat(roots.path("entries")).hasSameSizeAs(roots.path("roots"));
            JsonNode list = ok(client, base, "GET", "/fs/browse?path=" + encode(root), null);
            assertThat(list.path("currentPath").asText()).isEqualTo(root.toRealPath().toString());
            assertThat(list.path("parentPath").asText()).isEqualTo(temp.toRealPath().toString());
            assertThat(list.path("entries")).extracting(row -> row.path("path").asText())
                    .containsExactly(first.toRealPath().toString(), second.toRealPath().toString());
            assertThat(list.path("entries").get(0).path("readable").isBoolean()).isTrue();
            assertThat(list.path("entries").get(0).path("writable").isBoolean()).isTrue();
            assertThat(list.path("entries").get(0).path("hidden").isBoolean()).isTrue();
            assertThat(request(client, base, "GET", API + "/fs/browse?path=" + encode(secret), null,
                    "X-Agent-Token", TOKEN).statusCode()).isEqualTo(400);
            assertThat(Files.exists(temp.resolve("agent.db"))).isFalse();
        }
    }

    @Test
    void rootIsJsonAndNoLegacyWebAssetsAreServed() throws Exception {
        try (var agent = agent(properties(), null)) {
            agent.start();
            String base = base(agent);
            var root = request(client, base, "GET", "/", null, null, null);
            assertThat(root.statusCode()).isEqualTo(200);
            assertThat(root.headers().firstValue("Content-Type")).hasValue("application/json; charset=UTF-8");
            var body = JSON.readTree(root.body());
            assertThat(body.path("service").asText()).isEqualTo("file-manager-agent");
            assertThat(body.path("ui").asText()).isEqualTo("detached");
            assertThat(body.path("version").asText()).isEqualTo("2.0-beta-build162");
            for (String path : List.of("/index.html", "/agent.css?v=build162", "/agent-helpers.js", "/agent.js",
                    "/agent-static/index.html", "/static/index.html", "/internal/control/ping")) {
                assertThat(request(client, base, "GET", path, null, null, null).statusCode()).as(path).isEqualTo(404);
            }
        }
    }

    @Test
    void requiresBearerForInfoAndPingAndReportsOfflineWithChineseGuidance() throws Exception {
        try (var agent = agent(properties(), null)) {
            agent.start();
            for (String path : List.of("/info", "/ping")) {
                var denied = request(client, base(agent), "GET", API + path, null, null, null);
                assertThat(denied.statusCode()).isEqualTo(401);
                assertThat(denied.headers().firstValue("WWW-Authenticate")).isPresent();
                var body = ok(client, base(agent), "GET", path, null);
                assertThat(body.path("controlMode").asText()).isEqualTo("offline");
                assertThat(body.path("message").asText()).contains("在线管理");
            }
        }
    }

    @Test
    void requiresAgentAuthenticationForEveryReplicationRoute() throws Exception {
        try (var agent = agent(properties(), null)) {
            agent.start();
            String base = base(agent);
            String zone = "/zones/example";
            Map<String, String> routes = Map.ofEntries(Map.entry("/replication/overview", "GET"),
                    Map.entry(zone + "/replicas", "GET,POST"),
                    Map.entry(zone + "/replicas/replica", "PUT,DELETE"),
                    Map.entry(zone + "/replication-tasks?status=&page=0&size=20", "GET"),
                    Map.entry(zone + "/replication-tasks/retry-dead", "POST"),
                    Map.entry(zone + "/reconcile", "POST"), Map.entry(zone + "/recover", "POST"));
            for (var route : routes.entrySet()) {
                for (String method : route.getValue().split(",")) {
                    assertThat(request(client, base, method, API + route.getKey(), null, null, null).statusCode())
                            .as("%s %s", method, route.getKey()).isEqualTo(401);
                }
            }
            assertThat(request(client, base, "GET", API + "/replication/overview", null,
                    "X-Agent-Token", "wrong-agent-token").statusCode()).isEqualTo(401);
            assertThat(temp.resolve("agent.db")).doesNotExist();
        }
    }

    @Test
    void rejectsInvalidMethodsAndJsonWithoutExposingCredentials() throws Exception {
        try (var agent = agent(properties(), null)) {
            agent.start();
            String base = base(agent);
            var wrongMethod = request(client, base, "POST", API + "/info", Map.of(), "X-Agent-Token", TOKEN);
            assertThat(wrongMethod.statusCode()).isEqualTo(405);
            assertThat(wrongMethod.headers().firstValue("Allow")).hasValue("GET");
            assertThat(request(client, base, "GET", API + "/unknown", null, "X-Agent-Token", TOKEN).statusCode())
                    .isEqualTo(404);
            HttpRequest malformed = HttpRequest.newBuilder(URI.create(base + API + "/datasources"))
                    .header("X-Agent-Token", TOKEN).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"do-not-echo\"} trailing-private")).build();
            var error = client.send(malformed, HttpResponse.BodyHandlers.ofString());
            assertThat(error.statusCode()).isEqualTo(400);
            assertThat(error.body()).doesNotContain("do-not-echo", "trailing-private");
            assertThat(Files.exists(temp.resolve("agent.db"))).isFalse();
        }
    }

    private AgentProperties properties() {
        AgentProperties properties = new AgentProperties();
        properties.setPort(0);
        properties.getSsl().setEnabled(false);
        properties.setControlTokenFile(temp.resolve("control.token"));
        return properties;
    }

    private StorageAgentServer agent(AgentProperties properties, AgentTls tls) {
        return new StorageAgentServer(properties, TOKEN, tls,
                new AgentStorageGateway(properties, JSON), JSON);
    }

    private static String encode(Path path) {
        return URLEncoder.encode(path.toString(), StandardCharsets.UTF_8);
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
