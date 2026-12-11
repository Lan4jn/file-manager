package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.utils.PrivateFileSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentOnlineControlTest {
    private static final String ADMIN_TOKEN = "test-only-agent-admin";
    private static final String CONTROL_TOKEN = "a1b2".repeat(16);
    private static final long PID = ProcessHandle.current().pid();
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build();
    private final ConcurrentLinkedQueue<Call> operations = new ConcurrentLinkedQueue<>();
    private final AtomicInteger probes = new AtomicInteger();
    private StorageAgentServer agent;
    private HttpServer control;

    @TempDir
    Path temp;

    @BeforeEach
    void startAgent() throws IOException {
        AgentProperties properties = new AgentProperties();
        properties.setPort(0);
        properties.getSsl().setEnabled(false);
        properties.setControlTokenFile(discovery());
        agent = new StorageAgentServer(properties, ADMIN_TOKEN, null, new AgentStorageGateway(properties, json), json);
        agent.start();
    }

    @AfterEach
    void stopServers() {
        if (agent != null) {
            agent.close();
        }
        if (control != null) {
            control.stop(0);
        }
    }

    @Test
    void requiresAdminAuthenticationAndReportsMissingDiscoveryInChinese() throws Exception {
        assertEquals(401, request("GET", "/datasources", null, "wrong-admin-token").statusCode());
        for (String statusPath : List.of("/info", "/ping")) {
            assertEquals(401, request("GET", statusPath, null, null).statusCode());
            var status = request("GET", statusPath, null, ADMIN_TOKEN);
            assertEquals(200, status.statusCode());
            assertEquals("offline", json.readTree(status.body()).path("controlMode").asText());
        }
        var unavailable = request("GET", "/datasources", null, ADMIN_TOKEN);
        assertEquals(503, unavailable.statusCode());
        assertTrue(json.readTree(unavailable.body()).path("error").asText().contains("主服务控制面"));
    }

    @Test
    void forwardsExistingRoutesAndOnlyTransformsZoneCreationBody() throws Exception {
        startControl(exchange -> respond(exchange, 200, "{\"ok\":true}"));
        var status = request("GET", "/info", null, ADMIN_TOKEN);
        assertEquals(200, status.statusCode());
        assertEquals("online", json.readTree(status.body()).path("controlMode").asText());
        String body = "{ \"name\": \"资料库 + 西\" }\n";
        for (Call expected : List.of(new Call("GET", "/health", ""), new Call("GET", "/datasources", ""),
                new Call("POST", "/datasources", body), new Call("GET", "/datasources/main", ""),
                new Call("PUT", "/datasources/main", body), new Call("DELETE", "/datasources/main", ""),
                new Call("POST", "/datasources/test", "{}"), new Call("POST", "/datasources/main/toggle", "{\"enabled\":false}"),
                new Call("POST", "/datasources/main/default", ""), new Call("GET", "/datasources/main/scan-zones", ""),
                new Call("POST", "/datasources/main/import-zones", "{}"), new Call("GET", "/zones", ""),
                new Call("DELETE", "/zones/archive?keepPhysicalData=true", ""),
                new Call("GET", "/replication/overview", ""), new Call("GET", "/zones/archive/replicas", ""),
                new Call("POST", "/zones/archive/replicas", "{}"), new Call("PUT", "/zones/archive/replicas/backup", "{}"),
                new Call("DELETE", "/zones/archive/replicas/backup", ""),
                new Call("GET", "/zones/archive/replication-tasks?status=&page=0&size=20", ""),
                new Call("POST", "/zones/archive/replication-tasks/retry-dead", ""),
                new Call("POST", "/zones/archive/reconcile", ""),
                new Call("POST", "/zones/archive/recover?expectedDatasourceId=main&expectedPhysicalName=%E8%A5%BF%2B", "{}"))) {
            assertEquals(200, request(expected.method(), expected.path(), expected.body(), ADMIN_TOKEN).statusCode(), expected.toString());
            assertEquals(expected, operations.poll());
        }
        String creation = "{\"datasourceId\":\"main\",\"name\":\"资料库\",\"physicalName\":\"files\",\"description\":\"中文\"}";
        assertEquals(200, request("POST", "/zones", creation, ADMIN_TOKEN).statusCode());
        Call created = operations.poll();
        assertEquals("POST", created.method());
        assertEquals("/zones", created.path());
        assertEquals(json.readTree("{\"datasourceId\":\"main\",\"displayName\":\"资料库\",\"physicalName\":\"files\","
                + "\"description\":\"中文\",\"readOnly\":false}"), json.readTree(created.body()));
        assertTrue(operations.isEmpty());
    }

    @Test
    void forwardsZoneEditWithoutNormalizationAndLeavesFieldValidationToServer() throws Exception {
        startControl(exchange -> respond(exchange, 409, "{\"error\":\"当前文件区状态不允许修改\",\"other\":\"hidden\"}"));
        String path = "/zones/%E8%A5%BF%20e%CC%81%2B?mode=a%2Bb";
        String body = "{ \"name\": \"西区\", \"description\" : \"归档\", \"readOnly\":true, \"unknown\":null }\n";
        var response = request("PUT", path, body, ADMIN_TOKEN);
        assertEquals(409, response.statusCode());
        assertEquals(json.readTree("{\"error\":\"当前文件区状态不允许修改\"}"), json.readTree(response.body()));
        assertEquals(new Call("PUT", path, body), operations.poll());
        assertNull(operations.poll());
        assertEquals(1, probes.get());
    }

    @Test
    void lostWriteResponseBecomes503WithoutReplayingTheOperation() throws Exception {
        startControl(HttpExchange::close);
        String body = "{\"name\":\"资料库\",\"readOnly\":true}";
        var response = request("PUT", "/zones/archive", body, ADMIN_TOKEN);
        assertEquals(503, response.statusCode());
        assertTrue(json.readTree(response.body()).path("error").asText().contains("未重试"));
        assertEquals(new Call("PUT", "/zones/archive", body), operations.poll());
        assertNull(operations.poll());
        assertEquals(1, probes.get());
    }

    @Test
    void rejectsInvalidOrOversizedManagementRequestsBeforeProbing() throws Exception {
        startControl(exchange -> respond(exchange, 200, "{}"));
        var wrongMethod = request("GET", "/zones/archive", null, ADMIN_TOKEN);
        assertEquals(405, wrongMethod.statusCode());
        assertEquals("PUT, DELETE", wrongMethod.headers().firstValue("Allow").orElseThrow());
        assertEquals(404, request("GET", "/zones/archive/unknown", null, ADMIN_TOKEN).statusCode());
        assertEquals(404, request("PUT", "/zones/archive%2Fevil", "{}", ADMIN_TOKEN).statusCode());
        assertEquals(400, request("DELETE", "/zones/archive", null, ADMIN_TOKEN).statusCode());
        assertEquals(400, request("POST", "/zones", "{\"name\":\"valid\"}", ADMIN_TOKEN).statusCode());
        assertEquals(400, request("POST", "/datasources/main/toggle", "{}", ADMIN_TOKEN).statusCode());
        assertEquals(400, request("POST", "/datasources", "{} {}", ADMIN_TOKEN).statusCode());
        assertEquals(413, request("PUT", "/zones/archive", " ".repeat(1024 * 1024 + 1), ADMIN_TOKEN).statusCode());
        assertEquals(0, probes.get());
        assertTrue(operations.isEmpty());
    }

    private void startControl(ControlHandler handler) throws IOException {
        control = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        control.createContext("/internal/control/", exchange -> {
            if (!CONTROL_TOKEN.equals(exchange.getRequestHeaders().getFirst("X-Local-Control-Token"))) {
                respond(exchange, 401, "{\"error\":\"Unauthorized\"}");
                return;
            }
            String path = exchange.getRequestURI().toASCIIString().substring("/internal/control".length());
            if ("/ping".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                probes.incrementAndGet();
                respond(exchange, 200, "{\"ok\":true,\"mode\":\"online\",\"version\":\"test\",\"pid\":" + PID + "}");
                return;
            }
            operations.add(new Call(exchange.getRequestMethod(), path,
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            handler.handle(exchange);
        });
        control.start();
        PrivateFileSupport.writeAtomically(discovery(), json.writeValueAsBytes(Map.of("token", CONTROL_TOKEN, "pid", PID,
                "port", control.getAddress().getPort())));
    }

    private Path discovery() {
        return temp.resolve("local-control.token");
    }

    private HttpResponse<String> request(String method, String path, String body, String token)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + agent.getPort() + "/agent/api" + path))
                .timeout(Duration.ofSeconds(8)).method(method, body == null || body.isEmpty()
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private record Call(String method, String path, String body) {
    }

    @FunctionalInterface
    private interface ControlHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
