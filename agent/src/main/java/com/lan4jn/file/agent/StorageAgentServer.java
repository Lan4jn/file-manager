package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.storage.StorageException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Independent HTTP(S) listener; intentionally not registered in the main Spring application. */
public final class StorageAgentServer implements AutoCloseable {
    private static final Logger log = LogManager.getLogger(StorageAgentServer.class);
    private static final String API_PREFIX = "/agent/api";
    private static final String DATA_PREFIX = "/agent/data";
    private static final int REQUEST_THREADS = 8;
    private static final String JSON_CONTENT = "application/json; charset=UTF-8";
    private static final String VERSION = loadVersion();

    private final AgentProperties properties;
    private final byte[] tokenDigest;
    private final AgentTls tls;
    private final AgentStorageGateway gateway;
    private final ObjectMapper json;
    private final AgentStorageRoutes routes;
    private final HostFilesystemBrowser filesystem = new HostFilesystemBrowser();
    private final FailureLimiter limiter = new FailureLimiter();
    private final Semaphore dataRequests = new Semaphore(REQUEST_THREADS - 2);

    private AgentDataPlaneHandler dataPlane;
    private HttpServer server;
    private ExecutorService workers;
    private String hostName;
    private boolean closed;

    public StorageAgentServer(AgentProperties properties, String token, AgentTls tls,
                              AgentStorageGateway gateway, ObjectMapper json) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("Agent Token 不能为空");
        }
        this.properties = properties;
        this.tokenDigest = digest(token);
        this.tls = tls;
        this.gateway = gateway;
        this.json = json;
        this.routes = new AgentStorageRoutes(gateway, json);
    }

    public synchronized void start() throws IOException {
        if (closed || server != null) {
            throw new IllegalStateException("Agent 不能重复启动");
        }
        properties.validate();
        if (properties.getSsl().isEnabled() != (tls != null)) {
            throw new IllegalArgumentException("Agent TLS 配置与证书状态不一致");
        }
        InetAddress bind = properties.resolveBindAddress();
        HttpsConfigurator httpsConfiguration = null;
        if (tls != null) {
            if (tls.context() == null) {
                throw new IllegalArgumentException("Agent TLS 上下文不能为空");
            }
            tls.context().getDefaultSSLParameters(); // Verify initialization before opening the socket.
            httpsConfiguration = new HttpsConfigurator(tls.context());
        }
        hostName = resolveHostName();
        try {
            if (properties.getData().isEnabled()) {
                String dataToken = AgentTokenFile.resolveData(properties);
                if (MessageDigest.isEqual(tokenDigest, digest(dataToken))) {
                    throw new IllegalArgumentException("Agent Admin 与 Data Token 必须不同");
                }
                dataPlane = new AgentDataPlaneHandler(properties.getData(), dataToken, json);
            }
            InetSocketAddress address = new InetSocketAddress(bind, properties.getPort());
            if (httpsConfiguration == null) {
                server = HttpServer.create(address, 32);
            } else {
                HttpsServer https = HttpsServer.create(address, 32);
                server = https;
                https.setHttpsConfigurator(httpsConfiguration);
            }
            workers = new ThreadPoolExecutor(REQUEST_THREADS, REQUEST_THREADS, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(64), task -> new Thread(task, "storage-agent-request"));
            server.setExecutor(workers);
            server.createContext("/", this::handle);
            server.start();
            if (tls == null && !bind.isLoopbackAddress()) {
                System.err.println("[StorageAgent] WARNING：HTTP 明文传输，Bearer 令牌和数据均未加密；仅限隔离可信内网使用，请勿暴露到公网。");
            }
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    public synchronized int getPort() {
        if (server == null) {
            throw new IllegalStateException("Agent 尚未启动");
        }
        return server.getAddress().getPort();
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            if (server != null) {
                server.stop(1);
                server = null;
            }
            if (workers != null) {
                workers.shutdownNow();
            }
            gateway.close();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; script-src 'self'; "
                    + "style-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
            String path = exchange.getRequestURI().getPath();
            if (path.equals(DATA_PREFIX) || path.startsWith(DATA_PREFIX + "/")) {
                handleData(exchange);
                return;
            }
            try {
                if (path.equals(API_PREFIX) || path.startsWith(API_PREFIX + "/")) {
                    if (!authenticate(exchange)) {
                        return;
                    }
                    if (path.equals(API_PREFIX) || exchange.getRequestURI().getRawPath().toLowerCase(Locale.ROOT)
                            .contains("%2f")) {
                        throw AgentStorageRoutes.RouteError.notFound();
                    }
                    dispatch(exchange, path.substring(API_PREFIX.length() + 1).split("/", -1));
                } else {
                    serveRoot(exchange);
                }
            } catch (AgentStorageRoutes.RouteError e) {
                error(exchange, e.status, e.getMessage());
            } catch (AgentStorageGateway.Unavailable e) {
                error(exchange, 503, message(e, "本机存储控制面暂不可用，请稍后再试"));
            } catch (IllegalArgumentException e) {
                error(exchange, 400, message(e, "参数不符合要求"));
            } catch (IllegalStateException | StorageException | UnsupportedOperationException e) {
                error(exchange, 409, message(e, "当前存储状态不允许该操作"));
            } catch (RuntimeException e) {
                log.error("Agent 操作失败（{}）", e.getClass().getSimpleName());
                error(exchange, 500, "Agent 操作未成功");
            }
        }
    }

    private void handleData(HttpExchange exchange) throws IOException {
        if (dataPlane == null) {
            error(exchange, 404, "Not Found");
            return;
        }
        if (!dataRequests.tryAcquire()) {
            exchange.getResponseHeaders().set("Retry-After", "1");
            error(exchange, 503, "Data plane busy");
            return;
        }
        try {
            dataPlane.handle(exchange);
        } finally {
            dataRequests.release();
        }
    }

    private void dispatch(HttpExchange exchange, String[] parts) throws IOException {
        if (parts.length == 1 && ("info".equals(parts[0]) || "ping".equals(parts[0]))) {
            AgentStorageRoutes.requireMethod(exchange, "GET");
            var status = gateway.status();
            sendJson(exchange, 200, new Info(VERSION, hostName, System.getProperty("os.name"),
                    System.getProperty("os.arch"), status.online() ? "online" : "offline", status.online(),
                    status.pid(), tls != null, tls == null ? null : tls.certSha256(),
                    status.online() ? null : "主服务未在线，Agent 仅支持在线管理。"));
        } else if (parts.length == 2 && "fs".equals(parts[0]) && "browse".equals(parts[1])) {
            AgentStorageRoutes.requireMethod(exchange, "GET");
            sendJson(exchange, 200, filesystem.browse(directoryParameter(exchange.getRequestURI().getRawQuery())));
        } else {
            var response = routes.dispatch(exchange, parts);
            sendJson(exchange, response.status(), response.body());
        }
    }

    private boolean authenticate(HttpExchange exchange) throws IOException {
        List<String> authorization = exchange.getRequestHeaders().get("Authorization");
        List<String> alternate = exchange.getRequestHeaders().get("X-Agent-Token");
        String token = null;
        if (authorization != null && authorization.size() == 1 && alternate == null) {
            String header = authorization.get(0);
            if (header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                token = header.substring(7);
            }
        } else if (alternate != null && alternate.size() == 1 && authorization == null) {
            token = alternate.get(0);
        }
        boolean valid = token != null && MessageDigest.isEqual(tokenDigest, digest(token));
        String ip = exchange.getRemoteAddress().getAddress().getHostAddress();
        int result = limiter.check(ip, valid);
        if (result == 429) {
            exchange.getResponseHeaders().set("Retry-After", Long.toString(FailureLimiter.BACKOFF.toSeconds()));
            error(exchange, result, "认证失败过多，请稍后重试");
        } else if (result == 401) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"storage-agent\"");
            error(exchange, result, "Unauthorized");
        }
        return result == 200;
    }

    private void serveRoot(HttpExchange exchange) throws IOException {
        if (!"/".equals(exchange.getRequestURI().getRawPath())) {
            throw AgentStorageRoutes.RouteError.notFound();
        }
        String method = exchange.getRequestMethod();
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            throw AgentStorageRoutes.methodNotAllowed(exchange, "GET, HEAD");
        }
        sendJson(exchange, 200, Map.of("service", "file-manager-agent", "version", VERSION, "ui", "detached"));
    }

    private static String loadVersion() {
        var version = new Properties();
        try (var input = StorageAgentServer.class.getResourceAsStream("/agent-version.properties")) {
            if (input == null) {
                throw new IllegalStateException("Agent 缺少版本资源");
            }
            version.load(input);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取 Agent 版本资源", e);
        }
        String value = version.getProperty("version");
        if (value == null || value.isBlank() || value.contains("${")) {
            throw new IllegalStateException("Agent 版本资源未由构建生成");
        }
        return value;
    }

    private static String directoryParameter(String query) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        if (!query.startsWith("path=") || query.contains("&")) {
            throw new IllegalArgumentException("仅支持单个 path 查询参数");
        }
        return URLDecoder.decode(query.substring(5), StandardCharsets.UTF_8);
    }

    private void error(HttpExchange exchange, int status, String message) throws IOException {
        sendJson(exchange, status, Map.of("error", message));
    }

    private void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes;
        try {
            bytes = json.writeValueAsBytes(body);
        } catch (IOException e) {
            log.error("Agent 响应序列化失败（{}）", e.getClass().getSimpleName());
            status = 500;
            bytes = "{\"error\":\"Response unavailable\"}".getBytes(StandardCharsets.UTF_8);
        }
        send(exchange, status, JSON_CONTENT, bytes);
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String message(RuntimeException error, String fallback) {
        return error.getMessage() == null || error.getMessage().isBlank() ? fallback : error.getMessage();
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Java 运行时不支持 SHA-256", e);
        }
    }

    private static String resolveHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            String fallback = System.getenv("HOSTNAME");
            if (fallback == null || fallback.isBlank()) {
                fallback = System.getenv("COMPUTERNAME");
            }
            return fallback == null || fallback.isBlank() ? "localhost" : fallback;
        }
    }

    private record Info(String version, String hostName, String osName, String osArch, String controlMode,
                        boolean mainServerOnline, Long mainServerPid, boolean tlsEnabled, String certSha256, String message) {
    }

    static final class FailureLimiter {
        private static final int MAX_TRACKED_IPS = 4096;
        private static final int MAX_FAILURES = 10;
        static final Duration BACKOFF = Duration.ofSeconds(30);
        private final Map<String, Failures> byIp = new LinkedHashMap<>(16, 0.75f, true);

        synchronized int check(String ip, boolean valid) {
            long now = System.nanoTime();
            Failures pending = byIp.get(ip);
            if (pending != null && now - pending.time() >= BACKOFF.toNanos()) {
                byIp.remove(ip);
                pending = null;
            }
            if (pending != null && pending.count() >= MAX_FAILURES) {
                return 429;
            }
            if (valid) {
                byIp.remove(ip);
                return 200;
            }
            byIp.put(ip, new Failures(pending == null ? 1 : pending.count() + 1, now));
            if (byIp.size() > MAX_TRACKED_IPS) {
                var oldest = byIp.keySet().iterator();
                oldest.next();
                oldest.remove();
            }
            return 401;
        }

        private record Failures(int count, long time) {
        }
    }
}
