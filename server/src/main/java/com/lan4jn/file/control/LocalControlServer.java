package com.lan4jn.file.control;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.lan4jn.file.dto.ImportZonesRequest;
import com.lan4jn.file.dto.StorageDatasourceSaveRequest;
import com.lan4jn.file.dto.StorageDatasourceTestRequest;
import com.lan4jn.file.dto.ZoneRecoverRequest;
import com.lan4jn.file.dto.ZoneReplicaSaveRequest;
import com.lan4jn.file.service.AppInfoService;
import com.lan4jn.file.service.LocalStorageOperations;
import com.lan4jn.file.service.StorageDatasourceAdminService;
import com.lan4jn.file.storage.StorageException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PreDestroy;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
public class LocalControlServer {
    private static final Logger log = LogManager.getLogger(LocalControlServer.class);
    private static final String PREFIX = "/internal/control/";
    private static final String TOKEN_HEADER = "X-Local-Control-Token";
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    private static final Map<String, Boolean> OK = Map.of("ok", true);
    private static final Map<String, Boolean> DELETED = Map.of("deleted", true);

    private final LocalControlProperties properties;
    private final ObjectMapper json;
    private final ObjectMapper replicationRequests;
    private final ObjectReader zoneUpdateRequests;
    private final AppInfoService appInfo;
    private final LocalStorageOperations storage;
    private HttpServer server;
    private ExecutorService workers;
    private LocalControlDiscoveryFile discovery;

    public LocalControlServer(LocalControlProperties properties, ObjectMapper json, AppInfoService appInfo,
                              LocalStorageOperations storage) {
        this.properties = properties;
        this.json = json;
        this.replicationRequests = ReplicationControlParameters.requestMapper(json);
        this.zoneUpdateRequests = replicationRequests.readerFor(ZoneUpdateRequest.class)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.appInfo = appInfo;
        this.storage = storage;
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (!properties.isEnabled() || server != null) {
            return;
        }
        try {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String token = HexFormat.of().formatHex(random);
            byte[] expectedToken = token.getBytes(StandardCharsets.US_ASCII);

            InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            server = HttpServer.create(new InetSocketAddress(loopback, properties.getPort()), 16);
            workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32),
                    task -> new Thread(task, "local-control-request"));
            server.setExecutor(workers);
            server.createContext("/", exchange -> handle(exchange, expectedToken));
            int port = server.getAddress().getPort();
            byte[] metadata = json.writeValueAsBytes(new Discovery(port, token, ProcessHandle.current().pid()));
            server.start();
            discovery = LocalControlDiscoveryFile.publish(properties.getTokenFile(), metadata, json);
            log.info("本机控制面已监听 127.0.0.1:{}", port);
        } catch (IOException | RuntimeException failure) {
            shutdown(0);
            throw new IllegalStateException("本机控制面启动失败，检查端口和发现文件权限", failure);
        }
    }

    @PreDestroy
    synchronized void stop() {
        shutdown(1);
    }

    private void shutdown(int graceSeconds) {
        if (server != null) {
            server.stop(graceSeconds);
            server = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        if (discovery != null) {
            try {
                discovery.close();
            } catch (IOException e) {
                log.warn("无法清理本机控制面发现文件（{}）", e.getClass().getSimpleName());
            } finally {
                discovery = null;
            }
        }
    }

    private void handle(HttpExchange exchange, byte[] expectedToken) throws IOException {
        try (exchange) {
            List<String> values = exchange.getRequestHeaders().get(TOKEN_HEADER);
            if (values == null || values.size() != 1 || !MessageDigest.isEqual(expectedToken,
                    values.get(0).getBytes(StandardCharsets.UTF_8))) {
                send(exchange, 401, Map.of("error", "Unauthorized"));
                return;
            }

            int status = 200;
            Object response;
            try {
                response = dispatch(exchange);
            } catch (ControlError e) {
                status = e.status;
                response = Map.of("error", e.getMessage());
            } catch (IllegalArgumentException e) {
                status = 400;
                response = Map.of("error", message(e, "参数不符合要求"));
            } catch (IllegalStateException | StorageException | UnsupportedOperationException e) {
                status = 409;
                response = Map.of("error", message(e, "当前存储状态不允许该操作"));
            } catch (RuntimeException e) {
                status = 500;
                response = Map.of("error", "本机控制面操作未成功");
                log.error("本机控制面操作失败（{}）", e.getClass().getSimpleName());
            }
            send(exchange, status, response);
        }
    }

    private Object dispatch(HttpExchange exchange) {
        String path = exchange.getRequestURI().getPath();
        if (!path.startsWith(PREFIX) || exchange.getRequestURI().getRawPath().toLowerCase(Locale.ROOT).contains("%2f")) {
            throw notFound();
        }
        String[] parts = path.substring(PREFIX.length()).split("/", -1);
        return switch (parts[0]) {
            case "ping" -> {
                requirePathLength(parts, 1);
                requireMethod(exchange, "GET");
                storage.ping();
                yield new Ping(true, "online", appInfo.getCurrentVersion(), ProcessHandle.current().pid());
            }
            case "health" -> {
                requirePathLength(parts, 1);
                requireMethod(exchange, "GET");
                yield storage.health();
            }
            case "datasources" -> datasources(exchange, parts);
            case "zones" -> zones(exchange, parts);
            case "replication" -> {
                requirePathLength(parts, 2);
                if (!"overview".equals(parts[1])) {
                    throw notFound();
                }
                requireMethod(exchange, "GET");
                yield storage.replicationOverview();
            }
            default -> throw notFound();
        };
    }

    private Object datasources(HttpExchange exchange, String[] parts) {
        String method = exchange.getRequestMethod();
        if (parts.length == 1) {
            return switch (method) {
                case "GET" -> storage.datasource(StorageDatasourceAdminService::listDatasources);
                case "POST" -> {
                    var request = readBody(exchange, StorageDatasourceSaveRequest.class);
                    yield storage.datasource(service -> service.createDatasource(request));
                }
                default -> throw methodNotAllowed(exchange, "GET, POST");
            };
        }
        String id = requireId(parts[1]);
        if (parts.length == 2) {
            if ("test".equals(id)) {
                requireMethod(exchange, "POST");
                var request = readBody(exchange, StorageDatasourceTestRequest.class);
                return storage.datasource(service -> service.testConnection(request));
            }
            return switch (method) {
                case "GET" -> storage.datasource(service -> service.getDatasource(id));
                case "PUT" -> {
                    var request = readBody(exchange, StorageDatasourceSaveRequest.class);
                    yield storage.datasource(service -> service.updateDatasource(id, request));
                }
                case "DELETE" -> storage.datasource(service -> {
                    service.deleteDatasource(id);
                    return OK;
                });
                default -> throw methodNotAllowed(exchange, "GET, PUT, DELETE");
            };
        }
        requirePathLength(parts, 3);
        return switch (parts[2]) {
            case "toggle" -> {
                requireMethod(exchange, "POST");
                Boolean enabled = readBody(exchange, ToggleRequest.class).enabled();
                if (enabled == null) {
                    throw new IllegalArgumentException("缺少 enabled 参数");
                }
                yield storage.datasource(service -> service.toggleDatasource(id, enabled));
            }
            case "default" -> {
                requireMethod(exchange, "POST");
                yield storage.datasource(service -> service.setDefaultDatasource(id));
            }
            case "scan-zones" -> {
                requireMethod(exchange, "GET");
                yield storage.datasource(service -> service.scanPhysicalZones(id));
            }
            case "import-zones" -> {
                requireMethod(exchange, "POST");
                var request = readBody(exchange, ImportZonesRequest.class);
                yield storage.datasource(service -> service.importPhysicalZones(id, request));
            }
            default -> throw notFound();
        };
    }

    private Object zones(HttpExchange exchange, String[] parts) {
        if (parts.length == 1) {
            return switch (exchange.getRequestMethod()) {
                case "GET" -> storage.listZones();
                case "POST" -> {
                    var request = readBody(exchange, ZoneCreateRequest.class);
                    if (request.datasourceId() == null || request.datasourceId().isBlank()) {
                        throw new IllegalArgumentException("请选择文件区所属的数据源");
                    }
                    yield storage.createZone(request.datasourceId(), request.displayName(), request.physicalName(),
                            request.description(), Boolean.TRUE.equals(request.readOnly()));
                }
                default -> throw methodNotAllowed(exchange, "GET, POST");
            };
        }
        String id = requireId(parts[1]);
        if (parts.length > 2) {
            return zoneReplication(exchange, parts, id);
        }
        return switch (exchange.getRequestMethod()) {
            case "PUT" -> {
                if (exchange.getRequestURI().getRawQuery() != null) {
                    throw new IllegalArgumentException("更新文件区不接受查询参数");
                }
                ZoneUpdateRequest request = readBody(exchange, zoneUpdateRequests);
                if (request.readOnly() == null) {
                    throw new IllegalArgumentException("缺少 readOnly 参数");
                }
                yield storage.updateZone(id, request.name(), request.description(), request.readOnly())
                        .orElseThrow(LocalControlServer::notFound);
            }
            case "DELETE" -> {
                String query = exchange.getRequestURI().getRawQuery();
                if (!"keepPhysicalData=true".equals(query) && !"keepPhysicalData=false".equals(query)) {
                    throw new IllegalArgumentException("必须明确指定 keepPhysicalData=true 或 keepPhysicalData=false");
                }
                storage.deleteZone(id, "keepPhysicalData=true".equals(query));
                yield OK;
            }
            default -> throw methodNotAllowed(exchange, "PUT, DELETE");
        };
    }

    private Object zoneReplication(HttpExchange exchange, String[] parts, String zoneId) {
        return switch (parts[2]) {
            case "replicas" -> zoneReplicas(exchange, parts, zoneId);
            case "replication-tasks" -> {
                if (parts.length == 4 && "retry-dead".equals(parts[3])) {
                    requireMethod(exchange, "POST");
                    yield Map.of("retriedCount", storage.retryDeadTasks(zoneId));
                }
                requirePathLength(parts, 3);
                requireMethod(exchange, "GET");
                var query = ReplicationControlParameters.taskQuery(exchange.getRequestURI().getRawQuery());
                yield storage.listReplicationTasks(zoneId, query.status(), query.page(), query.size());
            }
            case "reconcile" -> {
                requirePathLength(parts, 3);
                requireMethod(exchange, "POST");
                yield storage.reconcileZone(zoneId);
            }
            case "recover" -> {
                requirePathLength(parts, 3);
                requireMethod(exchange, "POST");
                var target = ReplicationControlParameters.recoveryTarget(exchange.getRequestURI().getRawQuery());
                yield storage.recoverZone(zoneId, readBody(exchange, ZoneRecoverRequest.class, replicationRequests),
                        target.datasourceId(), target.physicalName());
            }
            default -> throw notFound();
        };
    }

    private Object zoneReplicas(HttpExchange exchange, String[] parts, String zoneId) {
        String method = exchange.getRequestMethod();
        if (parts.length == 3) {
            return switch (method) {
                case "GET" -> storage.listReplicas(zoneId);
                case "POST" -> storage.createReplica(zoneId, readBody(exchange, ZoneReplicaSaveRequest.class, replicationRequests));
                default -> throw methodNotAllowed(exchange, "GET, POST");
            };
        }
        requirePathLength(parts, 4);
        String replicaId = requireId(parts[3]);
        return switch (method) {
            case "PUT" -> storage.updateReplica(zoneId, replicaId,
                    readBody(exchange, ZoneReplicaSaveRequest.class, replicationRequests));
            case "DELETE" -> {
                storage.deleteReplica(zoneId, replicaId);
                yield DELETED;
            }
            default -> throw methodNotAllowed(exchange, "PUT, DELETE");
        };
    }

    private <T> T readBody(HttpExchange exchange, Class<T> type) {
        return readBody(exchange, type, json);
    }

    private <T> T readBody(HttpExchange exchange, Class<T> type, ObjectMapper mapper) {
        return readBody(exchange, mapper.readerFor(type));
    }

    private <T> T readBody(HttpExchange exchange, ObjectReader reader) {
        try {
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                throw new ControlError(413, "请求体过大");
            }
            T value = reader.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
            if (value != null) {
                return value;
            }
        } catch (IOException e) {
            // Avoid echoing JSON parser details, which can contain storage credentials.
            throw new ControlError(400, "请求体格式错误");
        }
        throw new ControlError(400, "缺少 JSON 请求体");
    }

    private void send(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] body;
        try {
            body = json.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            status = 500;
            body = "{\"error\":\"Response unavailable\"}".getBytes(StandardCharsets.UTF_8);
            log.error("本机控制面响应序列化失败（{}）", e.getClass().getSimpleName());
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static void requirePathLength(String[] parts, int length) {
        if (parts.length != length) {
            throw notFound();
        }
    }

    private static String requireId(String id) {
        if (id.isBlank() || id.equals(".") || id.equals("..") || id.indexOf('\\') >= 0
                || id.codePoints().anyMatch(Character::isISOControl)) {
            throw notFound();
        }
        return id;
    }

    private static void requireMethod(HttpExchange exchange, String method) {
        if (!method.equals(exchange.getRequestMethod())) {
            throw methodNotAllowed(exchange, method);
        }
    }

    private static ControlError notFound() {
        return new ControlError(404, "Not Found");
    }

    private static ControlError methodNotAllowed(HttpExchange exchange, String allow) {
        exchange.getResponseHeaders().set("Allow", allow);
        return new ControlError(405, "Method Not Allowed");
    }

    private static String message(RuntimeException exception, String fallback) {
        return exception.getMessage() == null ? fallback : exception.getMessage();
    }

    private record Discovery(int port, String token, long pid) {
    }

    private record Ping(boolean ok, String mode, String version, long pid) {
    }

    private record ToggleRequest(Boolean enabled) {
    }

    private record ZoneCreateRequest(String datasourceId, String displayName, String physicalName, String description,
                                     Boolean readOnly) {
    }

    private record ZoneUpdateRequest(String name, String description, Boolean readOnly) {
    }

    private static final class ControlError extends RuntimeException {
        private final int status;

        private ControlError(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
