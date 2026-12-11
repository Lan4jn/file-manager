package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.utils.PrivateFileSupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Probes the local control plane before forwarding an operation; never replays uncertain writes. */
public final class AgentStorageGateway implements AutoCloseable {
    private static final String CONTROL_PREFIX = "/internal/control";
    private static final String TOKEN_HEADER = "X-Local-Control-Token";
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration OPERATION_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration MAINTENANCE_TIMEOUT = Duration.ofMinutes(5);
    private static final Pattern MAINTENANCE_PATH = Pattern.compile("/zones/[^/?]+/(?:reconcile|recover)");
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");
    private static final int DISCOVERY_LIMIT = 1024;
    private static final int RESPONSE_LIMIT = 8 * 1024 * 1024;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE");

    private final Path discoveryFile;
    private final ObjectMapper json;
    private final HttpClient transport = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(1)).build();
    private volatile boolean closed;

    public AgentStorageGateway(AgentProperties properties, ObjectMapper json) {
        this.discoveryFile = properties.getControlTokenFile().toAbsolutePath().normalize();
        this.json = Objects.requireNonNull(json);
    }

    public Status status() {
        requireOpen();
        Discovery online = probe();
        return online == null ? new Status(false, null) : new Status(true, online.pid());
    }

    public Response execute(String method, String controlPath, byte[] body) {
        requireOpen();
        URI uri = requireControlPath(method, controlPath, body);
        Discovery online = probe();
        if (online == null) {
            throw new Unavailable("主服务控制面不可用，Agent 仅支持在线管理");
        }
        // JDK 17 normally retries only safe/unsent requests; refuse writes if its global opt-in is set.
        String allMethodRetry = System.getProperty("jdk.httpclient.enableAllMethodRetry");
        if (!"GET".equals(method) && allMethodRetry != null
                && (allMethodRetry.isEmpty() || Boolean.parseBoolean(allMethodRetry))) {
            throw new Unavailable("JDK HTTP 客户端启用了重试所有方法，拒绝发送写请求");
        }
        try {
            Duration timeout = "POST".equals(method) && MAINTENANCE_PATH.matcher(uri.getRawPath()).matches()
                    ? MAINTENANCE_TIMEOUT : OPERATION_TIMEOUT;
            Response response = send(online, method, controlPath, body, timeout);
            if (response.status() == 401 || response.status() == 403) {
                throw new Unavailable("主服务控制面认证失败，请重新发现");
            }
            if (response.status() >= 400) {
                JsonNode error = response.body().path("error");
                return new Response(response.status(), json.createObjectNode().put("error",
                        error.isTextual() ? error.textValue() : "主服务控制面操作未成功"));
            }
            return response;
        } catch (IOException failure) {
            throw new Unavailable("主服务控制面请求中断；操作结果未知，未重试");
        }
    }

    private Discovery probe() {
        Discovery known = readDiscovery();
        if (known == null) {
            return null;
        }
        try {
            Response ping = send(known, "GET", "/ping", null, PROBE_TIMEOUT);
            JsonNode value = ping.body();
            JsonNode pid = value.path("pid");
            if (ping.status() == 200 && value.path("ok").isBoolean() && value.path("ok").booleanValue()
                    && "online".equals(value.path("mode").asText()) && pid.isIntegralNumber()
                    && pid.canConvertToLong() && pid.longValue() == known.pid()) {
                return known;
            }
        } catch (IOException failure) {
            // Absent, stale or unreachable discovery means the control plane is offline.
        }
        return null;
    }

    private Discovery readDiscovery() {
        try {
            Path parent = discoveryFile.getParent();
            if (parent == null) {
                return null;
            }
            // Match the publishing side's real parent policy without creating or modifying anything.
            Path directory = parent.toRealPath();
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            var posix = Files.getFileAttributeView(directory, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (posix != null) {
                var permissions = posix.readAttributes().permissions();
                if (permissions.contains(PosixFilePermission.GROUP_WRITE)
                        || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                    return null;
                }
            }
            Path target = directory.resolve(discoveryFile.getFileName());
            PrivateFileSupport.requirePrivateFile(target);
            byte[] bytes = PrivateFileSupport.read(target, DISCOVERY_LIMIT + 1);
            if (bytes.length > DISCOVERY_LIMIT) {
                return null;
            }
            JsonNode root = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(bytes);
            JsonNode port = root.path("port");
            JsonNode pid = root.path("pid");
            JsonNode token = root.path("token");
            if (!root.isObject() || root.size() != 3 || !port.isIntegralNumber() || !port.canConvertToInt()
                    || port.intValue() < 1 || port.intValue() > 65535 || !pid.isIntegralNumber()
                    || !pid.canConvertToLong() || pid.longValue() < 1 || !token.isTextual()
                    || !TOKEN.matcher(token.textValue()).matches()) {
                return null;
            }
            return new Discovery(port.intValue(), token.textValue(), pid.longValue());
        } catch (IOException | SecurityException failure) {
            return null;
        }
    }

    private Response send(Discovery online, String method, String path, byte[] body, Duration timeout) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + online.port() + CONTROL_PREFIX + path))
                .header(TOKEN_HEADER, online.token()).header("Content-Type", "application/json; charset=UTF-8")
                .timeout(timeout).method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body)).build();
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        var call = transport.sendAsync(request, response -> HttpResponse.BodySubscribers.mapping(
                HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk -> chunk.ifPresent(bytes -> {
                    if (bytes.length > RESPONSE_LIMIT - content.size()) {
                        throw new UncheckedIOException(new IOException("主服务控制面响应过大"));
                    }
                    content.writeBytes(bytes);
                })), ignored -> content.toByteArray()));
        try {
            // The JDK request timer alone may stop at response headers; bound the body read as well.
            var response = call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() >= 400 && response.body().length == 0) {
                return new Response(response.statusCode(), json.createObjectNode());
            }
            JsonNode node = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(response.body());
            if (node == null || node.isMissingNode()) {
                throw new IOException("缺少 JSON 内容");
            }
            return new Response(response.statusCode(), node);
        } catch (InterruptedException interrupted) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("主服务控制面请求中断", interrupted);
        } catch (TimeoutException timeoutFailure) {
            call.cancel(true);
            throw new IOException("主服务控制面请求超时", timeoutFailure);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException failure) {
                throw failure;
            }
            throw new IOException("主服务控制面请求失败", failed.getCause());
        }
    }

    private static URI requireControlPath(String method, String path, byte[] body) {
        if (method == null || !METHODS.contains(method) || path == null || ("GET".equals(method) && body != null)) {
            throw new IllegalArgumentException("无效的本机控制面请求");
        }
        try {
            URI uri = new URI(path);
            String decoded = uri.getPath();
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawFragment() != null || decoded == null
                    || !decoded.startsWith("/") || decoded.startsWith("//") || decoded.contains("\\")) {
                throw new IllegalArgumentException("无效的本机控制面路径");
            }
            for (String segment : decoded.split("/")) {
                if (segment.equals(".") || segment.equals("..")) {
                    throw new IllegalArgumentException("无效的本机控制面路径");
                }
            }
            return uri;
        } catch (URISyntaxException failure) {
            throw new IllegalArgumentException("无效的本机控制面路径");
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new Unavailable("存储网关已关闭");
        }
    }

    @Override
    public void close() {
        closed = true;
    }

    public record Status(boolean online, Long pid) {
    }

    public record Response(int status, JsonNode body) {
    }

    public static final class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message);
        }
    }

    private record Discovery(int port, String token, long pid) {
    }
}
