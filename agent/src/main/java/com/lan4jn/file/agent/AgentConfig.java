package com.lan4jn.file.agent;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Loads only the settings needed by the standalone Agent, without loading the Server configuration. */
final class AgentConfig {
    private static final Set<String> KEYS = Set.of(
            "agent.bind", "agent.port", "agent.token", "agent.token-file", "agent.control-token-file",
            "agent.ssl.enabled", "agent.ssl.key-store", "agent.ssl.key-store-password", "agent.ssl.key-store-type",
            "agent.ssl.key-alias", "agent.data.enabled", "agent.data.root-dir", "agent.data.read-only",
            "agent.data.min-free-space-bytes", "agent.data.trash-retention-days", "agent.data.token",
            "agent.data.token-file", "agent.data.cors-allowed-origins", "server.ssl.key-store",
            "server.ssl.key-store-password", "server.ssl.key-store-type", "server.ssl.key-alias",
            "storage.control.token-file");
    private static final Pattern PROFILE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::([^{}]*))?}");

    private final Map<String, Object> yamlValues = new HashMap<>();
    private final Map<String, String> overrides = new HashMap<>();
    private final Path directory;
    private final Map<String, String> env;

    private AgentConfig(Path directory, Map<String, String> env) {
        this.directory = directory.toAbsolutePath().normalize();
        this.env = env;
    }

    static AgentProperties load(Path directory, Map<String, String> env, String... args) throws IOException {
        AgentConfig config = new AgentConfig(directory, env);
        Path external = config.directory.resolve("config");
        config.readYaml(external.resolve("application.yml"));
        String profile = env.get("ENV_FILE");
        if (profile != null && !profile.isEmpty()) {
            if (!PROFILE.matcher(profile).matches()) {
                throw invalid("ENV_FILE");
            }
            config.readYaml(external.resolve("application-" + profile + ".yml"));
        }
        config.readYaml(external.resolve("agent.yml"));
        config.applyOverrides(args);
        return config.bind();
    }

    private void applyOverrides(String[] args) {
        for (String key : KEYS) {
            String name = key.toUpperCase(Locale.ROOT).replace('.', '_');
            String value = env.getOrDefault(name.replace('-', '_'), env.get(name.replace("-", "")));
            if (value != null) {
                overrides.put(key, value);
            }
        }
        putNonEmptyOverride("agent.token", env.get("FILE_MANAGER_AGENT_TOKEN"));
        putNonEmptyOverride("agent.data.token", env.get("FILE_MANAGER_AGENT_DATA_TOKEN"));
        // Unlike tokens, a deliberately empty key store password is a valid override.
        String keyStorePassword = env.get("FILE_MANAGER_AGENT_KEYSTORE_PASSWORD");
        if (keyStorePassword != null) {
            overrides.put("agent.ssl.key-store-password", keyStorePassword);
        }
        for (String arg : args) {
            int equals = arg.indexOf('=');
            if (arg.startsWith("--") && equals > 2) {
                String key = arg.substring(2, equals);
                if (KEYS.contains(key)) {
                    overrides.put(key, arg.substring(equals + 1));
                }
            }
        }
    }

    private void putNonEmptyOverride(String key, String value) {
        if (value != null && !value.isEmpty()) {
            overrides.put(key, value);
        }
    }

    private void readYaml(Path file) throws IOException {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(32);
        options.setCodePointLimit(256 * 1024);
        Map<String, Object> layer = new HashMap<>();
        try (var reader = Files.newBufferedReader(file)) {
            Object root = new Yaml(new SafeConstructor(options)).load(reader);
            if (root != null) {
                readMapping(root, "", layer);
            }
        } catch (NoSuchFileException absent) {
            return;
        } catch (YAMLException | IllegalArgumentException malformed) {
            // SnakeYAML diagnostics can quote input lines containing credentials.
            throw new IOException("Agent 配置文件无效：" + file.getFileName());
        }
        yamlValues.putAll(layer);
    }

    private static void readMapping(Object value, String prefix, Map<String, Object> layer) {
        if (!(value instanceof Map<?, ?> map)) {
            throw invalid(prefix);
        }
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String name) || entry.getValue() == null) {
                continue;
            }
            String key = prefix + name;
            if (KEYS.contains(key)) {
                if (layer.putIfAbsent(key, entry.getValue()) != null) {
                    throw invalid(key);
                }
            } else if (KEYS.stream().anyMatch(known -> known.startsWith(key + "."))) {
                readMapping(entry.getValue(), key + ".", layer);
            }
        }
    }

    private AgentProperties bind() {
        var properties = new AgentProperties();
        properties.setBind(text("agent.bind", properties.getBind()));
        properties.setPort(integer("agent.port", properties.getPort()));
        properties.setToken(text("agent.token", null));
        properties.setTokenFile(path("agent.token-file", properties.getTokenFile()));
        String controlKey = preferred("agent.control-token-file", "storage.control.token-file");
        properties.setControlTokenFile(path(controlKey, properties.getControlTokenFile()));

        var ssl = properties.getSsl();
        ssl.setEnabled(bool("agent.ssl.enabled", ssl.isEnabled()));
        if (ssl.isEnabled()) {
            bindKeyStore(ssl);
        }

        var data = properties.getData();
        data.setEnabled(bool("agent.data.enabled", data.isEnabled()));
        String root = text("agent.data.root-dir", null);
        if (root != null) {
            // Do not silently accept a relative data root; validate() enforces the existing absolute-path rule.
            data.setRootDir(parsePath("agent.data.root-dir", root));
        }
        data.setReadOnly(bool("agent.data.read-only", data.isReadOnly()));
        data.setMinFreeSpaceBytes(number("agent.data.min-free-space-bytes", data.getMinFreeSpaceBytes()));
        data.setTrashRetentionDays(integer("agent.data.trash-retention-days", data.getTrashRetentionDays()));
        data.setToken(text("agent.data.token", null));
        data.setTokenFile(path("agent.data.token-file", data.getTokenFile()));
        data.setCorsAllowedOrigins(origins("agent.data.cors-allowed-origins"));
        properties.validate();
        return properties;
    }

    private void bindKeyStore(AgentProperties.Ssl ssl) {
        String keystoreKey = preferred("agent.ssl.key-store", "server.ssl.key-store");
        try {
            ssl.setKeyStore(AgentTls.resolveLocation(text(keystoreKey, ssl.getKeyStore()), directory));
        } catch (IllegalArgumentException malformed) {
            throw invalid(keystoreKey);
        }
        ssl.setKeyStorePassword(text(preferred("agent.ssl.key-store-password", "server.ssl.key-store-password"),
                ssl.getKeyStorePassword()));
        ssl.setKeyStoreType(text(preferred("agent.ssl.key-store-type", "server.ssl.key-store-type"), ssl.getKeyStoreType()));
        if (defined("agent.ssl.key-alias")) {
            ssl.setKeyAlias(text("agent.ssl.key-alias", null));
        } else if (!defined("agent.ssl.key-store")) {
            ssl.setKeyAlias(text("server.ssl.key-alias", null));
        }
    }

    private List<String> origins(String key) {
        if (!overrides.containsKey(key) && yamlValues.get(key) instanceof List<?> list) {
            return list.stream().map(item -> expand(key, scalar(key, item), env)).toList();
        }
        String value = text(key, "");
        return value.isBlank() ? List.of() : Arrays.stream(value.split(",", -1)).map(String::strip).toList();
    }

    private String preferred(String primary, String fallback) {
        return defined(primary) ? primary : fallback;
    }

    private boolean defined(String key) {
        return overrides.containsKey(key) || yamlValues.containsKey(key);
    }

    private String text(String key, String fallback) {
        // Only expand YAML values actually used. Environment and CLI values are literal.
        String override = overrides.get(key);
        if (override != null) {
            return override;
        }
        Object value = yamlValues.get(key);
        return value == null ? fallback : expand(key, scalar(key, value), env);
    }

    private boolean bool(String key, boolean fallback) {
        String value = text(key, Boolean.toString(fallback));
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "on", "yes", "1" -> true;
            case "false", "off", "no", "0" -> false;
            default -> throw invalid(key);
        };
    }

    private long number(String key, long fallback) {
        try {
            return Long.parseLong(text(key, Long.toString(fallback)));
        } catch (NumberFormatException e) {
            throw invalid(key);
        }
    }

    private int integer(String key, int fallback) {
        long value = number(key, fallback);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw invalid(key);
        }
        return (int) value;
    }

    private Path path(String key, Path fallback) {
        return directory.resolve(parsePath(key, text(key, fallback.toString()))).normalize();
    }

    private static Path parsePath(String key, String value) {
        try {
            return Path.of(value);
        } catch (IllegalArgumentException e) {
            throw invalid(key);
        }
    }

    private static String scalar(String key, Object value) {
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        throw invalid(key);
    }

    private static String expand(String key, String value, Map<String, String> env) {
        var matcher = PLACEHOLDER.matcher(value);
        var expanded = new StringBuilder();
        int previous = 0;
        while (matcher.find()) {
            String literal = value.substring(previous, matcher.start());
            String replacement = env.getOrDefault(matcher.group(1), matcher.group(2));
            if (replacement == null || literal.contains("${")) {
                throw invalid(key);
            }
            expanded.append(literal).append(replacement);
            previous = matcher.end();
        }
        String rest = value.substring(previous);
        if (rest.contains("${")) {
            throw invalid(key);
        }
        return expanded.append(rest).toString();
    }

    private static IllegalArgumentException invalid(String key) {
        return new IllegalArgumentException("Agent 配置项格式无效：" + key);
    }
}
