package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.utils.PrivateFileSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AgentStorageGatewayTest {
    private static final String TOKEN = "0123456789abcdef".repeat(4);
    private static final long PID = ProcessHandle.current().pid();
    private static final AgentStorageGateway.Status OFFLINE = new AgentStorageGateway.Status(false, null);
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @TempDir
    Path temp;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void absentOrInvalidDiscoveryIsOffline() throws IOException {
        try (var gateway = gateway()) {
            assertOffline(gateway);
            for (String invalid : new String[]{"invalid JSON", "{}", "{} {}", " ".repeat(1025)}) {
                PrivateFileSupport.writeAtomically(discovery(), invalid.getBytes(StandardCharsets.UTF_8));
                assertOffline(gateway);
            }
        }
    }

    @Test
    void rejectsDiscoveryIfFilePermissionsAreNotPrivateWithoutRepairingTheFile() throws IOException {
        var probes = startCountingControlPlane();
        Path unprotected = Files.createFile(temp.resolve("unprotected.token"));
        byte[] contents = Files.readAllBytes(discovery());
        Files.write(unprotected, contents);
        if (Files.getFileAttributeView(unprotected, PosixFileAttributeView.class) != null) {
            Files.setPosixFilePermissions(unprotected, PosixFilePermissions.fromString("rw-r--r--"));
        }
        assertThrows(IOException.class, () -> PrivateFileSupport.requirePrivateFile(unprotected));

        try (var gateway = gateway(unprotected)) {
            assertOffline(gateway);
            assertEquals(0, probes.get());
            assertArrayEquals(contents, Files.readAllBytes(unprotected));
            assertThrows(IOException.class, () -> PrivateFileSupport.requirePrivateFile(unprotected));
        }
    }

    @Test
    void rejectsWritablePosixParentWithoutRepairingIt() throws IOException {
        assumeTrue(Files.getFileAttributeView(temp, PosixFileAttributeView.class) != null);
        var probes = startCountingControlPlane();
        var previous = Files.getPosixFilePermissions(temp);
        var shared = PosixFilePermissions.fromString("rwxrwx---");
        Files.setPosixFilePermissions(temp, shared);
        try (var gateway = gateway()) {
            assertOffline(gateway);
            assertEquals(0, probes.get());
            assertEquals(shared, Files.getPosixFilePermissions(temp));
        } finally {
            Files.setPosixFilePermissions(temp, previous);
        }
    }

    @Test
    void rejectedDiscoveryTokenIsOfflineAndDoesNotSendTheOperation() throws IOException {
        var operationCount = new AtomicInteger();
        var receivedToken = new AtomicReference<String>();
        startServer();
        server.createContext("/internal/control/ping", exchange -> {
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Local-Control-Token"));
            respond(exchange, 401, "{\"error\":\"Unauthorized\"}");
        });
        server.createContext("/internal/control/zones", exchange -> {
            operationCount.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        try (var gateway = gateway()) {
            assertOffline(gateway);
            assertEquals(TOKEN, receivedToken.get());
            assertEquals(0, operationCount.get());
        }
    }

    @Test
    void ignoresMismatchedPidAndDiscoveryIsReadAgainOnEachRequest() throws IOException {
        startAuthenticatedServer();
        try (var gateway = gateway()) {
            assertEquals(new AgentStorageGateway.Status(true, PID), gateway.status());
            publishDiscovery(PID + 1);
            assertOffline(gateway);
            publishDiscovery(PID);
            assertEquals(new AgentStorageGateway.Status(true, PID), gateway.status());
        }
    }

    @Test
    void refusedConnectionIsOfflineEvenIfDiscoveredPidIsAlive() throws IOException {
        startServer();
        stopServer();
        server = null;
        try (var gateway = gateway()) {
            assertOffline(gateway);
        }
    }

    @Test
    void incompleteProbeBodyTimesOutAndReturnsOffline() throws IOException {
        startServer();
        CountDownLatch release = new CountDownLatch(1);
        try (var gateway = gateway()) {
            server.createContext("/internal/control/ping", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                    release.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTimeout(Duration.ofSeconds(5), () -> assertEquals(OFFLINE, gateway.status()));
        } finally {
            release.countDown();
        }
    }

    @Test
    void rejectsUnsafeMethodOrControlUriBeforeContactingTheControlPlane() throws IOException {
        var probes = new AtomicInteger();
        startServer();
        server.createContext("/internal/control/ping", exchange -> {
            probes.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        try (var gateway = gateway()) {
            assertThrows(IllegalArgumentException.class, () -> gateway.execute("PATCH", "/zones", null));
            assertThrows(IllegalArgumentException.class, () -> gateway.execute("GET", "/zones", new byte[0]));
            for (String path : new String[]{"http://127.0.0.1/zones", "//localhost/zones", "/zones#fragment",
                    "/zones/%2e%2e/health", "/zones/%5cfoo"}) {
                assertThrows(IllegalArgumentException.class, () -> gateway.execute("GET", path, null), path);
            }
            assertEquals(0, probes.get());
        }
    }

    @Test
    void doesNotFollowRedirectOrSendAnotherWrite() throws IOException {
        var writes = new AtomicInteger();
        var redirected = new AtomicInteger();
        startAuthenticatedServer();
        server.createContext("/internal/control/zones/zone", exchange -> {
            writes.incrementAndGet();
            exchange.getResponseHeaders().set("Location", "/internal/control/other");
            respond(exchange, 307, "{\"redirected\":true}");
        });
        server.createContext("/internal/control/other", exchange -> {
            redirected.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        try (var gateway = gateway()) {
            assertEquals(307, gateway.execute("DELETE", "/zones/zone?keepPhysicalData=true", null).status());
            assertEquals(1, writes.get());
            assertEquals(0, redirected.get());
        }
    }

    @Test
    void authenticationFailureAfterAValidProbeDoesNotReplayTheWrite() throws IOException {
        var probes = startCountingControlPlane();
        var writes = new AtomicInteger();
        server.createContext("/internal/control/zones/zone", exchange -> {
            int status = writes.incrementAndGet() == 1 ? 401 : 403;
            respond(exchange, status, "{\"error\":\"Unauthorized\"}");
        });
        try (var gateway = gateway()) {
            for (int expected = 1; expected <= 2; expected++) {
                var failure = assertThrows(AgentStorageGateway.Unavailable.class,
                        () -> gateway.execute("DELETE", "/zones/zone?keepPhysicalData=true", null));
                assertTrue(failure.getMessage().contains("认证失败"));
                assertEquals(expected, probes.get());
                assertEquals(expected, writes.get());
            }
        }
    }

    @Test
    void lostDeleteResponseIsNotReplayedEvenWithoutABody() throws IOException {
        var writes = new AtomicInteger();
        startAuthenticatedServer();
        server.createContext("/internal/control/zones/zone", exchange -> {
            writes.incrementAndGet();
            exchange.close();
        });
        try (var gateway = gateway()) {
            var failure = assertThrows(AgentStorageGateway.Unavailable.class,
                    () -> gateway.execute("DELETE", "/zones/zone?keepPhysicalData=true", null));
            assertTrue(failure.getMessage().contains("未重试"));
            assertEquals(1, writes.get());
        }
    }

    private void assertOffline(AgentStorageGateway gateway) {
        assertEquals(OFFLINE, gateway.status());
        var unavailable = assertThrows(AgentStorageGateway.Unavailable.class, () -> gateway.execute("GET", "/zones", null));
        assertTrue(unavailable.getMessage().contains("主服务控制面"));
    }

    private void startAuthenticatedServer() throws IOException {
        startCountingControlPlane();
    }

    private AtomicInteger startCountingControlPlane() throws IOException {
        var probes = new AtomicInteger();
        startServer();
        server.createContext("/internal/control/ping", exchange -> {
            probes.incrementAndGet();
            if (!TOKEN.equals(exchange.getRequestHeaders().getFirst("X-Local-Control-Token"))) {
                respond(exchange, 401, "{\"error\":\"Unauthorized\"}");
                return;
            }
            respond(exchange, 200, "{\"ok\":true,\"mode\":\"online\",\"version\":\"1\",\"pid\":" + PID + "}");
        });
        return probes;
    }

    private void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        publishDiscovery(PID);
    }

    private void publishDiscovery(long pid) throws IOException {
        PrivateFileSupport.writeAtomically(discovery(), json.writeValueAsBytes(Map.of("token", TOKEN, "pid", pid,
                "port", server.getAddress().getPort())));
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        try (exchange) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private AgentStorageGateway gateway() {
        return gateway(discovery());
    }

    private AgentStorageGateway gateway(Path discoveryFile) {
        AgentProperties properties = new AgentProperties();
        properties.setControlTokenFile(discoveryFile);
        return new AgentStorageGateway(properties, json);
    }

    private Path discovery() {
        return temp.resolve("control.token");
    }
}
