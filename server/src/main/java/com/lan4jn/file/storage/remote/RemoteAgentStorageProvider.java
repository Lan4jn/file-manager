package com.lan4jn.file.storage.remote;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.lan4jn.file.agent.ScopedTransferTicket;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.StorageRequestException;
import com.lan4jn.file.storage.TrashCapableProvider;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import com.lan4jn.file.storage.TrashSummary;
import com.lan4jn.file.storage.routing.StorageDatasourceConfig;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSink;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Proxy;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** Streams storage data over the Agent's independent, authenticated data plane. */
public final class RemoteAgentStorageProvider implements TrashCapableProvider, AutoCloseable {
    private static final String TYPE = "remote-agent";
    private static final String DATA_PATH = "agent/data/v1";
    private static final String BINARY = "application/octet-stream";
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=UTF-8");
    private static final RequestBody EMPTY_BODY = RequestBody.create(new byte[0], null);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final ObjectReader ZONES = JSON.readerFor(new TypeReference<List<StorageBucketInfo>>() {});
    private static final ObjectReader OBJECTS = JSON.readerFor(new TypeReference<List<StorageObjectSummary>>() {});
    private static final ObjectReader PARTS = JSON.readerFor(new TypeReference<List<StorageMultipartPart>>() {});
    private static final ObjectReader TRASH = JSON.readerFor(new TypeReference<List<TrashEntry>>() {});
    private static final ObjectReader GC_CANDIDATES = JSON.readerFor(new TypeReference<List<String>>() {});

    private final HttpUrl base;
    private final HttpUrl publicBase;
    private final String dataToken;
    private final boolean readOnly;
    private final OkHttpClient http;
    private final OkHttpClient readHttp;

    public RemoteAgentStorageProvider(StorageDatasourceConfig.RemoteAgent config, boolean readOnly) {
        HttpUrl endpoint = RemoteAgentUrl.parse(config.endpoint(), false);
        this.base = endpoint.newBuilder().addPathSegments(DATA_PATH).build();
        this.publicBase = config.publicUrl() == null || config.publicUrl().isBlank() ? null
                : RemoteAgentUrl.parse(config.publicUrl(), true).newBuilder().addPathSegments(DATA_PATH).build();
        this.dataToken = config.dataToken();
        if (dataToken == null || dataToken.isEmpty() || dataToken.chars().anyMatch(c -> c < '!' || c > '~')) {
            throw new IllegalArgumentException("远程 Agent 数据令牌必须为非空可打印 ASCII 字符");
        }
        this.readOnly = readOnly;
        var client = new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(config.connectTimeoutMs(), TimeUnit.MILLISECONDS)
                .writeTimeout(config.writeTimeoutMs(), TimeUnit.MILLISECONDS)
                .readTimeout(config.readTimeoutMs(), TimeUnit.MILLISECONDS);
        if ("localhost".equals(endpoint.host())) {
            // Never send the token to a custom DNS/hosts mapping for localhost.
            client.dns(host -> "localhost".equals(host)
                    ? List.of(InetAddress.getByAddress(new byte[]{127, 0, 0, 1})) : Dns.SYSTEM.lookup(host));
        }
        if (endpoint.isHttps()) {
            String fingerprint = config.certSha256();
            if (fingerprint == null || fingerprint.isBlank()) {
                throw new IllegalArgumentException("远程 Agent HTTPS 必须配置证书 SHA-256 指纹");
            }
            configurePinnedTls(client, fingerprint);
        }
        http = client.build();
        // Share the TLS policy and connection pool; only queries may recover from a stale socket.
        readHttp = http.newBuilder().retryOnConnectionFailure(true).build();
    }

    @Override
    public String providerType() {
        return TYPE;
    }

    @Override
    public List<StorageBucketInfo> listBuckets() {
        return json(req("GET", url("zones"), null), ZONES);
    }

    @Override
    public boolean bucketExists(String bucket) {
        try (Response response = send(req("HEAD", zone(bucket).build(), null))) {
            if (response.code() == 404) {
                return false;
            }
            check(response);
            return true;
        }
    }

    @Override
    public void createBucket(String bucket) {
        write(req("POST", zone(bucket).build(), EMPTY_BODY));
    }

    @Override
    public void deleteBucket(String bucket) {
        write(req("DELETE", zone(bucket).build(), null));
    }

    @Override
    public void putObject(String bucket, String objectName, InputStream stream, long size, String contentType) {
        requireWritable();
        write(req("PUT", object(bucket, "object", objectName), streamBody(stream, size, contentType)));
    }

    @Override
    public InputStream getObject(String bucket, String objectName, Long offset, Long length) {
        long start = offset == null ? 0 : offset;
        if (start < 0 || (length != null && length < 0)) {
            throw invalidRange();
        }
        if (length != null && length == 0) {
            if (start > statObject(bucket, objectName).size()) {
                throw invalidRange();
            }
            return InputStream.nullInputStream();
        }
        Request.Builder request = req("GET", object(bucket, "object", objectName), null).newBuilder()
                .header("Accept-Encoding", "identity");
        boolean ranged = start != 0 || length != null;
        if (ranged) {
            long end = 0;
            if (length != null) {
                try {
                    end = Math.addExact(start, length - 1);
                } catch (ArithmeticException e) {
                    throw invalidRange();
                }
            }
            request.header("Range", "bytes=" + start + "-" + (length == null ? "" : end));
        }
        Response response = send(request.build());
        try {
            if (ranged && length == null && response.code() == 416
                    && ("bytes */" + start).equals(response.header("Content-Range"))) {
                response.close();
                return InputStream.nullInputStream();
            }
            check(response);
            ResponseBody body = requireBody(response);
            if (ranged && (response.code() != 206
                    || !response.header("Content-Range", "").startsWith("bytes " + start + "-")
                    || (length != null && body.contentLength() != length))) {
                throw new StorageException("远程 Agent 返回的对象范围与请求不符");
            }
            // ResponseBody.byteStream() owns the network stream; closing it releases the response.
            return body.byteStream();
        } catch (RuntimeException e) {
            response.close();
            throw e;
        }
    }

    @Override
    public StorageObjectStat statObject(String bucket, String objectName) {
        return json(req("GET", object(bucket, "stat", objectName), null), JSON.readerFor(StorageObjectStat.class));
    }

    @Override
    public boolean objectExists(String bucket, String objectName) {
        try {
            statObject(bucket, objectName);
            return true;
        } catch (StorageObjectNotFoundException e) {
            return false;
        }
    }

    @Override
    public List<StorageObjectSummary> listObjects(String bucket, String prefix, boolean recursive) {
        HttpUrl target = zone(bucket).addPathSegment("objects")
                .addQueryParameter("prefix", prefix == null ? "" : prefix)
                .addQueryParameter("recursive", Boolean.toString(recursive)).build();
        return json(req("GET", target, null), OBJECTS);
    }

    @Override
    public void copyObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        namespace("copy", sourceBucket, sourceObjectName, destBucket, destObjectName);
    }

    @Override
    public void deleteObject(String bucket, String objectName) {
        write(req("DELETE", object(bucket, "object", objectName), null));
    }

    @Override
    public boolean isDirectory(String bucket, String objectName) {
        // RawFs gives ordinary files a fallback media type and leaves it null only for directories.
        return statObject(bucket, objectName).contentType() == null;
    }

    @Override
    public void deleteDirectoryIfUnchanged(String bucket, String prefix, List<StorageObjectSummary> expected) {
        write(zonePost(bucket, "delete-directory-if-unchanged", new DirectoryCheck(prefix, expected)));
    }

    @Override
    public boolean supportsAtomicNamespaceOps() {
        return !readOnly;
    }

    @Override
    public boolean supportsTrash() {
        return !readOnly;
    }

    @Override
    public boolean supportsPresignedUrl() {
        return publicBase != null;
    }

    @Override
    public void renameObject(String bucket, String sourceObjectName, String targetObjectName) {
        write(zonePost(bucket, "rename", new Rename(sourceObjectName, targetObjectName)));
    }

    @Override
    public void moveObject(String sourceBucket, String sourceObjectName, String destBucket, String destObjectName) {
        namespace("move", sourceBucket, sourceObjectName, destBucket, destObjectName);
    }

    @Override
    public String getPresignedDownloadUrl(String bucket, String objectName, String fileName, int expirySeconds) {
        return ticket("download", "GET", bucket, objectName, expirySeconds, fileName, null);
    }

    @Override
    public String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds) {
        requireWritable();
        return ticket("upload", "PUT", bucket, objectName, expirySeconds, null, null);
    }

    @Override
    public String getPresignedUploadUrl(String bucket, String objectName, int expirySeconds, long maxSize) {
        requireWritable();
        return ticket("upload", "PUT", bucket, objectName, expirySeconds, null, maxSize);
    }

    @Override
    public String createMultipartUpload(String bucket, String objectName, String contentType, long totalSize,
                                        long partSize) {
        requireWritable();
        Request request = req("POST", multipart(bucket).addPathSegment("init").build(),
                jsonBody(new MultipartInit(objectName, contentType, totalSize, partSize)));
        return resultText(request, "uploadId");
    }

    @Override
    public String uploadPart(String bucket, String objectName, String uploadId, int partNumber, InputStream bodyStream,
                             long contentLength) {
        requireWritable();
        HttpUrl target = upload(bucket, uploadId).addPathSegment("parts").addPathSegment(Integer.toString(partNumber))
                .addQueryParameter("key", objectName).build();
        return resultText(req("PUT", target, streamBody(bodyStream, contentLength, BINARY)), "etag");
    }

    @Override
    public List<StorageMultipartPart> listParts(String bucket, String objectName, String uploadId) {
        HttpUrl target = upload(bucket, uploadId).addPathSegment("parts").addQueryParameter("key", objectName).build();
        return json(req("GET", target, null), PARTS);
    }

    @Override
    public String completeMultipartUpload(String bucket, String objectName, String uploadId,
                                          List<StorageMultipartPart> parts) {
        requireWritable();
        HttpUrl target = upload(bucket, uploadId).addPathSegment("complete").build();
        return resultText(req("POST", target, jsonBody(new MultipartComplete(objectName, parts))), "etag");
    }

    @Override
    public void abortMultipartUpload(String bucket, String objectName, String uploadId) {
        write(req("DELETE", upload(bucket, uploadId).addQueryParameter("key", objectName).build(), null));
    }

    @Override
    public int trashRetentionDays() {
        return trashStats(null).retentionDays();
    }

    @Override
    public TrashSummary summarizeTrash(String zoneName) {
        TrashStats stats = trashStats(zoneName);
        return new TrashSummary(stats.entries(), stats.bytes(), stats.storedSize());
    }

    private TrashStats trashStats(String zoneName) {
        return json(trash("stats", new ZoneSelection(zoneName)), JSON.readerFor(TrashStats.class));
    }

    @Override
    public List<TrashEntry> listTrash(String zoneName) {
        return json(trash("list", new ZoneSelection(zoneName)), TRASH);
    }

    @Override
    public TrashRestoreResult restoreTrash(String trashId, TrashRestoreStrategy strategy, String actor) {
        requireWritable();
        return json(trash("restore", new TrashRestore(trashId, strategy, actor)), JSON.readerFor(TrashRestoreResult.class));
    }

    @Override
    public boolean purgeTrash(String trashId) {
        requireWritable();
        JsonNode result;
        try {
            result = json(trash("purge", Map.of("trashId", trashId)), JSON.readerFor(JsonNode.class));
        } catch (StorageObjectNotFoundException e) {
            return false;
        }
        if (!result.path("purged").isBoolean()) {
            throw new StorageException("远程 Agent 响应缺少布尔字段: purged");
        }
        return result.path("purged").booleanValue();
    }

    @Override
    public long emptyTrash(String zoneName) {
        requireWritable();
        JsonNode result = json(trash("empty", new ZoneSelection(zoneName)), JSON.readerFor(JsonNode.class));
        if (!result.path("count").isIntegralNumber()) {
            throw new StorageException("远程 Agent 响应缺少整数字段: count");
        }
        return result.path("count").longValue();
    }

    @Override
    public void collectGarbage(Instant now, Predicate<String> activeUpload) {
        requireWritable();
        Objects.requireNonNull(now);
        Objects.requireNonNull(activeUpload);
        // Only IDs seen and evaluated here may be deleted; uploads becoming candidates between the
        // two calls are protected by the Agent. A failed predicate likewise sends no cleanup request.
        List<String> candidates = json(req("POST", url("trash", "gc", "candidates"), jsonBody(Map.of("now", now))),
                GC_CANDIDATES);
        List<String> active = candidates.stream().filter(activeUpload).toList();
        write(trash("gc", new GarbageCollection(now, candidates, active)));
    }

    @Override
    public StorageHealth healthCheck() {
        try {
            StorageHealth health = json(req("GET", url("health"), null), JSON.readerFor(StorageHealth.class));
            return new StorageHealth(TYPE, health.healthy(), health.encryptionEnabled(), health.message(),
                    health.usableSpaceBytes(), health.totalSpaceBytes(), health.stagingFileCount(),
                    health.stagingTotalBytes());
        } catch (StorageException e) {
            return new StorageHealth(TYPE, false, false, e.getMessage(), null, null);
        }
    }

    @Override
    public void close() {
        // Runtime snapshots can be replaced while a caller still owns a response body.
        http.connectionPool().evictAll();
    }

    private void namespace(String action, String sourceBucket, String sourceKey, String targetZone, String targetKey) {
        write(zonePost(sourceBucket, action, new Namespace(sourceKey, targetZone, targetKey)));
    }

    private Request zonePost(String bucket, String action, Object body) {
        return req("POST", zone(bucket).addPathSegment(action).build(), jsonBody(body));
    }

    private Request trash(String action, Object body) {
        return req("POST", url("trash", action), jsonBody(body));
    }

    private String ticket(String route, String action, String zone, String key, int expiry, String fileName, Long maxSize) {
        if (publicBase == null) {
            throw new UnsupportedOperationException("远程 Agent 未配置公开地址，请使用主服务代理传输");
        }
        int ceiling = ScopedTransferTicket.MAX_EXPIRY_SECONDS;
        if (expiry < 1 || expiry > ceiling) {
            throw new IllegalArgumentException("无效的传输票据有效期");
        }
        int effectiveExpiry = Math.min(expiry, ceiling - 5); // Allow a small clock skew near the Agent's ceiling.
        String value = ScopedTransferTicket.issue(dataToken, action, zone, key, effectiveExpiry, fileName, maxSize);
        return publicBase.newBuilder().addPathSegment("direct").addPathSegment(route)
                .addQueryParameter("ticket", value).build().toString();
    }

    private HttpUrl url(String... segments) {
        HttpUrl.Builder builder = base.newBuilder();
        for (String segment : segments) {
            builder.addPathSegment(segment);
        }
        return builder.build();
    }

    private HttpUrl.Builder zone(String bucket) {
        return base.newBuilder().addPathSegment("zones").addPathSegment(pathSegment(bucket));
    }

    private HttpUrl object(String bucket, String route, String objectName) {
        return zone(bucket).addPathSegment(route).addQueryParameter("key", Objects.requireNonNull(objectName)).build();
    }

    private HttpUrl.Builder multipart(String bucket) {
        return zone(bucket).addPathSegment("multipart");
    }

    private HttpUrl.Builder upload(String bucket, String uploadId) {
        return multipart(bucket).addPathSegment(pathSegment(uploadId));
    }

    private static String pathSegment(String value) {
        if (value == null || value.isBlank() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException("无效的远程存储区或上传标识");
        }
        return value;
    }

    private Request req(String method, HttpUrl target, RequestBody body) {
        return new Request.Builder().url(target).header("Authorization", "Bearer " + dataToken)
                .method(method, body).build();
    }

    private Response send(Request request) {
        try {
            OkHttpClient client = switch (request.method()) {
                case "GET", "HEAD" -> readHttp;
                default -> http;
            };
            return client.newCall(request).execute();
        } catch (IOException e) {
            throw new StorageException("远程 Agent 请求失败（网络或 TLS 错误）", e);
        }
    }

    private void write(Request request) {
        requireWritable();
        try (Response response = send(request)) {
            check(response);
        }
    }

    private <T> T json(Request request, ObjectReader reader) {
        try (Response response = send(request)) {
            check(response);
            T result = reader.readValue(requireBody(response).byteStream());
            if (result == null) {
                throw new StorageException("远程 Agent 返回了空响应");
            }
            return result;
        } catch (IOException e) {
            throw new StorageException("无法读取远程 Agent 的 JSON 响应", e);
        }
    }

    private String resultText(Request request, String field) {
        JsonNode response = json(request, JSON.readerFor(JsonNode.class));
        String value = response.path(field).textValue();
        if (value == null || value.isBlank()) {
            throw new StorageException("远程 Agent 响应缺少字段: " + field);
        }
        return value;
    }

    private static ResponseBody requireBody(Response response) {
        ResponseBody body = response.body();
        if (body == null) {
            throw new StorageException("远程 Agent 返回了空响应");
        }
        return body;
    }

    private static void check(Response response) {
        if (response.isSuccessful()) {
            return;
        }
        if (response.code() == 404) {
            String code = "";
            try (ResponseBody body = response.peekBody(8192)) {
                JsonNode error = JSON.readTree(body.byteStream());
                code = error == null ? "" : error.path("code").asText();
            } catch (IOException ignored) {
                // A missing route or malformed error is not a missing object or upload.
            }
            if ("multipart-not-found".equals(code)) {
                throw new StorageMultipartUploadNotFoundException("远程 Agent 中不存在该分片上传");
            }
            if ("not-found".equals(code)) {
                throw new StorageObjectNotFoundException("远程 Agent 中不存在该对象");
            }
        }
        if (response.code() == 416) {
            throw invalidRange();
        }
        String message = "远程 Agent 请求未成功（HTTP " + response.code() + "）";
        if (response.code() >= 400 && response.code() < 500 && response.code() != 408 && response.code() != 429) {
            throw new StorageRequestException(message);
        }
        throw new StorageException(message);
    }

    private void requireWritable() {
        if (readOnly) {
            throw new StorageException("远程 Agent 存储配置为只读");
        }
    }

    private static StorageException invalidRange() {
        return new StorageRequestException("无效的对象字节范围");
    }

    private static RequestBody jsonBody(Object value) {
        try {
            return RequestBody.create(JSON.writeValueAsBytes(value), JSON_TYPE);
        } catch (IOException e) {
            throw new StorageException("无法编码远程 Agent 请求", e);
        }
    }

    private static RequestBody streamBody(InputStream input, long size, String contentType) {
        if (input == null || size < 0) {
            throw new StorageException("无效的对象数据流或大小");
        }
        MediaType mediaType = MediaType.get(contentType == null || contentType.isBlank() ? BINARY : contentType);
        if (size == 0) {
            // A server may commit a zero-length object before the HTTP client attempts to write its body.
            try {
                requireEndOfStream(input);
            } catch (IOException e) {
                throw new StorageException("无法读取远程 Agent 上传流", e);
            }
        }
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return mediaType;
            }

            @Override
            public long contentLength() {
                return size;
            }

            @Override
            public boolean isOneShot() {
                return true;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                byte[] buffer = new byte[8192];
                long remaining = size;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count <= 0) {
                        throw new IOException("上传数据短于声明大小");
                    }
                    remaining -= count;
                    if (remaining == 0) {
                        requireEndOfStream(input);
                    }
                    sink.write(buffer, 0, count);
                }
            }
        };
    }

    private static void requireEndOfStream(InputStream input) throws IOException {
        if (input.read() != -1) {
            throw new IOException("上传数据超过声明大小");
        }
    }

    private static void configurePinnedTls(OkHttpClient.Builder client, String fingerprint) {
        byte[] pin = HexFormat.of().parseHex(fingerprint.replace(":", ""));
        if (pin.length != 32) {
            throw new IllegalArgumentException("远程 Agent 证书 SHA-256 指纹长度不正确");
        }
        var trust = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("不接受客户端证书");
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("远程 Agent 未提供服务器证书");
                }
                X509Certificate leaf = chain[0];
                leaf.checkValidity();
                byte[] actual;
                try {
                    actual = MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded());
                } catch (NoSuchAlgorithmException e) {
                    throw new CertificateException("无法计算远程 Agent 证书指纹", e);
                }
                if (!MessageDigest.isEqual(pin, actual)) {
                    throw new CertificateException("远程 Agent 证书指纹不匹配");
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, new X509TrustManager[]{trust}, null);
            // OkHttp's default hostname verification remains enabled independently of pinning.
            client.sslSocketFactory(tls.getSocketFactory(), trust);
        } catch (GeneralSecurityException e) {
            throw new StorageException("无法初始化远程 Agent TLS 客户端", e);
        }
    }

    private record DirectoryCheck(String prefix, List<StorageObjectSummary> expected) {}

    private record Namespace(String sourceKey, String destZone, String destKey) {}

    private record Rename(String sourceKey, String targetKey) {}

    private record MultipartInit(String key, String contentType, long totalSize, long partSize) {}

    private record MultipartComplete(String key, List<StorageMultipartPart> parts) {}

    private record ZoneSelection(String zoneName) {}

    private record TrashRestore(String trashId, TrashRestoreStrategy strategy, String actor) {}

    private record TrashStats(long entries, long bytes, long storedSize, int retentionDays) {}

    private record GarbageCollection(Instant now, List<String> candidateUploadIds, List<String> activeUploadIds) {}
}
