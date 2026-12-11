package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Collectors;

/** Checks the Agent route and forwards the request to the local control plane. */
final class AgentStorageRoutes {
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    private final AgentStorageGateway gateway;
    private final ObjectMapper json;

    AgentStorageRoutes(AgentStorageGateway gateway, ObjectMapper json) {
        this.gateway = gateway;
        this.json = json;
    }

    AgentStorageGateway.Response dispatch(HttpExchange exchange, String[] parts) throws IOException {
        return switch (parts[0]) {
            case "health" -> {
                requirePathLength(parts, 1);
                requireMethod(exchange, "GET");
                yield forward(exchange, "/health", null);
            }
            case "datasources" -> datasources(exchange, parts);
            case "zones" -> zones(exchange, parts);
            case "replication" -> {
                if (parts.length != 2 || !"overview".equals(parts[1])) {
                    throw RouteError.notFound();
                }
                requireMethod(exchange, "GET");
                yield forward(exchange, "/replication/overview", null);
            }
            default -> throw RouteError.notFound();
        };
    }

    private AgentStorageGateway.Response datasources(HttpExchange exchange, String[] parts) {
        String method = exchange.getRequestMethod();
        String collection = "/datasources";
        if (parts.length == 1) {
            return switch (method) {
                case "GET" -> forward(exchange, collection, null);
                case "POST" -> forward(exchange, collection, jsonBody(exchange));
                default -> throw methodNotAllowed(exchange, "GET, POST");
            };
        }
        String id = requireId(parts[1]);
        String resource = collection + "/" + id;
        if (parts.length == 2) {
            if ("test".equals(id)) {
                requireMethod(exchange, "POST");
                return forward(exchange, resource, jsonBody(exchange));
            }
            return switch (method) {
                case "GET", "DELETE" -> forward(exchange, resource, null);
                case "PUT" -> forward(exchange, resource, jsonBody(exchange));
                default -> throw methodNotAllowed(exchange, "GET, PUT, DELETE");
            };
        }
        requirePathLength(parts, 3);
        String action = resource + "/" + parts[2];
        return switch (parts[2]) {
            case "toggle" -> {
                requireMethod(exchange, "POST");
                byte[] body = readBody(exchange);
                if (readJson(body, ToggleRequest.class).enabled() == null) {
                    throw new IllegalArgumentException("缺少 enabled 参数");
                }
                yield forward(exchange, action, body);
            }
            case "default" -> {
                requireMethod(exchange, "POST");
                yield forward(exchange, action, null);
            }
            case "scan-zones" -> {
                requireMethod(exchange, "GET");
                yield forward(exchange, action, null);
            }
            case "import-zones" -> {
                requireMethod(exchange, "POST");
                yield forward(exchange, action, jsonBody(exchange));
            }
            default -> throw RouteError.notFound();
        };
    }

    private AgentStorageGateway.Response zones(HttpExchange exchange, String[] parts) throws IOException {
        String collection = "/zones";
        String method = exchange.getRequestMethod();
        if (parts.length == 1) {
            return switch (method) {
                case "GET" -> forward(exchange, collection, null);
                case "POST" -> {
                    var zone = readJson(readBody(exchange), ZoneCreateRequest.class);
                    if (zone.datasourceId() == null || zone.datasourceId().isBlank()) {
                        throw new IllegalArgumentException("请选择文件区所属的数据源");
                    }
                    if (zone.name() == null || zone.name().isBlank()) {
                        throw new IllegalArgumentException("请输入文件区名称");
                    }
                    byte[] body = json.writeValueAsBytes(new ControlZoneCreateRequest(zone.datasourceId(), zone.name(),
                            zone.physicalName(), zone.description(), Boolean.TRUE.equals(zone.readOnly())));
                    yield forward(exchange, collection, body);
                }
                default -> throw methodNotAllowed(exchange, "GET, POST");
            };
        }
        String resource = collection + "/" + requireId(parts[1]);
        if (parts.length > 2) {
            return zoneReplication(exchange, parts, resource);
        }
        return switch (method) {
            case "PUT" -> forward(exchange, resource, jsonBody(exchange));
            case "DELETE" -> {
                String query = exchange.getRequestURI().getRawQuery();
                if (!"keepPhysicalData=true".equals(query) && !"keepPhysicalData=false".equals(query)) {
                    throw new IllegalArgumentException("必须明确指定 keepPhysicalData=true 或 keepPhysicalData=false");
                }
                yield forward(exchange, resource, null);
            }
            default -> throw methodNotAllowed(exchange, "PUT, DELETE");
        };
    }

    private AgentStorageGateway.Response zoneReplication(HttpExchange exchange, String[] parts, String zone) {
        String resource = zone + "/" + parts[2];
        // The Server validates replication query parameters and request fields against its own protocol types.
        return switch (parts[2]) {
            case "replicas" -> zoneReplicas(exchange, parts, resource);
            case "replication-tasks" -> {
                if (parts.length == 4 && "retry-dead".equals(parts[3])) {
                    requireMethod(exchange, "POST");
                    yield forward(exchange, resource + "/retry-dead", null);
                }
                requirePathLength(parts, 3);
                requireMethod(exchange, "GET");
                yield forward(exchange, resource, null);
            }
            case "reconcile" -> {
                requirePathLength(parts, 3);
                requireMethod(exchange, "POST");
                yield forward(exchange, resource, null);
            }
            case "recover" -> {
                requirePathLength(parts, 3);
                requireMethod(exchange, "POST");
                yield forward(exchange, resource, jsonBody(exchange));
            }
            default -> throw RouteError.notFound();
        };
    }

    private AgentStorageGateway.Response zoneReplicas(HttpExchange exchange, String[] parts, String resource) {
        String method = exchange.getRequestMethod();
        if (parts.length == 3) {
            return switch (method) {
                case "GET" -> forward(exchange, resource, null);
                case "POST" -> forward(exchange, resource, jsonBody(exchange));
                default -> throw methodNotAllowed(exchange, "GET, POST");
            };
        }
        requirePathLength(parts, 4);
        String path = resource + "/" + requireId(parts[3]);
        return switch (method) {
            case "PUT" -> forward(exchange, path, jsonBody(exchange));
            case "DELETE" -> forward(exchange, path, null);
            default -> throw methodNotAllowed(exchange, "PUT, DELETE");
        };
    }

    private static void requirePathLength(String[] parts, int length) {
        if (parts.length != length) {
            throw RouteError.notFound();
        }
    }

    private AgentStorageGateway.Response forward(HttpExchange exchange, String path, byte[] body) {
        // Keep the exact stored spelling; URI.toASCIIString() normalizes Unicode to NFC.
        String controlPath = Arrays.stream(path.split("/", -1))
                .map(segment -> URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20"))
                .collect(Collectors.joining("/"));
        String query = exchange.getRequestURI().getRawQuery();
        return gateway.execute(exchange.getRequestMethod(), query == null ? controlPath : controlPath + "?" + query, body);
    }

    private byte[] jsonBody(HttpExchange exchange) {
        byte[] body = readBody(exchange);
        JsonNode node = readJson(body, JsonNode.class);
        if (node.isNull()) {
            throw new RouteError(400, "缺少 JSON 请求体");
        }
        if (!node.isObject()) {
            throw new RouteError(400, "请求体格式错误");
        }
        return body;
    }

    private static byte[] readBody(HttpExchange exchange) {
        try {
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                throw new RouteError(413, "请求体过大");
            }
            return body;
        } catch (IOException e) {
            throw new RouteError(400, "请求体格式错误");
        }
    }

    private <T> T readJson(byte[] body, Class<T> type) {
        try {
            T value = json.readerFor(type).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
            if (value != null) {
                return value;
            }
        } catch (IOException e) {
            // The parser can include submitted credentials in its diagnostic.
            throw new RouteError(400, "请求体格式错误");
        }
        throw new RouteError(400, "缺少 JSON 请求体");
    }

    static void requireMethod(HttpExchange exchange, String method) {
        if (!method.equals(exchange.getRequestMethod())) {
            throw methodNotAllowed(exchange, method);
        }
    }

    static RouteError methodNotAllowed(HttpExchange exchange, String allowed) {
        exchange.getResponseHeaders().set("Allow", allowed);
        return new RouteError(405, "Method Not Allowed");
    }

    private static String requireId(String id) {
        if (id.isBlank() || id.equals(".") || id.equals("..") || id.indexOf('\\') >= 0
                || id.codePoints().anyMatch(Character::isISOControl)) {
            throw RouteError.notFound();
        }
        return id;
    }

    static final class RouteError extends RuntimeException {
        final int status;

        RouteError(int status, String message) {
            super(message);
            this.status = status;
        }

        static RouteError notFound() {
            return new RouteError(404, "Not Found");
        }
    }

    private record ToggleRequest(Boolean enabled) {
    }

    private record ZoneCreateRequest(String datasourceId, String name, String physicalName, String description,
                                     Boolean readOnly) {
    }

    private record ControlZoneCreateRequest(String datasourceId, String displayName, String physicalName,
                                            String description, boolean readOnly) {
    }
}
