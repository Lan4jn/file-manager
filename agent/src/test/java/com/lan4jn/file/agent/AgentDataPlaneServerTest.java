package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AgentDataPlaneServerTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final String CONTROL = "control-test-0123456789abcdef0123456789abcdef";
    private static final String DATA = "data-test-0123456789abcdef0123456789abcdef";
    private static final String API = "/agent/data/v1";
    private static final String ZONE = API + "/zones/test-zone";
    private static final String OBJECT = ZONE + "/object?key=dir%2Ffile.txt";
    private static final String ORIGIN = "https://files.example.test";
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    @TempDir Path temp;

    @Test
    void disabledDoesNotCreateRoot() throws Exception {
        try (var server = start(false)) {
            status(server, 404, "GET", API + "/health", null);
            status(server, 404, "GET", API + "/direct/download?ticket=missing", null);
            assertThat(temp.resolve("data-root")).doesNotExist();
        }
    }

    @Test
    void separatesTokensAndLimiters() throws Exception {
        try (var server = start(true)) {
            status(server, 200, "GET", API + "/health", null);
            assertThat(call(server, "GET", API + "/health", CONTROL, null, Map.of()).statusCode()).isEqualTo(401);
            assertThat(call(server, "GET", API + "/health", null, null, Map.of("X-Agent-Token", DATA)).statusCode())
                    .isEqualTo(401);
            assertThat(call(server, "GET", "/agent/api/info", DATA, null, Map.of()).statusCode()).isEqualTo(401);
            status(server, 200, "GET", API + "/health", null);
            for (int i = 0; i < 10; i++) {
                assertThat(call(server, "GET", API + "/health", "wrong", null, Map.of()).statusCode()).isEqualTo(401);
            }
            assertThat(status(server, 429, "GET", API + "/health", null).headers().firstValue("Retry-After")).isPresent();
            assertThat(call(server, "GET", "/agent/api/info", CONTROL, null, Map.of()).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void streamsRangesAndReturnsTheWrittenDigest() throws Exception {
        try (var server = start(true)) {
            status(server, 204, "POST", ZONE, null);
            status(server, 200, "HEAD", ZONE, null);
            var put = JSON.readTree(status(server, 200, "PUT", OBJECT, "abc").body());
            assertThat(put.path("sha256").asText()).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
            assertThat(put.path("objectName").asText()).isEqualTo("dir/file.txt");
            assertThat(put.path("size").asLong()).isEqualTo(3);
            assertThat(put.path("etag").asText()).isEqualTo(put.path("sha256").asText());
            assertThat(temp.resolve("data-root/test-zone/dir/file.txt")).hasContent("abc");
            var full = status(server, 200, "GET", OBJECT, null);
            assertThat(full.headers().firstValue("Content-Length")).hasValue("3");
            assertThat(full.body()).isEqualTo("abc");
            var range = call(server, "GET", OBJECT, DATA, null, Map.of("Range", "bytes=1-20"));
            assertThat(range.statusCode()).isEqualTo(206);
            assertThat(range.headers().firstValue("Content-Range")).hasValue("bytes 1-2/3");
            assertThat(range.headers().firstValue("Content-Length")).hasValue("2");
            assertThat(range.body()).isEqualTo("bc");
            assertThat(call(server, "GET", OBJECT, DATA, null, Map.of("Range", "bytes=-1")).body()).isEqualTo("c");
            var invalid = call(server, "GET", OBJECT, DATA, null, Map.of("Range", "bytes=3-"));
            assertThat(invalid.statusCode()).isEqualTo(416);
            assertThat(invalid.headers().firstValue("Content-Range")).hasValue("bytes */3");
            status(server, 200, "PUT", OBJECT, "");
            var empty = status(server, 200, "GET", OBJECT, null);
            assertThat(empty.headers().firstValue("Content-Length")).hasValue("0");
            assertThat(empty.body()).isEmpty();
        }
    }

    @Test
    void reusesTheConnectionAfterAnEmptyZoneResponse() throws Exception {
        try (var server = start(true)) {
            var connections = new java.util.ArrayList<okhttp3.Connection>();
            var client = new okhttp3.OkHttpClient.Builder().retryOnConnectionFailure(false)
                    .eventListener(new okhttp3.EventListener() {
                        @Override
                        public void connectionAcquired(okhttp3.Call call, okhttp3.Connection connection) {
                            connections.add(connection);
                        }
                    }).build();
            try {
                var create = new okhttp3.Request.Builder().url(uri(server, ZONE).toString())
                        .header("Authorization", "Bearer " + DATA)
                        .post(okhttp3.RequestBody.create(new byte[0], null)).build();
                try (var response = client.newCall(create).execute()) {
                    assertThat(response.code()).isEqualTo(204);
                }
                var head = create.newBuilder().head().build();
                try (var response = client.newCall(head).execute()) {
                    assertThat(response.code()).isEqualTo(200);
                }
                assertThat(connections).hasSize(2);
                assertThat(connections.get(1)).isSameAs(connections.get(0));
            } finally {
                client.connectionPool().evictAll();
            }
        }
    }

    @Test
    void rejectsChunkedUploadsWithoutReplacingTheObject() throws Exception {
        try (var server = start(true)) {
            status(server, 204, "POST", ZONE, null);
            status(server, 200, "PUT", OBJECT, "original");
            var request = HttpRequest.newBuilder(uri(server, OBJECT)).timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + DATA)
                    .PUT(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(new byte[]{42})))
                    .build();
            assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(411);
            assertThat(status(server, 200, "GET", OBJECT, null).body()).isEqualTo("original");
        }
    }

    @Test
    void returnsNotFoundAndHidesFilesystemDetails() throws Exception {
        try (var server = start(true)) {
            status(server, 404, "HEAD", ZONE, null);
            status(server, 404, "GET", ZONE + "/objects", null);
            status(server, 404, "GET", ZONE + "/stat?key=missing", null);
            status(server, 404, "DELETE", ZONE, null);
            status(server, 204, "POST", ZONE, null);
            status(server, 404, "GET", OBJECT, null);
            status(server, 404, "DELETE", OBJECT, null);
            status(server, 404, "GET", ZONE + "/o%62ject?key=missing", null);
            var invalid = call(server, "GET", ZONE + "/object?key=..%2Fprivate", DATA, null, Map.of());
            assertThat(invalid.statusCode()).isBetween(400, 499);
            assertThat(invalid.body()).doesNotContain(temp.toString(), "data-root", "../private");
        }
    }

    @Test
    void directTicketIsBoundToActionKeyExpiryAndMaximumSize() throws Exception {
        try (var server = start(true)) {
            status(server, 204, "POST", ZONE, null);
            status(server, 200, "PUT", OBJECT, "abc");
            String path = API + "/direct/download?ticket=";
            String ticket = ScopedTransferTicket.issue(DATA, "GET", "test-zone", "dir/file.txt", 60, "report.txt", null);
            status(server, 401, "GET", API + "/direct/download", null);
            var valid = call(server, "GET", path + ticket, null, null, Map.of("Range", "bytes=1-", "Origin", ORIGIN));
            assertThat(valid.statusCode()).isEqualTo(206);
            assertThat(valid.body()).isEqualTo("bc");
            assertThat(valid.headers().firstValue("Content-Disposition").orElseThrow()).contains("report.txt");
            assertThat(valid.headers().firstValue("Access-Control-Allow-Origin")).hasValue(ORIGIN);
            String tampered = (ticket.startsWith("X") ? "Y" : "X") + ticket.substring(1);
            assertThat(call(server, "GET", path + tampered, DATA, null, Map.of()).statusCode()).isEqualTo(401);
            assertThat(call(server, "GET", path + ticket + "&key=second", null, null, Map.of()).statusCode()).isBetween(400, 499);
            String upload = API + "/direct/upload?ticket=";
            assertThat(call(server, "PUT", upload + ticket, null, "abc", Map.of()).statusCode()).isEqualTo(401);
            String target = upload + ScopedTransferTicket.issue(DATA, "PUT", "test-zone", "uploaded", 60, null, 3L);
            assertThat(call(server, "PUT", target, null, "long", Map.of()).statusCode()).isEqualTo(413);
            status(server, 404, "GET", ZONE + "/object?key=uploaded", null);
            assertThat(call(server, "PUT", target, null, "abc", Map.of()).statusCode()).isEqualTo(200);
            assertThat(call(server, "PUT", target, null, "xyz", Map.of()).statusCode()).isEqualTo(409);
            String second = upload + ScopedTransferTicket.issue(DATA, "PUT", "test-zone", "uploaded", 60, null, 3L);
            assertThat(call(server, "PUT", second, null, "xyz", Map.of()).statusCode()).isEqualTo(409);
            assertThat(status(server, 200, "GET", ZONE + "/object?key=uploaded", null).body()).isEqualTo("abc");
            var past = Clock.fixed(Instant.now().minusSeconds(60), ZoneOffset.UTC);
            String expires = path + ScopedTransferTicket.issue(DATA, "GET", "test-zone", "dir/file.txt", 1, null, null, past);
            assertThat(call(server, "GET", expires, DATA, null, Map.of()).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void directDownloadPreservesUtf8ContentDisposition() throws Exception {
        try (var server = start(true)) {
            status(server, 204, "POST", ZONE, null);
            status(server, 200, "PUT", OBJECT, "abc");
            String ticket = ScopedTransferTicket.issue(DATA, "GET", "test-zone", "dir/file.txt", 60,
                    "中文 report+%.txt", null);
            var response = call(server, "GET", API + "/direct/download?ticket=" + ticket, null, null, Map.of());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Disposition")).hasValue(
                    "attachment; filename=\"=?UTF-8?Q?=E4=B8=AD=E6=96=87_report+%.txt?=\"; "
                            + "filename*=UTF-8''%E4%B8%AD%E6%96%87%20report+%25.txt");
        }
    }

    @Test
    void corsIsExactOnlyForDirectAndPreflightNeedsNoTicket() throws Exception {
        try (var server = start(true)) {
            String upload = API + "/direct/upload";
            var preflight = call(server, "OPTIONS", upload, null, null, Map.of(
                    "Origin", ORIGIN, "Access-Control-Request-Method", "PUT", "Access-Control-Request-Headers", "Content-Type"));
            assertThat(preflight.statusCode()).isEqualTo(204);
            assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin")).hasValue(ORIGIN);
            assertThat(preflight.headers().firstValue("Vary").orElseThrow()).contains("Origin");
            assertThat(preflight.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();
            assertThat(call(server, "OPTIONS", upload, null, null,
                    Map.of("Origin", ORIGIN + ".other", "Access-Control-Request-Method", "PUT"))
                    .headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
            assertThat(call(server, "GET", API + "/health", DATA, null, Map.of("Origin", ORIGIN))
                    .headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        }
    }

    @Test
    void multipartBindsTheKeyAndPublishesOnlyTheCompleteManifest() throws Exception {
        try (var server = start(true)) {
            status(server, 204, "POST", ZONE, null);
            String init = ZONE + "/multipart/init";
            String id = JSON.readTree(status(server, 200, "POST", init,
                    "{\"key\":\"partfile\",\"totalSize\":3,\"partSize\":3}").body()).path("uploadId").asText();
            String upload = ZONE + "/multipart/" + id;
            String parts = upload + "/parts";
            var malformed = status(server, 404, "GET", ZONE + "/multipart/not-an-upload/parts?key=partfile", null);
            assertThat(JSON.readTree(malformed.body()).path("code").asText()).isEqualTo("multipart-not-found");
            status(server, 404, "GET", parts + "?key=other", null);
            status(server, 404, "PUT", parts + "/1?key=other", "abc");
            status(server, 409, "POST", upload + "/complete", "{\"key\":\"partfile\",\"parts\":[]}");
            status(server, 404, "GET", ZONE + "/object?key=partfile", null);
            assertThat(JSON.readTree(status(server, 200, "PUT", parts + "/1?key=partfile", "abc").body())
                    .path("partNumber").asInt()).isEqualTo(1);
            String manifest = status(server, 200, "GET", parts + "?key=partfile", null).body();
            status(server, 200, "POST", upload + "/complete", "{\"key\":\"partfile\",\"parts\":" + manifest + "}");
            assertThat(status(server, 200, "GET", ZONE + "/object?key=partfile", null).body()).isEqualTo("abc");
            status(server, 404, "GET", parts + "?key=partfile", null);
        }
    }

    @Test
    void garbageCollectionProtectsUploadsThatWereNotClearedByTheCaller() throws Exception {
        try (var server = start(true)) {
            status(server, 204, "POST", ZONE, null);
            String id = JSON.readTree(status(server, 200, "POST", ZONE + "/multipart/init",
                    "{\"key\":\"old\",\"totalSize\":1,\"partSize\":1}").body()).path("uploadId").asText();
            Path staged = temp.resolve("data-root/.staging/uploads").resolve(id);
            Instant now = Instant.now();
            FileTime old = FileTime.from(now.minus(Duration.ofDays(2)));
            Files.setLastModifiedTime(staged.resolve("meta.json"), old);
            Files.setLastModifiedTime(staged, old);
            String nowJson = "\"now\":\"" + now + "\"";
            String gc = API + "/trash/gc";
            assertThat(JSON.readTree(status(server, 200, "POST", gc + "/candidates", "{" + nowJson + "}").body()))
                    .extracting(com.fasterxml.jackson.databind.JsonNode::asText).containsExactly(id);
            status(server, 204, "POST", gc, "{" + nowJson + "}");
            assertThat(staged).isDirectory();
            String candidates = nowJson + ",\"candidateUploadIds\":[\"" + id + "\"]";
            status(server, 204, "POST", gc, "{" + candidates + ",\"activeUploadIds\":[\"" + id + "\"]}");
            assertThat(staged).isDirectory();
            status(server, 204, "POST", gc, "{" + candidates + ",\"activeUploadIds\":[]}");
            assertThat(staged).doesNotExist();
        }
    }

    @Test
    void copiesRenamesMovesAndRestoresWithinTheDataRoot() throws Exception {
        try (var server = start(true)) {
            status(server, 204, "POST", ZONE, null);
            String other = API + "/zones/other";
            status(server, 204, "POST", other, null);
            status(server, 200, "PUT", OBJECT, "abc");
            status(server, 204, "POST", ZONE + "/copy",
                    "{\"sourceKey\":\"dir/file.txt\",\"destZone\":\"other\",\"destKey\":\"copy.txt\"}");
            status(server, 204, "POST", ZONE + "/rename", "{\"sourceKey\":\"dir/file.txt\",\"targetKey\":\"renamed.txt\"}");
            status(server, 204, "POST", ZONE + "/move",
                    "{\"sourceKey\":\"renamed.txt\",\"destZone\":\"other\",\"destKey\":\"moved.txt\"}");
            status(server, 404, "GET", OBJECT, null);
            assertThat(status(server, 200, "GET", other + "/object?key=copy.txt", null).body()).isEqualTo("abc");
            assertThat(status(server, 200, "GET", other + "/object?key=moved.txt", null).body()).isEqualTo("abc");
            status(server, 204, "DELETE", other + "/object?key=moved.txt", null);
            String zone = "{\"zoneName\":\"other\"}";
            var entries = JSON.readTree(status(server, 200, "POST", API + "/trash/list", zone).body());
            String id = entries.get(0).path("id").asText();
            var stats = JSON.readTree(status(server, 200, "POST", API + "/trash/stats", zone).body());
            assertThat(stats.path("retentionDays").asInt()).isEqualTo(7);
            assertThat(stats.path("bytes").asLong()).isEqualTo(3);
            assertThat(stats.path("storedSize").asLong()).isEqualTo(3);
            status(server, 200, "POST", API + "/trash/restore", "{\"trashId\":\"" + id + "\",\"strategy\":\"OVERWRITE\"}");
            assertThat(status(server, 200, "GET", other + "/object?key=moved.txt", null).body()).isEqualTo("abc");
        }
    }

    @Test
    void enforcesReadOnlyAndMinimumFreeSpaceOnTheConfiguredRoot() throws Exception {
        Path directory = Files.createDirectories(temp.resolve("data-root/test-zone/dir"));
        Files.writeString(directory.resolve("file.txt"), "existing");
        try (var server = start(true, true, 0)) {
            assertThat(status(server, 200, "GET", OBJECT, null).body()).isEqualTo("existing");
            status(server, 403, "PUT", OBJECT, "changed");
            assertThat(directory.resolve("file.txt")).hasContent("existing");
        }
        try (var server = start(true, false, Long.MAX_VALUE)) {
            var health = JSON.readTree(status(server, 200, "GET", API + "/health", null).body());
            assertThat(health.path("healthy").asBoolean()).isFalse();
            assertThat(health.path("message").asText()).doesNotContain(temp.toString());
            status(server, 409, "PUT", OBJECT, "changed");
            assertThat(directory.resolve("file.txt")).hasContent("existing");
        }
    }

    private StorageAgentServer start(boolean enabled) throws Exception {
        return start(enabled, false, 0);
    }

    private StorageAgentServer start(boolean enabled, boolean readOnly, long minFreeSpace) throws Exception {
        var p = new AgentProperties();
        p.setPort(0);
        p.getSsl().setEnabled(false);
        p.setControlTokenFile(temp.resolve("control.token"));
        var data = p.getData();
        data.setEnabled(enabled);
        data.setToken(DATA);
        data.setRootDir(temp.resolve("data-root"));
        data.setReadOnly(readOnly);
        data.setMinFreeSpaceBytes(minFreeSpace);
        data.setTrashRetentionDays(7);
        data.setCorsAllowedOrigins(List.of(ORIGIN));
        var server = new StorageAgentServer(p, CONTROL, null, new AgentStorageGateway(p, JSON), JSON);
        server.start();
        return server;
    }

    private HttpResponse<String> status(StorageAgentServer server, int expected, String method, String path, String body)
            throws Exception {
        var response = call(server, method, path, DATA, body, Map.of());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(expected);
        return response;
    }

    private static URI uri(StorageAgentServer server, String path) {
        return URI.create("http://127.0.0.1:" + server.getPort() + path);
    }

    private HttpResponse<String> call(StorageAgentServer server, String method, String path, String bearer, String body,
                                      Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(uri(server, path))
                .timeout(Duration.ofSeconds(5));
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        headers.forEach(request::header);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
