package com.lan4jn.file.agent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.fs.RawFsStorageProvider;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.EOFException;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Independent, authenticated transport for the Agent's own RawFs root. */
final class AgentDataPlaneHandler implements HttpHandler {
    private static final String PREFIX = "/agent/data/v1/";
    private static final String BINARY = "application/octet-stream";
    private static final int MAX_JSON_BYTES = 8 * 1024 * 1024;
    private static final Pattern UNSAFE_SEGMENT = Pattern.compile("%2f|%5c", Pattern.CASE_INSENSITIVE);
    private static final Pattern RANGE = Pattern.compile("bytes=([0-9]*)-([0-9]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DECIMAL = Pattern.compile("[0-9]+");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private final RawFsStorageProvider storage;
    private final boolean readOnly;
    private final long minFreeSpaceBytes;
    private final Map<String, Long> uploadReservations = new HashMap<>();
    private final String dataToken;
    private final byte[] tokenHash;
    private final ObjectMapper json;
    private final Set<String> corsOrigins;
    private final StorageAgentServer.FailureLimiter bearerLimiter = new StorageAgentServer.FailureLimiter();

    AgentDataPlaneHandler(AgentProperties.Data properties, String dataToken, ObjectMapper json) {
        this.dataToken = dataToken;
        this.tokenHash = digest(dataToken);
        this.json = json.copy().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.corsOrigins = Set.copyOf(properties.getCorsAllowedOrigins());
        this.readOnly = properties.isReadOnly();
        this.minFreeSpaceBytes = properties.getMinFreeSpaceBytes();
        storage = new RawFsStorageProvider(properties.getRootDir(), readOnly, minFreeSpaceBytes,
                properties.getTrashRetentionDays());
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            String raw = exchange.getRequestURI().getRawPath();
            if (!raw.startsWith(PREFIX) || UNSAFE_SEGMENT.matcher(raw).find()) {
                throw notFound();
            }
            String[] path = raw.substring(PREFIX.length()).split("/", -1);
            if ("direct".equals(path[0])) {
                if (path.length != 2 || !("download".equals(path[1]) || "upload".equals(path[1]))) {
                    throw notFound();
                }
                direct(exchange, path[1]);
            } else {
                authenticate(exchange);
                dispatch(exchange, path);
            }
        } catch (Problem e) {
            error(exchange, e.status, e.code, e.getMessage());
        } catch (StorageMultipartUploadNotFoundException e) {
            error(exchange, 404, "multipart-not-found", "Multipart upload not found");
        } catch (StorageObjectNotFoundException e) {
            error(exchange, 404, "not-found", "Resource not found");
        } catch (IllegalArgumentException e) {
            error(exchange, 400, "bad-request", "Invalid request parameters");
        } catch (StorageException e) {
            error(exchange, 409, "storage-conflict", "Storage operation rejected");
        } catch (IOException | RuntimeException e) {
            if (exchange.getResponseCode() >= 0) {
                return; // A transfer may disconnect after headers; never append an error body to binary data.
            }
            error(exchange, 500, "internal-error", "Data plane operation failed");
        }
    }

    private void authenticate(HttpExchange exchange) {
        List<String> headers = exchange.getRequestHeaders().get("Authorization");
        String value = headers != null && headers.size() == 1 ? headers.get(0) : "";
        boolean valid = value.regionMatches(true, 0, "Bearer ", 0, 7)
                && !exchange.getRequestHeaders().containsKey("X-Agent-Token")
                && MessageDigest.isEqual(tokenHash, digest(value.substring(7)));
        String remoteIp = exchange.getRemoteAddress().getAddress().getHostAddress();
        switch (bearerLimiter.check(remoteIp, valid)) {
            case 429 -> {
                exchange.getResponseHeaders().set("Retry-After", Long.toString(StorageAgentServer.FailureLimiter.BACKOFF.toSeconds()));
                throw new Problem(429, "rate-limited", "Too many authentication failures");
            }
            case 401 -> {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"storage-agent-data\"");
                throw new Problem(401, "unauthorized", "Data bearer token required");
            }
            default -> { }
        }
    }

    private void dispatch(HttpExchange exchange, String[] path) throws IOException {
        switch (path[0]) {
            case "health" -> {
                if (path.length != 1) {
                    throw notFound();
                }
                method(exchange, "GET");
                query(exchange);
                StorageHealth health = storage.healthCheck();
                String message = health.healthy() ? "OK" : health.usableSpaceBytes() != null
                        && health.usableSpaceBytes() < minFreeSpaceBytes ? "Storage below minimum free space" : "Storage unavailable";
                sendJson(exchange, 200, new StorageHealth(health.providerType(), health.healthy(), health.encryptionEnabled(), message,
                        health.usableSpaceBytes(), health.totalSpaceBytes(), health.stagingFileCount(), health.stagingTotalBytes()));
            }
            case "zones" -> zones(exchange, path);
            case "trash" -> trash(exchange, path);
            default -> throw notFound();
        }
    }

    private void zones(HttpExchange exchange, String[] path) throws IOException {
        if (path.length == 1) {
            method(exchange, "GET");
            query(exchange);
            sendJson(exchange, 200, storage.listBuckets());
            return;
        }
        String zone = URLDecoder.decode(path[1].replace("+", "%2B"), StandardCharsets.UTF_8);
        if (zone.isBlank() || zone.startsWith(".")) {
            throw notFound();
        }
        if (path.length == 2) {
            method(exchange, "HEAD", "POST", "DELETE");
            query(exchange);
            switch (exchange.getRequestMethod()) {
                case "HEAD" -> {
                    if (!storage.bucketExists(zone)) {
                        throw notFound();
                    }
                    noBody(exchange, 200);
                }
                case "POST" -> {
                    writable();
                    storage.createBucket(zone);
                    noBody(exchange, 204);
                }
                case "DELETE" -> {
                    writable();
                    storage.deleteBucket(zone);
                    noBody(exchange, 204);
                }
                default -> throw new AssertionError();
            }
            return;
        }
        if ("multipart".equals(path[2])) {
            multipart(exchange, zone, path);
            return;
        }
        if (path.length != 3) {
            throw notFound();
        }
        switch (path[2]) {
            case "objects" -> {
                method(exchange, "GET");
                var params = query(exchange, "prefix", "recursive");
                String recursion = params.getOrDefault("recursive", "false");
                if (!"true".equals(recursion) && !"false".equals(recursion)) {
                    throw badRequest();
                }
                sendJson(exchange, 200, storage.listObjects(zone, params.get("prefix"), Boolean.parseBoolean(recursion)));
            }
            case "stat" -> {
                method(exchange, "GET");
                sendJson(exchange, 200, storage.statObject(zone, required(query(exchange, "key").get("key"))));
            }
            case "object" -> object(exchange, zone);
            case "copy", "rename", "move" -> namespace(exchange, zone, path[2]);
            case "delete-directory-if-unchanged" -> {
                method(exchange, "POST");
                query(exchange);
                writable();
                var input = readJson(exchange, DeleteDirectory.class);
                storage.deleteDirectoryIfUnchanged(zone, required(input.prefix()), required(input.expected()));
                noBody(exchange, 204);
            }
            default -> throw notFound();
        }
    }

    private void object(HttpExchange exchange, String zone) throws IOException {
        method(exchange, "PUT", "GET", "DELETE");
        String key = required(query(exchange, "key").get("key"));
        switch (exchange.getRequestMethod()) {
            case "GET" -> download(exchange, zone, key, false, null);
            case "PUT" -> upload(exchange, zone, key);
            case "DELETE" -> {
                writable();
                storage.deleteExistingObject(zone, key);
                noBody(exchange, 204);
            }
            default -> throw new AssertionError();
        }
    }

    private void namespace(HttpExchange exchange, String zone, String operation) throws IOException {
        method(exchange, "POST");
        query(exchange);
        writable();
        if ("rename".equals(operation)) {
            var input = readJson(exchange, RenameRequest.class);
            storage.renameObject(zone, required(input.sourceKey()), required(input.targetKey()));
        } else {
            var input = readJson(exchange, TransferRequest.class);
            String source = required(input.sourceKey());
            String destZone = required(input.destZone());
            String destKey = required(input.destKey());
            if ("copy".equals(operation)) {
                storage.copyObject(zone, source, destZone, destKey);
            } else {
                storage.moveObject(zone, source, destZone, destKey);
            }
        }
        noBody(exchange, 204);
    }

    private void multipart(HttpExchange exchange, String zone, String[] path) throws IOException {
        if (path.length == 4 && "init".equals(path[3])) {
            method(exchange, "POST");
            query(exchange);
            writable();
            var input = readJson(exchange, MultipartInit.class);
            String id = storage.createMultipartUpload(zone, required(input.key()), input.contentType(),
                    requiredPositive(input.totalSize()), requiredPositive(input.partSize()));
            sendJson(exchange, 200, Map.of("uploadId", id));
            return;
        }
        if (path.length < 4 || path[3].isEmpty()) {
            throw notFound();
        }
        if (path.length == 4) {
            method(exchange, "DELETE");
            writable();
            storage.abortMultipartUpload(zone, required(query(exchange, "key").get("key")), uploadId(path[3]));
            noBody(exchange, 204);
        } else if (path.length == 5 && "complete".equals(path[4])) {
            method(exchange, "POST");
            query(exchange);
            writable();
            var input = readJson(exchange, MultipartComplete.class);
            String etag = storage.completeMultipartUpload(zone, required(input.key()), uploadId(path[3]), required(input.parts()));
            sendJson(exchange, 200, Map.of("etag", etag));
        } else if (path.length == 5 && "parts".equals(path[4])) {
            method(exchange, "GET");
            sendJson(exchange, 200, storage.listParts(zone, required(query(exchange, "key").get("key")), uploadId(path[3])));
        } else if (path.length == 6 && "parts".equals(path[4]) && DECIMAL.matcher(path[5]).matches()) {
            method(exchange, "PUT");
            writable();
            String key = required(query(exchange, "key").get("key"));
            int partNumber = Integer.parseInt(path[5]);
            String etag = storage.uploadPart(zone, key, uploadId(path[3]), partNumber,
                    exchange.getRequestBody(), contentLength(exchange));
            sendJson(exchange, 200, Map.of("partNumber", partNumber, "etag", etag));
        } else {
            throw notFound();
        }
    }

    private static String uploadId(String value) {
        if (!UUID.matcher(value).matches()) {
            throw new Problem(404, "multipart-not-found", "Multipart upload not found");
        }
        return value;
    }

    private void trash(HttpExchange exchange, String[] path) throws IOException {
        if (path.length == 3 && "gc".equals(path[1]) && "candidates".equals(path[2])) {
            method(exchange, "POST");
            query(exchange);
            writable();
            sendJson(exchange, 200, storage.garbageUploadCandidates(required(readJson(exchange, GarbageCandidates.class).now())));
            return;
        }
        if (path.length != 2 || !Set.of("list", "stats", "restore", "purge", "empty", "gc").contains(path[1])) {
            throw notFound();
        }
        method(exchange, "POST");
        query(exchange);
        if (!"list".equals(path[1]) && !"stats".equals(path[1])) {
            writable();
        }
        switch (path[1]) {
            case "list" -> sendJson(exchange, 200, storage.listTrash(readJson(exchange, TrashZone.class).zoneName()));
            case "stats" -> {
                List<TrashEntry> entries = storage.listTrash(readJson(exchange, TrashZone.class).zoneName());
                sendJson(exchange, 200, Map.of("entries", entries.size(), "bytes", entries.stream().mapToLong(TrashEntry::size).sum(),
                        "storedSize", entries.stream().mapToLong(TrashEntry::storedSize).sum(), "retentionDays", storage.trashRetentionDays()));
            }
            case "restore" -> {
                var input = readJson(exchange, TrashRestore.class);
                sendJson(exchange, 200, storage.restoreTrash(required(input.trashId()), input.strategy(), input.actor()));
            }
            case "purge" -> {
                if (!storage.purgeTrash(required(readJson(exchange, TrashId.class).trashId()))) {
                    throw notFound();
                }
                sendJson(exchange, 200, Map.of("purged", true));
            }
            case "empty" -> sendJson(exchange, 200, Map.of("count",
                    storage.emptyTrash(required(readJson(exchange, TrashZone.class).zoneName()))));
            case "gc" -> {
                var input = readJson(exchange, GarbageCollect.class);
                Set<String> candidates = input.candidateUploadIds() == null ? Set.of() : input.candidateUploadIds();
                Set<String> active = input.activeUploadIds() == null ? Set.of() : input.activeUploadIds();
                storage.collectGarbage(required(input.now()), id -> !candidates.contains(id) || active.contains(id));
                noBody(exchange, 204);
            }
            default -> throw new AssertionError();
        }
    }

    private void direct(HttpExchange exchange, String action) throws IOException {
        boolean downloading = "download".equals(action);
        String expectedMethod = downloading ? "GET" : "PUT";
        var response = exchange.getResponseHeaders();
        var origins = exchange.getRequestHeaders().get("Origin");
        String origin = origins != null && origins.size() == 1 ? origins.get(0) : null;
        boolean allowedOrigin = origin != null && corsOrigins.contains(origin);
        response.add("Vary", "Origin");
        if ("OPTIONS".equals(exchange.getRequestMethod())) {
            response.add("Vary", "Access-Control-Request-Method, Access-Control-Request-Headers");
            String requestedMethod = singleHeader(exchange, "Access-Control-Request-Method");
            String requestedHeaders = singleHeader(exchange, "Access-Control-Request-Headers");
            Set<String> allowedHeaders = downloading ? Set.of("range") : Set.of("content-type");
            if (!allowedOrigin || !expectedMethod.equals(requestedMethod) || (requestedHeaders != null
                    && Arrays.stream(requestedHeaders.split(",", -1)).map(String::trim)
                    .map(header -> header.toLowerCase(Locale.ROOT)).anyMatch(header -> !allowedHeaders.contains(header)))) {
                throw new Problem(403, "cors-denied", "Cross-origin request not allowed");
            }
            response.set("Access-Control-Allow-Origin", origin);
            response.set("Access-Control-Allow-Methods", expectedMethod);
            response.set("Access-Control-Allow-Headers", downloading ? "Range" : "Content-Type");
            noBody(exchange, 204);
            return;
        }
        if (allowedOrigin) {
            response.set("Access-Control-Allow-Origin", origin);
            response.set("Access-Control-Expose-Headers", "Accept-Ranges, Content-Range, Content-Disposition, ETag");
        }
        method(exchange, expectedMethod, "OPTIONS");
        String ticket = query(exchange, "ticket").get("ticket");
        ScopedTransferTicket.Payload payload;
        try {
            payload = ScopedTransferTicket.verify(dataToken, ticket, expectedMethod);
        } catch (IllegalArgumentException e) {
            throw new Problem(401, "invalid-ticket", "A valid transfer ticket is required");
        }
        if (downloading) {
            download(exchange, payload.zone(), payload.key(), true, payload.fileName());
        } else {
            writable();
            long size = contentLength(exchange);
            if (payload.maxSize() != null && size > payload.maxSize()) {
                throw new Problem(413, "too-large", "Request exceeds the upload limit");
            }
            reserveUpload(payload);
            String digest = null;
            try {
                digest = storage.putNewObjectWithDigest(payload.zone(), payload.key(), exchange.getRequestBody(), size);
            } finally {
                if (digest == null) {
                    releaseUpload(payload.nonce());
                }
            }
            sendUploadResult(exchange, payload.key(), size, digest);
        }
    }

    // A reservation remains until expiry after publication, even if the response disconnects.
    private synchronized void reserveUpload(ScopedTransferTicket.Payload ticket) {
        long now = Instant.now().getEpochSecond();
        if (ticket.exp() <= now) {
            throw new Problem(401, "invalid-ticket", "A valid transfer ticket is required");
        }
        uploadReservations.values().removeIf(exp -> exp <= now);
        if (uploadReservations.containsKey(ticket.nonce())) {
            throw new Problem(409, "ticket-used", "Upload ticket already in use or consumed");
        }
        if (uploadReservations.size() >= 16_384) {
            throw new Problem(503, "ticket-capacity", "Upload ticket capacity reached");
        }
        uploadReservations.put(ticket.nonce(), ticket.exp());
    }

    private synchronized void releaseUpload(String nonce) {
        uploadReservations.remove(nonce);
    }

    private void upload(HttpExchange exchange, String zone, String key) throws IOException {
        writable();
        long size = contentLength(exchange);
        String digest = storage.putObjectWithDigest(zone, key, exchange.getRequestBody(), size);
        sendUploadResult(exchange, key, size, digest);
    }

    private void sendUploadResult(HttpExchange exchange, String key, long size, String digest) throws IOException {
        exchange.getResponseHeaders().set("ETag", '"' + digest + '"');
        sendJson(exchange, 200, Map.of("objectName", key, "size", size, "sha256", digest, "etag", digest));
    }

    private void download(HttpExchange exchange, String zone, String key, boolean direct, String fileName) throws IOException {
        try (var object = storage.openObject(zone, key)) {
            var stat = object.stat();
            if (direct && stat.contentType() == null) {
                throw notFound();
            }
            var headers = exchange.getResponseHeaders();
            headers.set("Accept-Ranges", "bytes");
            String requested = singleHeader(exchange, "Range");
            ByteRange range;
            if (requested == null) {
                range = new ByteRange(0, stat.size());
            } else {
                try {
                    range = parseRange(requested, stat.size());
                } catch (IllegalArgumentException e) {
                    headers.set("Content-Range", "bytes */" + stat.size());
                    throw new Problem(416, "range-not-satisfiable", "Byte range not satisfiable");
                }
                headers.set("Content-Range", "bytes " + range.start() + "-" + (range.start() + range.length() - 1)
                        + "/" + stat.size());
            }
            headers.set("Content-Type", direct || stat.contentType() == null ? BINARY : stat.contentType());
            if (direct) {
                String name = fileName == null ? key.substring(key.lastIndexOf('/') + 1) : fileName;
                headers.set("Content-Disposition", attachment(name));
            }
            headers.set("Content-Length", Long.toString(range.length()));
            object.body().skipNBytes(range.start());
            int status = requested == null ? 200 : 206;
            if (range.length() == 0) {
                noBody(exchange, status);
                return;
            }
            exchange.sendResponseHeaders(status, range.length());
            byte[] buffer = new byte[64 * 1024];
            long remaining = range.length();
            var output = exchange.getResponseBody();
            while (remaining > 0) {
                int count = object.body().read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (count < 0) {
                    throw new EOFException();
                }
                output.write(buffer, 0, count);
                remaining -= count;
            }
        }
    }

    private static String attachment(String name) {
        // Keep the existing MIME fallback and RFC 5987 parameter for Unicode filenames.
        var quoted = new StringBuilder("attachment; filename=\"=?UTF-8?Q?");
        var extended = new StringBuilder("?=\"; filename*=UTF-8''");
        HexFormat hex = HexFormat.of().withUpperCase();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) Byte.toUnsignedInt(b);
            if (c == ' ') {
                quoted.append('_');
            } else if (c >= '!' && c <= '~' && "=?_\"\\".indexOf(c) < 0) {
                quoted.append(c);
            } else {
                hex.toHexDigits(quoted.append('='), b);
            }
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || "!#$&+-.^_`|~".indexOf(c) >= 0) {
                extended.append(c);
            } else {
                hex.toHexDigits(extended.append('%'), b);
            }
        }
        return quoted.append(extended).toString();
    }

    private static ByteRange parseRange(String requested, long size) {
        var match = RANGE.matcher(requested);
        if (!match.matches() || size == 0) {
            throw new IllegalArgumentException();
        }
        if (match.group(1).isEmpty()) {
            long length = Math.min(size, Long.parseLong(match.group(2)));
            if (length == 0) {
                throw new IllegalArgumentException();
            }
            return new ByteRange(size - length, length);
        }
        long start = Long.parseLong(match.group(1));
        long end = match.group(2).isEmpty() ? size - 1 : Math.min(size - 1, Long.parseLong(match.group(2)));
        if (start > end) {
            throw new IllegalArgumentException();
        }
        return new ByteRange(start, end - start + 1);
    }

    private static long contentLength(HttpExchange exchange) {
        String length = singleHeader(exchange, "Content-Length");
        if (length == null || exchange.getRequestHeaders().containsKey("Transfer-Encoding")) {
            throw new Problem(411, "length-required", "A fixed Content-Length is required");
        }
        if (!DECIMAL.matcher(length).matches()) {
            throw badRequest();
        }
        return Long.parseLong(length);
    }

    private static String singleHeader(HttpExchange exchange, String name) {
        var values = exchange.getRequestHeaders().get(name);
        if (values == null) {
            return null;
        }
        if (values.size() != 1) {
            throw badRequest();
        }
        return values.get(0);
    }

    private static Map<String, String> query(HttpExchange exchange, String... allowed) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Set<String> names = Set.of(allowed);
        Map<String, String> params = new HashMap<>();
        for (String pair : raw.split("&", -1)) {
            int separator = pair.indexOf('=');
            if (separator < 1 || !names.contains(pair.substring(0, separator))) {
                throw badRequest();
            }
            if (params.putIfAbsent(pair.substring(0, separator),
                    URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8)) != null) {
                throw badRequest();
            }
        }
        return params;
    }

    private <T> T readJson(HttpExchange exchange, Class<T> type) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_JSON_BYTES + 1);
        if (body.length > MAX_JSON_BYTES) {
            throw new Problem(413, "too-large", "Request JSON is too large");
        }
        try {
            return required(json.readValue(body, type));
        } catch (IOException e) {
            throw badRequest();
        }
    }

    private static String required(String value) {
        if (value == null || value.isEmpty()) {
            throw badRequest();
        }
        return value;
    }

    private static <T> T required(T value) {
        if (value == null) {
            throw badRequest();
        }
        return value;
    }

    private static long requiredPositive(Long value) {
        if (value == null || value < 1) {
            throw badRequest();
        }
        return value;
    }

    private void writable() {
        if (readOnly) {
            throw new Problem(403, "read-only", "Storage is read-only");
        }
    }

    private static void method(HttpExchange exchange, String... allowed) {
        if (!List.of(allowed).contains(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", String.join(", ", allowed));
            throw new Problem(405, "method-not-allowed", "Method not allowed");
        }
    }

    private static void noBody(HttpExchange exchange, int status) throws IOException {
        var request = exchange.getRequestHeaders();
        String length = request.getFirst("Content-Length");
        if (!request.containsKey("Transfer-Encoding") && (length == null || "0".equals(length))) {
            // JDK 17 may finish a bodyless response without marking the empty request stream as EOF.
            exchange.getRequestBody().read();
        }
        exchange.sendResponseHeaders(status, -1);
    }

    private void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
            noBody(exchange, status);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private void error(HttpExchange exchange, int status, String code, String message) throws IOException {
        if (exchange.getResponseCode() < 0) {
            sendJson(exchange, status, Map.of("code", code, "error", message));
        }
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static Problem notFound() {
        return new Problem(404, "not-found", "Resource not found");
    }

    private static Problem badRequest() {
        return new Problem(400, "bad-request", "Invalid request parameters");
    }

    private static final class Problem extends RuntimeException {
        private final int status;
        private final String code;

        private Problem(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private record ByteRange(long start, long length) { }
    private record RenameRequest(String sourceKey, String targetKey) { }
    private record TransferRequest(String sourceKey, String destZone, String destKey) { }
    private record DeleteDirectory(String prefix, List<StorageObjectSummary> expected) { }
    private record MultipartInit(String key, String contentType, Long totalSize, Long partSize) { }
    private record MultipartComplete(String key, List<StorageMultipartPart> parts) { }
    private record TrashZone(String zoneName) { }
    private record TrashId(String trashId) { }
    private record TrashRestore(String trashId, TrashRestoreStrategy strategy, String actor) { }
    private record GarbageCandidates(Instant now) { }
    private record GarbageCollect(Instant now, Set<String> candidateUploadIds, Set<String> activeUploadIds) { }
}
