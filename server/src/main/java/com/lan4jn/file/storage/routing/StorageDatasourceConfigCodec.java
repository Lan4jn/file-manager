package com.lan4jn.file.storage.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import com.lan4jn.file.storage.remote.RemoteAgentUrl;
import okhttp3.HttpUrl;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** 数据源 JSON 的白名单校验，以及存储、运行、展示三个边界的凭据转换。 */
@Component
public final class StorageDatasourceConfigCodec {
    private static final String ROOT = "rootDir";
    private static final String MIN_FREE = "minFreeSpaceBytes";
    private static final String TRASH_DAYS = "trashRetentionDays";
    private static final String CHUNK_SIZE = "chunkSizeBytes";
    private static final String ENCRYPTION = "encryptionEnabled";
    private static final String ACTIVE_KEY = "activeKeyId";
    private static final String MASTER_KEY = "masterKey";
    private static final String MASTER_KEY_FILE = "masterKeyFile";
    private static final String KEYS = "keyRing";
    private static final String ENDPOINT = "endpoint";
    private static final String PUBLIC_URL = "publicUrl";
    private static final String CERT_SHA256 = "certSha256";
    private static final String DATA_TOKEN = "dataToken";
    private static final String ACCESS_KEY = "accessKey";
    private static final String SECRET_KEY = "secretKey";
    private static final String CONNECT = "connectTimeoutMs";
    private static final String WRITE = "writeTimeoutMs";
    private static final String READ = "readTimeoutMs";
    private static final String LEGACY_SPRING = "_legacySpring";
    private static final String LEGACY_IMPORT_PENDING = "_legacyImportPending";
    private static final long DEFAULT_MIN_FREE = 536_870_912L;
    private static final int DEFAULT_TRASH_DAYS = 7;
    private static final int DEFAULT_CHUNK_SIZE = 1_048_576;
    private static final Set<String> ADMIN_FIELDS = Set.of(ROOT, MIN_FREE, TRASH_DAYS, CHUNK_SIZE,
            ENCRYPTION, ACTIVE_KEY, MASTER_KEY, MASTER_KEY_FILE, KEYS, ENDPOINT, PUBLIC_URL, ACCESS_KEY, SECRET_KEY,
            CONNECT, WRITE, READ, CERT_SHA256, DATA_TOKEN);
    private static final Set<String> DISPLAY_FIELDS = Set.of(ROOT, MIN_FREE, TRASH_DAYS, CHUNK_SIZE, ENCRYPTION,
            ACTIVE_KEY, ENDPOINT, PUBLIC_URL, CONNECT, WRITE, READ, CERT_SHA256);
    private static final String MASK = "******";

    private final ObjectMapper mapper;
    private final StorageSecretProtector secrets;

    public StorageDatasourceConfigCodec(ObjectMapper mapper, StorageSecretProtector secrets) {
        this.mapper = mapper;
        this.secrets = secrets;
    }

    public String protectForStorage(StorageDatasourceType type, String json) {
        ObjectNode source = parseObject(json);
        ObjectNode result = normalize(type, source, secrets::protectForStorage);
        if (source.path(LEGACY_SPRING).isBoolean() && source.path(LEGACY_SPRING).asBoolean()) {
            result.put(LEGACY_SPRING, true);
        }
        return result.toString();
    }

    /** Merges a trusted stored config with user-editable keys only, without resolving external references. */
    public String prepareAdminConfig(StorageDatasourceType type, String previous, Map<String, Object> changes,
                                     boolean persist) {
        ObjectNode source = previous == null ? mapper.createObjectNode() : parseObject(previous);
        Map<String, Object> input = changes == null ? Map.of() : changes;
        JsonNode suppliedMaster = mapper.valueToTree(input.get(MASTER_KEY));
        JsonNode suppliedFile = mapper.valueToTree(input.get(MASTER_KEY_FILE));
        if (!unspecifiedSecret(suppliedMaster) && !unspecifiedSecret(suppliedFile)) {
            throw new StorageException("主密钥和主密钥文件不能同时填写");
        }
        if (!unspecifiedSecret(suppliedMaster)) {
            source.remove(MASTER_KEY_FILE);
        }
        if (!unspecifiedSecret(suppliedFile)) {
            source.remove(MASTER_KEY);
        }
        input.forEach((name, value) -> {
            String field = "keys".equals(name) ? KEYS : name;
            if (field == null || !ADMIN_FIELDS.contains(field) || ("keys".equals(name) && input.containsKey(KEYS))) {
                return;
            }
            JsonNode node = mapper.valueToTree(value);
            if (ACCESS_KEY.equals(field) || SECRET_KEY.equals(field) || MASTER_KEY.equals(field)
                    || MASTER_KEY_FILE.equals(field) || DATA_TOKEN.equals(field)) {
                if (unspecifiedSecret(node)) {
                    return;
                }
            } else if (KEYS.equals(field) && node instanceof ObjectNode suppliedKeys) {
                JsonNode previousKeys = source.has(KEYS) ? source.get(KEYS) : source.get("keys");
                ObjectNode merged = previousKeys instanceof ObjectNode object ? object.deepCopy()
                        : mapper.createObjectNode();
                suppliedKeys.fields().forEachRemaining(entry -> {
                    if (!unspecifiedSecret(entry.getValue())) {
                        merged.set(entry.getKey(), entry.getValue());
                    }
                });
                source.set(KEYS, merged);
                return;
            } else if (node.isNull()) {
                return;
            }
            source.set(field, node);
        });
        if (type == StorageDatasourceType.FS || type == StorageDatasourceType.LOCAL_ENCRYPTED) {
            text(source, ROOT, null);
        }
        if (type == StorageDatasourceType.REMOTE_AGENT) {
            JsonNode suppliedToken = mapper.valueToTree(input.get(DATA_TOKEN));
            if (previous != null && input.get(ENDPOINT) != null
                    && !HttpUrl.get(remoteUrl(source, ENDPOINT, true)).equals(HttpUrl.get(remoteEndpoint(previous)))
                    && unspecifiedSecret(suppliedToken)) {
                throw new StorageException("更改远程 Agent 端点时必须重新填写 dataToken");
            }
            if (suppliedToken.isTextual() && suppliedToken.asText().startsWith("enc:")) {
                throw new StorageException("dataToken 必须重新填写为令牌或 env:/file: 引用，不能提交存储密文");
            }
        }
        ObjectNode normalized = normalize(type, source, persist ? secrets::protectForStorage : UnaryOperator.identity());
        if (type == StorageDatasourceType.MINIO && previous != null && input.containsKey(ENDPOINT)
                && (unspecifiedSecret(mapper.valueToTree(input.get(ACCESS_KEY)))
                    || unspecifiedSecret(mapper.valueToTree(input.get(SECRET_KEY))))
                && !HttpUrl.get(normalized.path(ENDPOINT).asText()).equals(HttpUrl.get(minioEndpoint(previous)))) {
            throw new StorageException("更改 MinIO 端点时必须重新填写访问凭据");
        }
        if (type == StorageDatasourceType.LOCAL_ENCRYPTED && normalized.path(ENCRYPTION).asBoolean()
                && !hasMasterKey(normalized)) {
            throw new StorageException("启用本地加密时必须配置主密钥或密钥环");
        }
        for (String marker : new String[]{LEGACY_SPRING, LEGACY_IMPORT_PENDING}) {
            if (source.path(marker).asBoolean(false)) {
                normalized.put(marker, true);
            }
        }
        String json = normalized.toString();
        if (persist && json.length() > 4000) {
            throw new StorageException("数据源配置超过长度限制");
        }
        return json;
    }

    /** Explicit allowlist; never resolves, serializes or returns stored credential values. */
    public Map<String, Object> adminView(StorageDatasourceType type, String storedJson) {
        ObjectNode config = parseObject(maskForDisplay(type, storedJson));
        Map<String, Object> view = new LinkedHashMap<>();
        config.fields().forEachRemaining(field -> {
            if (DISPLAY_FIELDS.contains(field.getKey())) {
                view.put(field.getKey(), mapper.convertValue(field.getValue(), Object.class));
            }
        });
        if (type == StorageDatasourceType.MINIO) {
            view.put("accessKeyDisplay", MASK);
            view.put("secretKeyDisplay", MASK);
            view.put("secretKeyConfigured", true);
        } else if (type == StorageDatasourceType.REMOTE_AGENT) {
            view.put("dataTokenDisplay", MASK);
            view.put("dataTokenConfigured", true);
        } else if (type == StorageDatasourceType.LOCAL_ENCRYPTED) {
            view.put("masterKeyConfigured", hasMasterKey(config));
            if (hasMasterKey(config)) {
                view.put("masterKeyDisplay", MASK);
            }
            if (config.hasNonNull(MASTER_KEY_FILE)) {
                view.put(MASTER_KEY_FILE, config.get(MASTER_KEY_FILE).asText());
            }
        }
        return Map.copyOf(view);
    }

    public boolean preservesLocalKeys(String previous, String next) {
        Map<String, String> former = localStoredKeys(previous);
        Map<String, String> updated = localStoredKeys(next);
        try {
            return former.entrySet().stream().allMatch(entry -> {
                String current = updated.get(entry.getKey());
                return current != null && (current.equals(entry.getValue())
                        || secrets.resolve(current).equals(secrets.resolve(entry.getValue())));
            });
        } catch (StorageException e) {
            return false;
        }
    }

    private Map<String, String> localStoredKeys(String json) {
        ObjectNode config = normalize(StorageDatasourceType.LOCAL_ENCRYPTED, parseObject(json), UnaryOperator.identity());
        Map<String, String> result = new LinkedHashMap<>();
        config.path(KEYS).fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue().asText()));
        String master = config.path(MASTER_KEY).asText(config.path(MASTER_KEY_FILE).asText(null));
        if (master != null) {
            result.putIfAbsent(config.path(ACTIVE_KEY).asText(), master);
        }
        return result;
    }

    private static boolean hasMasterKey(ObjectNode config) {
        return config.hasNonNull(MASTER_KEY) || config.hasNonNull(MASTER_KEY_FILE) || !config.path(KEYS).isEmpty();
    }

    private static boolean unspecifiedSecret(JsonNode value) {
        return value.isNull() || value.isTextual()
                && (value.asText().isBlank() || value.asText().strip().matches("[*•●]+"));
    }

    public StorageDatasourceConfig resolve(StorageDatasourceType type, String storedJson) {
        return settings(type, normalize(type, parseObject(storedJson), secrets::resolve));
    }

    StorageDatasourceConfig resolveForProbe(StorageDatasourceType type, String json) {
        return settings(type, normalize(type, parseObject(json), value -> {
            if (value.startsWith("env:") || value.startsWith("file:") || value.startsWith("enc:")) {
                return secrets.resolve(value);
            }
            return value;
        }));
    }

    public String maskForDisplay(StorageDatasourceType type, String storedJson) {
        UnaryOperator<String> masking = type == StorageDatasourceType.REMOTE_AGENT
                ? ignored -> MASK : StorageSecretProtector::maskForDisplay;
        return normalize(type, parseObject(storedJson), masking).toString();
    }

    /** 不读取任何凭据或外部引用，可用于尚未初始化或已禁用的数据源。 */
    public StorageDatasourceConfig.LocalDiagnostics localDiagnostics(String storedJson) {
        ObjectNode json = parseObject(storedJson);
        return new StorageDatasourceConfig.LocalDiagnostics(bool(json, ENCRYPTION, true), text(json, ACTIVE_KEY, "v1"),
                number(json, MIN_FREE, DEFAULT_MIN_FREE, Long.MAX_VALUE));
    }

    public String minioPublicUrl(String storedJson) {
        return url(parseObject(storedJson), PUBLIC_URL, false);
    }

    String minioEndpoint(String storedJson) {
        return url(parseObject(storedJson), ENDPOINT, true);
    }

    String remoteEndpoint(String storedJson) {
        return remoteUrl(parseObject(storedJson), ENDPOINT, true);
    }

    String legacyConfig(StorageDatasourceType type, ObjectNode json) {
        return normalize(type, json, secrets::protectForStorage).put(LEGACY_SPRING, true).toString();
    }

    public boolean usesLegacyMetadataScope(StorageDatasourceEntity source) {
        return DynamicStorageRegistry.DEFAULT_DATASOURCE_ID.equals(source.getId())
                && StorageDatasourceType.LOCAL_ENCRYPTED.name().equals(source.getType())
                && isLegacySpring(source.getConfigJson());
    }

    boolean isLegacySpring(String storedJson) {
        JsonNode marker = parseObject(storedJson).path(LEGACY_SPRING);
        return marker.isBoolean() && marker.asBoolean();
    }

    boolean legacyImportPending(String storedJson) {
        JsonNode marker = parseObject(storedJson).path(LEGACY_IMPORT_PENDING);
        return marker.isBoolean() && marker.asBoolean();
    }

    String markLegacyImportPending(String storedJson, boolean pending) {
        ObjectNode config = parseObject(storedJson);
        if (pending) {
            config.put(LEGACY_IMPORT_PENDING, true);
        } else {
            config.remove(LEGACY_IMPORT_PENDING);
        }
        return config.toString();
    }

    boolean isFailedLegacyConfig(String storedJson) {
        try {
            JsonNode marker = parseObject(storedJson).path("_bootstrapFailed");
            return marker.isBoolean() && marker.asBoolean();
        } catch (StorageException e) {
            return false;
        }
    }

    Path root(StorageDatasourceType type, String storedJson) {
        String fallback = type == StorageDatasourceType.LOCAL_ENCRYPTED ? "./data/storage" : null;
        return root(text(parseObject(storedJson), ROOT, fallback));
    }

    ObjectMapper mapper() {
        return mapper;
    }

    private ObjectNode normalize(StorageDatasourceType type, ObjectNode json, UnaryOperator<String> secret) {
        ObjectNode result = mapper.createObjectNode();
        if (type == StorageDatasourceType.MINIO) {
            return result.put(ENDPOINT, url(json, ENDPOINT, true))
                    .put(PUBLIC_URL, url(json, PUBLIC_URL, false))
                    .put(ACCESS_KEY, secret.apply(text(json, ACCESS_KEY, null)))
                    .put(SECRET_KEY, secret.apply(text(json, SECRET_KEY, null)))
                    .put(CONNECT, number(json, CONNECT, 30_000, Integer.MAX_VALUE))
                    .put(WRITE, number(json, WRITE, 300_000, Integer.MAX_VALUE))
                    .put(READ, number(json, READ, 300_000, Integer.MAX_VALUE));
        }
        if (type == StorageDatasourceType.REMOTE_AGENT) {
            String endpoint = remoteUrl(json, ENDPOINT, true);
            String pin = "";
            if (HttpUrl.get(endpoint).isHttps()) {
                pin = text(json, CERT_SHA256, "").strip().toUpperCase(Locale.ROOT);
                if (!pin.matches("(?:[0-9A-F]{2}:){31}[0-9A-F]{2}")) {
                    throw invalid(CERT_SHA256);
                }
            }
            return result.put(ENDPOINT, endpoint).put(CERT_SHA256, pin)
                    .put(PUBLIC_URL, remoteUrl(json, PUBLIC_URL, false))
                    .put(DATA_TOKEN, secret.apply(text(json, DATA_TOKEN, null)))
                    .put(CONNECT, number(json, CONNECT, 10_000, Integer.MAX_VALUE))
                    .put(WRITE, number(json, WRITE, 300_000, Integer.MAX_VALUE))
                    .put(READ, number(json, READ, 300_000, Integer.MAX_VALUE));
        }
        String rootDir = text(json, ROOT, type == StorageDatasourceType.LOCAL_ENCRYPTED ? "./data/storage" : null);
        root(rootDir);
        result.put(ROOT, rootDir).put(MIN_FREE, number(json, MIN_FREE, DEFAULT_MIN_FREE, Long.MAX_VALUE))
                .put(TRASH_DAYS, number(json, TRASH_DAYS, DEFAULT_TRASH_DAYS, Integer.MAX_VALUE));
        if (type == StorageDatasourceType.FS) {
            return result;
        }
        long chunkSize = number(json, CHUNK_SIZE, DEFAULT_CHUNK_SIZE, StorageProperties.Local.MAX_CHUNK_SIZE_BYTES);
        if (chunkSize < StorageProperties.Local.MIN_CHUNK_SIZE_BYTES) {
            throw invalid(CHUNK_SIZE);
        }
        result.put(CHUNK_SIZE, chunkSize).put(ENCRYPTION, bool(json, ENCRYPTION, true));
        String activeKey = text(json, ACTIVE_KEY, "v1");
        requireKeyId(activeKey);
        result.put(ACTIVE_KEY, activeKey);
        if (json.hasNonNull(MASTER_KEY)) {
            result.put(MASTER_KEY, secret.apply(text(json, MASTER_KEY, null)));
        }
        if (json.hasNonNull(MASTER_KEY_FILE)) {
            String file = text(json, MASTER_KEY_FILE, null);
            result.put(MASTER_KEY_FILE, secret.apply(file.startsWith("file:") ? file : "file:" + file));
        }
        JsonNode keys = json.has(KEYS) ? json.get(KEYS) : json.get("keys");
        if (keys != null && !keys.isNull()) {
            if (!keys.isObject()) {
                throw invalid(KEYS);
            }
            ObjectNode protectedKeys = result.putObject(KEYS);
            keys.fields().forEachRemaining(entry -> {
                requireKeyId(entry.getKey());
                protectedKeys.put(entry.getKey(), secret.apply(text((ObjectNode) keys, entry.getKey(), null, KEYS)));
            });
        }
        return result;
    }

    private static StorageDatasourceConfig settings(StorageDatasourceType type, ObjectNode config) {
        if (type == StorageDatasourceType.MINIO) {
            return new StorageDatasourceConfig.Minio(config.path(ENDPOINT).asText(), config.path(ACCESS_KEY).asText(),
                    config.path(SECRET_KEY).asText(), config.path(PUBLIC_URL).asText(),
                    config.path(CONNECT).asLong(), config.path(WRITE).asLong(), config.path(READ).asLong());
        }
        if (type == StorageDatasourceType.FS) {
            return new StorageDatasourceConfig.Fs(root(config.path(ROOT).asText()), config.path(MIN_FREE).asLong(),
                    config.path(TRASH_DAYS).asInt());
        }
        if (type == StorageDatasourceType.REMOTE_AGENT) {
            return new StorageDatasourceConfig.RemoteAgent(config.path(ENDPOINT).asText(),
                    config.path(CERT_SHA256).asText(), config.path(DATA_TOKEN).asText(),
                    config.path(PUBLIC_URL).asText(), config.path(CONNECT).asLong(),
                    config.path(WRITE).asLong(), config.path(READ).asLong());
        }
        StorageProperties.Local properties = new StorageProperties.Local();
        properties.setRootDir(config.path(ROOT).asText());
        properties.setMinFreeSpaceBytes(config.path(MIN_FREE).asLong());
        properties.setTrashRetentionDays(config.path(TRASH_DAYS).asInt());
        properties.setChunkSizeBytes(config.path(CHUNK_SIZE).asInt());
        var encryption = properties.getEncryption();
        encryption.setEnabled(config.path(ENCRYPTION).asBoolean());
        encryption.setActiveKeyId(config.path(ACTIVE_KEY).asText());
        encryption.setMasterKey(config.path(MASTER_KEY).asText(config.path(MASTER_KEY_FILE).asText(null)));
        Map<String, String> keys = new LinkedHashMap<>();
        config.path(KEYS).fields().forEachRemaining(entry -> keys.put(entry.getKey(), entry.getValue().asText()));
        encryption.setKeyRing(keys);
        return new StorageDatasourceConfig.LocalEncrypted(properties);
    }

    private ObjectNode parseObject(String json) {
        if (json != null) {
            try {
                JsonNode value = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
                if (value instanceof ObjectNode object) {
                    return object;
                }
            } catch (JsonProcessingException ignored) {
                // Jackson 的异常可能含原始凭据，不保留。
            }
        }
        throw new StorageException("存储数据源配置必须为有效的 JSON 对象");
    }

    private static Path root(String rootDir) {
        try {
            return Path.of(rootDir).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw invalid(ROOT);
        }
    }

    private static String url(ObjectNode json, String field, boolean required) {
        String value = text(json, field, required ? null : "").trim();
        if (!value.isEmpty()) {
            try {
                URI uri = URI.create(value);
                if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                        || uri.getRawFragment() != null || uri.getPort() > 65_535
                        || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                        || (required && !uri.getRawPath().isEmpty() && !uri.getRawPath().equals("/"))) {
                    throw invalid(field);
                }
            } catch (IllegalArgumentException e) {
                throw invalid(field);
            }
        }
        return value;
    }

    private static String remoteUrl(ObjectNode json, String field, boolean originOnly) {
        String value = text(json, field, originOnly ? null : "").trim();
        if (!value.isEmpty()) {
            try {
                RemoteAgentUrl.parse(value, !originOnly);
            } catch (IllegalArgumentException e) {
                throw invalid(field);
            }
        }
        return value;
    }

    private static String text(ObjectNode json, String field, String fallback) {
        return text(json, field, fallback, field);
    }

    private static String text(ObjectNode json, String field, String fallback, String errorField) {
        JsonNode node = json.get(field);
        if (node == null || node.isNull()) {
            if (fallback != null) {
                return fallback;
            }
        } else if (node.isTextual()) {
            if (!node.asText().isBlank()) {
                return node.asText();
            }
            if ("".equals(fallback)) {
                return fallback;
            }
        }
        throw invalid(errorField);
    }

    private static long number(ObjectNode json, String field, long fallback, long max) {
        JsonNode node = json.get(field);
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < 0 || node.asLong() > max) {
            throw invalid(field);
        }
        return node.asLong();
    }

    private static boolean bool(ObjectNode json, String field, boolean fallback) {
        JsonNode node = json.get(field);
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (!node.isBoolean()) {
            throw invalid(field);
        }
        return node.asBoolean();
    }

    private static void requireKeyId(String value) {
        if (value.isBlank() || value.length() > 64 || !value.equals(value.trim())) {
            throw invalid(KEYS);
        }
    }

    private static StorageException invalid(String field) {
        return new StorageException("存储数据源配置字段无效：" + field);
    }
}
