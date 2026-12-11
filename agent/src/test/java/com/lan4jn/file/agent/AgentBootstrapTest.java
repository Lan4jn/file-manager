package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.utils.PrivateFileSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentBootstrapTest {
    @TempDir
    Path directory;

    @Test
    void plaintextAcceptsExplicitLoopbackAndNonLoopbackBindings() {
        for (String bind : List.of("127.0.0.1", "::1", "localhost", "0.0.0.0", "127.0.0.2")) {
            assertEquals(bind, assertDoesNotThrow(() -> config("--agent.ssl.enabled=false", "--agent.bind=" + bind)).getBind());
        }
    }

    @Test
    void layersDefaultsBaseProfileAgentEnvironmentAndCliInThatOrder() throws IOException {
        assertEquals(19091, config().getPort());
        yaml("application.yml", "agent: {port: 20001, token: yaml-token-at-least-thirty-two-characters}\n");
        assertEquals(20001, config().getPort());
        yaml("application-test.yml", "agent.port: 20002\n");
        Map<String, String> profile = Map.of("ENV_FILE", "test");
        assertEquals(20002, AgentConfig.load(directory, profile).getPort());
        yaml("agent.yml", """
                agent:
                  port: 20003
                  data:
                    token: configured-data-token-with-at-least-32-characters
                    cors-allowed-origins: ["https://example.test", "http://localhost:1234"]
                """);
        assertEquals(20003, AgentConfig.load(directory, profile).getPort());
        Map<String, String> env = Map.of("ENV_FILE", "test", "AGENT_PORT", "20004",
                "FILE_MANAGER_AGENT_TOKEN", "environment-admin-token-with-at-least-32-characters",
                "FILE_MANAGER_AGENT_DATA_TOKEN", "environment-data-token-with-at-least-32-characters");
        assertEquals(20004, AgentConfig.load(directory, env).getPort());
        var props = AgentConfig.load(directory, env, "--mode=agent", "--agent.port=20005",
                "--agent.token=cli-token-at-least-thirty-two-characters",
                "--agent.data.enabled=true", "--agent.data.root-dir=" + directory.resolve("storage"));
        assertEquals(20005, props.getPort());
        assertEquals("cli-token-at-least-thirty-two-characters", AgentTokenFile.resolve(props));
        assertEquals("environment-data-token-with-at-least-32-characters", AgentTokenFile.resolveData(props));
        assertEquals("environment-admin-token-with-at-least-32-characters", AgentTokenFile.resolve(AgentConfig.load(directory, env)));
        assertEquals(List.of("https://example.test", "http://localhost:1234"), props.getData().getCorsAllowedOrigins());
        assertFalse(Files.exists(directory.resolve("data")));
    }

    @Test
    void fallsBackToServerCertificateSettingsButNotToServerTlsEnabledOrDedicatedAlias() throws IOException {
        yaml("application.yml", """
                server:
                  ssl:
                    enabled: false
                    key-store: file:./ssl/main.p12
                    key-store-password: ${KEY_PASSWORD:fixture-default}
                    key-store-type: JKS
                    key-alias: server-only
                storage.control.token-file: secrets/discovery.token
                spring.datasource.url: jdbc:sqlite:do-not-touch.db
                """);
        var defaults = config();
        assertTrue(defaults.getSsl().isEnabled());
        assertEquals(directory.resolve("ssl/main.p12"), Path.of(java.net.URI.create(defaults.getSsl().getKeyStore())));
        assertEquals("fixture-default", defaults.getSsl().getKeyStorePassword());
        assertEquals("JKS", defaults.getSsl().getKeyStoreType());
        assertEquals("server-only", defaults.getSsl().getKeyAlias());
        assertEquals(directory.resolve("secrets/discovery.token"), defaults.getControlTokenFile());
        var dedicated = AgentConfig.load(directory, Map.of("KEY_PASSWORD", "fixture-env"),
                "--agent.ssl.key-store=ssl/dedicated.p12", "--agent.control-token-file=agent/discovery.token");
        assertTrue(dedicated.getSsl().isEnabled());
        assertEquals(directory.resolve("ssl/dedicated.p12"), Path.of(java.net.URI.create(dedicated.getSsl().getKeyStore())));
        assertEquals("fixture-env", dedicated.getSsl().getKeyStorePassword());
        assertEquals("JKS", dedicated.getSsl().getKeyStoreType());
        assertEquals(null, dedicated.getSsl().getKeyAlias());
        assertEquals(directory.resolve("agent/discovery.token"), dedicated.getControlTokenFile());
        assertFalse(Files.exists(directory.resolve("do-not-touch.db")));
    }

    @Test
    void legacyKeystorePasswordEnvironmentVariableNeedsNoPlaceholderAndCliWins() throws Exception {
        generateKey(directory.resolve("fixture.p12"), "fixture");
        yaml("agent.yml", """
                agent.ssl:
                  key-store: file:./fixture.p12
                  key-store-password: deliberately-wrong-yaml-password
                """);
        String envName = "FILE_MANAGER_AGENT_KEYSTORE_PASSWORD";
        var fromEnvironment = AgentConfig.load(directory, Map.of(envName, "changeit"));
        String fingerprint = AgentTls.load(fromEnvironment).certSha256();
        assertTrue(fingerprint.matches("(?:[0-9A-F]{2}:){31}[0-9A-F]{2}"));
        var fromCli = AgentConfig.load(directory, Map.of(envName, "deliberately-wrong-env-password"),
                "--agent.ssl.key-store-password=changeit");
        assertEquals(fingerprint, AgentTls.load(fromCli).certSha256());
    }

    @Test
    void plaintextAgentStartsWithoutSharedServerTlsSecrets() throws Exception {
        yaml("application.yml", """
                server.ssl:
                  key-store-password: ${SERVER_TLS_PASSWORD}
                agent:
                  bind: 127.0.0.1
                  ssl.enabled: false
                """);
        var properties = config();
        assertFalse(properties.getSsl().isEnabled());
        assertEquals(null, AgentTls.load(properties));
    }

    @Test
    void explicitAgentTlsDoesNotRequireUnusedServerPlaceholders() throws IOException {
        yaml("application.yml", """
                server.ssl:
                  key-store: ${UNSET_SERVER_STORE}
                  key-store-password: ${UNSET_SERVER_PASSWORD}
                  key-store-type: ${UNSET_SERVER_TYPE}
                  key-alias: ${UNSET_SERVER_ALIAS}
                storage.control.token-file: ${UNSET_SERVER_DISCOVERY}
                """);
        var standalone = config("--agent.ssl.key-store=ssl/agent.p12", "--agent.ssl.key-store-password=only-agent-password",
                "--agent.ssl.key-store-type=PKCS12", "--agent.control-token-file=agent/discovery.token");
        assertEquals("only-agent-password", standalone.getSsl().getKeyStorePassword());
        assertEquals(null, standalone.getSsl().getKeyAlias());
        assertEquals(directory.resolve("agent/discovery.token"), standalone.getControlTokenFile());
    }

    @Test
    void configRejectsUnsafeYamlAndProfilePathTraversalWithoutLoggingValues() throws IOException {
        var traversal = assertThrows(IllegalArgumentException.class,
                () -> AgentConfig.load(directory, Map.of("ENV_FILE", "../unexpected")));
        assertTrue(traversal.getMessage().contains("ENV_FILE"));
        yaml("agent.yml", "agent.token: !!java.net.URL [fixture-must-not-be-reported]\n");
        var unsafe = assertThrows(IOException.class, () -> config());
        assertFalse(unsafe.toString().contains("fixture-must-not-be-reported"));
        assertEquals(null, unsafe.getCause());
        yaml("agent.yml", "agent.port: 10\nagent.port: 20\n");
        assertThrows(IOException.class, () -> config());
        yaml("agent.yml", "agent: [" + "[".repeat(45) + "0" + "]".repeat(45) + "]\n");
        assertThrows(IOException.class, () -> config());
    }

    @Test
    void persistsOneRandomTokenUsingOnlyOwnerPermissions() throws IOException {
        Path file = directory.resolve("agent.token");
        AgentProperties properties = config("--agent.token-file=" + file);
        String token = AgentTokenFile.resolve(properties);
        assertTrue(token.matches("[a-f0-9]{64}"));
        assertEquals(token, Files.readString(file).strip());
        assertEquals(token, AgentTokenFile.resolve(properties));
        assertNotEquals(token, AgentTokenFile.resolve(config("--agent.token-file=independent.token")));
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        } else {
            var acl = Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl();
            assertEquals(1, acl.size());
            assertEquals("ALLOW", acl.get(0).type().name());
        }
    }

    @Test
    void rejectsWeakExplicitTokensInsteadOfSilentlyGeneratingAReplacement() {
        Path file = directory.resolve("agent.token");
        assertThrows(IllegalArgumentException.class, () -> AgentTokenFile.resolve(config("--agent.token-file=" + file, "--agent.token=weak")));
        assertFalse(Files.exists(file));
    }

    @Test
    void refusesToReplaceANonFileTokenPath() throws IOException {
        Path path = Files.createDirectory(directory.resolve("agent.token"));
        assertThrows(IOException.class, () -> AgentTokenFile.resolve(config("--agent.token-file=" + path)));
        assertTrue(Files.isDirectory(path));
    }

    @Test
    void multiplePrivateKeysRequireAnExplicitAlias() throws Exception {
        char[] password = "changeit".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        Path first = directory.resolve("only-key.p12");
        generateKey(first, "file-manager");
        try (var input = Files.newInputStream(first)) {
            keys.load(input, password);
        }
        var keyPassword = new KeyStore.PasswordProtection(password);
        keys.setEntry("another", keys.getEntry("file-manager", keyPassword), keyPassword);
        Path fixture = directory.resolve("multiple-keys.p12");
        try (var output = Files.newOutputStream(fixture)) {
            keys.store(output, password);
        }

        var properties = new AgentProperties();
        properties.getSsl().setKeyStore(fixture.toString());
        assertThrows(GeneralSecurityException.class, () -> AgentTls.load(properties));

        properties.getSsl().setKeyAlias("another");
        byte[] leaf = keys.getCertificate("another").getEncoded();
        String expected = HexFormat.ofDelimiter(":").withUpperCase()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(leaf));
        assertEquals(expected, AgentTls.load(properties).certSha256());
    }

    @Test
    void dataPlaneDefaultsToDisabledAndRequiresAnAbsoluteRootWhenEnabled() throws IOException {
        AgentProperties.Data defaults = new AgentProperties().getData();
        assertFalse(defaults.isEnabled());
        assertFalse(defaults.isReadOnly());
        assertEquals(536870912L, defaults.getMinFreeSpaceBytes());
        assertEquals(7, defaults.getTrashRetentionDays());
        assertEquals(Path.of("./data/agent-data.token"), defaults.getTokenFile());
        assertTrue(defaults.getCorsAllowedOrigins().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> dataEnvironment(null));
        assertThrows(IllegalArgumentException.class, () -> dataEnvironment(Path.of("relative")));
        assertEquals(directory.resolve("storage"), dataEnvironment(directory.resolve("other/../storage"))
                .getData().getRootDir());
    }

    @Test
    void generatesSeparatePrivateDataToken() throws IOException {
        var properties = dataEnvironment(directory.resolve("storage"));
        String admin = AgentTokenFile.resolve(properties);
        String data = AgentTokenFile.resolveData(properties);
        assertTrue(data.matches("[a-f0-9]{64}"));
        assertNotEquals(admin, data);
        assertEquals(data, Files.readString(properties.getData().getTokenFile()));
        assertEquals(data, AgentTokenFile.resolveData(properties));
        PrivateFileSupport.requirePrivateFile(properties.getData().getTokenFile());

    }

    @Test
    void rejectsSharingTokenFilesOrPlacingAnyTokenUnderTheDataRoot() throws IOException {
        var properties = dataEnvironment(directory.resolve("storage"));
        AgentTokenFile.resolve(properties);
        properties.getData().setTokenFile(properties.getTokenFile());
        assertThrows(IOException.class, () -> AgentTokenFile.resolveData(properties));
        properties.getData().setTokenFile(directory.resolve("storage/zone/exposed.token"));
        assertThrows(IllegalArgumentException.class, properties::validate);
        assertFalse(Files.exists(properties.getData().getTokenFile()));
        properties.getData().setTokenFile(directory.resolve("data.token"));
        properties.setControlTokenFile(directory.resolve("storage/zone/local-control.token"));
        assertThrows(IllegalArgumentException.class, properties::validate);
    }

    @Test
    void rejectsTokenUnderDataRootEvenWhenConfiguredThroughDirectoryAlias() throws Exception {
        Path root = Files.createDirectory(directory.resolve("storage"));
        Path zone = Files.createDirectory(root.resolve("zone"));
        Path alias = directory.resolve("seemingly-outside");
        if (System.getProperty("os.name").startsWith("Windows")) {
            Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", alias.toString(), zone.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0);
        } else {
            Files.createSymbolicLink(alias, zone);
        }
        try {
            var properties = dataEnvironment(root);
            properties.getData().setTokenFile(alias.resolve("data.token"));
            assertThrows(IllegalArgumentException.class, properties::validate);
            assertFalse(Files.exists(zone.resolve("data.token")));
        } finally {
            Files.delete(alias);
        }
    }

    @Test
    void rejectsWildcardAndNonOriginCorsConfiguration() throws IOException {
        var properties = dataEnvironment(directory.resolve("storage"));
        for (String origin : new String[]{"*", "null", "https://example.test/", "https://example.test/path",
                "https://user@example.test", "https://example.test:99999"}) {
            properties.getData().setCorsAllowedOrigins(java.util.List.of(origin));
            assertThrows(IllegalArgumentException.class, properties::validate);
        }
        properties.getData().setCorsAllowedOrigins(java.util.List.of("https://example.test:9443"));
        assertDoesNotThrow(properties::validate);
    }

    @Test
    void listenerAllowsLongMaintenanceRepliesAndPreservesTimeoutOverrides() {
        var admin = new java.util.Properties();
        StorageAgentMain.configureHttpServer(admin, false);
        assertEquals("20", admin.getProperty("sun.net.httpserver.maxReqTime"));
        assertEquals("330", admin.getProperty("sun.net.httpserver.maxRspTime"));
        assertEquals("128", admin.getProperty("jdk.httpserver.maxConnections"));

        var data = new java.util.Properties();
        StorageAgentMain.configureHttpServer(data, true);
        assertEquals("3600", data.getProperty("sun.net.httpserver.maxReqTime"));
        assertEquals("3600", data.getProperty("sun.net.httpserver.maxRspTime"));

        var overridden = new java.util.Properties();
        overridden.setProperty("sun.net.httpserver.maxReqTime", "11");
        overridden.setProperty("sun.net.httpserver.maxRspTime", "70");
        overridden.setProperty("jdk.httpserver.maxConnections", "80");
        StorageAgentMain.configureHttpServer(overridden, false);
        assertEquals("11", overridden.getProperty("sun.net.httpserver.maxReqTime"));
        assertEquals("70", overridden.getProperty("sun.net.httpserver.maxRspTime"));
        assertEquals("80", overridden.getProperty("jdk.httpserver.maxConnections"));
    }

    @Test
    void launchesStandaloneWithLegacyModeArgumentAndDoesNotLogSecrets() throws Exception {
        String token = "subprocess-agent-token-longer-than-thirty-two-characters";
        String dataToken = "subprocess-data-token-longer-than-thirty-two-characters";
        yaml("agent.yml", """
                agent:
                  bind: 0.0.0.0
                  ssl.enabled: false
                  token: ${FIXTURE_AGENT_TOKEN}
                  control-token-file: empty/discovery.token
                  data:
                    enabled: true
                    root-dir: ${FIXTURE_DATA_ROOT}
                    token: ${FIXTURE_DATA_TOKEN}
                    min-free-space-bytes: 0
                spring.datasource.url: jdbc:sqlite:do-not-touch.db
                """);
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var javaExecutable = Path.of(System.getProperty("java.home"), "bin", executable);
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var command = new ProcessBuilder(javaExecutable.toString(), "-Dsun.stdout.encoding=UTF-8",
                "-Dsun.stderr.encoding=UTF-8", "-cp", classpath,
                "com.lan4jn.file.agent.StorageAgentMain", "--mode=agent", "--agent.port=0")
                .directory(directory.toFile()).redirectErrorStream(true);
        command.environment().keySet().removeIf(name -> name.startsWith("AGENT_") || name.startsWith("FILE_MANAGER_AGENT_")
                || "ENV_FILE".equals(name));
        command.environment().put("FIXTURE_AGENT_TOKEN", token);
        command.environment().put("FIXTURE_DATA_TOKEN", dataToken);
        command.environment().put("FIXTURE_DATA_ROOT", directory.resolve("objects").toString());
        command.environment().put("AGENT_PORT", "not-a-port");
        Process process = command.start();
        var logs = new java.util.concurrent.LinkedBlockingQueue<String>();
        var logReader = new Thread(() -> {
            try (var output = process.inputReader(java.nio.charset.StandardCharsets.UTF_8)) {
                for (String line; (line = output.readLine()) != null; ) {
                    logs.add(line);
                }
            } catch (IOException ignored) {
                // Stopping the child may close its output stream.
            }
        }, "agent-test-output");
        logReader.setDaemon(true);
        logReader.start();
        try {
            var pattern = java.util.regex.Pattern.compile("^\\[StorageAgent] HTTP.*0\\.0\\.0\\.0.*?([0-9]+)$");
            var captured = new StringBuilder();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                String line = logs.poll(100, TimeUnit.MILLISECONDS);
                if (line == null) {
                    if (!process.isAlive() && !logReader.isAlive()) {
                        break;
                    }
                    continue;
                }
                captured.append(line).append('\n');
                var listening = pattern.matcher(line);
                if (listening.matches()) {
                    String origin = "http://127.0.0.1:" + listening.group(1);
                    var client = java.net.http.HttpClient.newHttpClient();
                    var json = new ObjectMapper();
                    var ping = send(client, origin + "/agent/api/ping", token);
                    assertEquals(200, ping.statusCode());
                    var info = json.readTree(ping.body());
                    assertEquals("offline", info.path("controlMode").asText());
                    assertFalse(info.path("tlsEnabled").asBoolean(true));
                    var health = send(client, origin + "/agent/data/v1/health", dataToken);
                    assertEquals(200, health.statusCode());
                    assertTrue(json.readTree(health.body()).path("healthy").asBoolean());
                    assertEquals(401, send(client, origin + "/agent/api/ping", dataToken).statusCode());
                    assertEquals(401, send(client, origin + "/agent/data/v1/health", token).statusCode());
                    assertTrue(captured.toString().contains("可信内网"));
                    assertFalse(captured.toString().contains(token));
                    assertFalse(captured.toString().contains(dataToken));
                    assertFalse(Files.exists(directory.resolve("data")));
                    assertFalse(Files.exists(directory.resolve("do-not-touch.db")));
                    return;
                }
            }
            throw new AssertionError("独立 Agent 未监听：" + captured);
        } finally {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                assertTrue(process.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
            }
            logReader.join(5000);
        }
    }

    private static java.net.http.HttpResponse<String> send(java.net.http.HttpClient client, String url, String token)
            throws IOException, InterruptedException {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(java.time.Duration.ofSeconds(5)).header("Authorization", "Bearer " + token).build();
        return client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    private void yaml(String name, String content) throws IOException {
        Path config = Files.createDirectories(directory.resolve("config"));
        Files.writeString(config.resolve(name), content);
    }

    private AgentProperties dataEnvironment(Path root) throws IOException {
        return config("--agent.data.enabled=true", "--agent.token-file=admin.token",
                "--agent.data.token-file=data.token", "--agent.data.root-dir=" + (root == null ? "" : root));
    }

    private AgentProperties config(String... args) throws IOException {
        return AgentConfig.load(directory, Map.of(), args);
    }

    private void generateKey(Path path, String alias) throws Exception {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Path keytool = Path.of(System.getProperty("java.home"), "bin", executable);
        Path output = directory.resolve("keytool.log");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", alias,
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "7", "-dname", "CN=localhost",
                "-storetype", "PKCS12", "-keystore", path.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> {
                try {
                    return Files.readString(output);
                } catch (IOException e) {
                    return e.toString();
                }
            });
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
