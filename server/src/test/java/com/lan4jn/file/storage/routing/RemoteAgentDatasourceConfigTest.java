package com.lan4jn.file.storage.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.crypto.StorageSecretProtector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RemoteAgentDatasourceConfigTest {
    private static final String PIN = "AB:".repeat(31) + "CD";
    private static final String TOKEN = "remote-test-only-token";
    private static final String ENDPOINT = "https://storage-agent.example:19091";
    private final ObjectMapper mapper = new ObjectMapper();
    private final StorageSecretProtector secrets = new StorageSecretProtector("test-config-secret",
            name -> "REMOTE_TEST_TOKEN".equals(name) ? TOKEN : null);
    private final StorageDatasourceConfigCodec codec = new StorageDatasourceConfigCodec(mapper, secrets);

    @Test
    void preservesConnectionSettingsButProtectsAndMasksTheToken() throws Exception {
        var type = StorageDatasourceType.parse("remote_agent");
        String stored = codec.prepareAdminConfig(type, null, Map.of("endpoint", ENDPOINT,
                "certSha256", PIN.toLowerCase(java.util.Locale.ROOT), "dataToken", TOKEN,
                "publicUrl", "https://download.example/objects", "rootDir", "/not-used"), true);

        var json = mapper.readTree(stored);
        assertThat(json.path("dataToken").asText()).startsWith("enc:v1:").doesNotContain(TOKEN);
        assertThat(secrets.resolve(json.path("dataToken").asText())).isEqualTo(TOKEN);
        assertThat(codec.resolve(type, stored).toString()).doesNotContain(TOKEN);
        assertThat(codec.adminView(type, stored)).containsAllEntriesOf(Map.of("endpoint", ENDPOINT,
                "certSha256", PIN, "publicUrl", "https://download.example/objects", "connectTimeoutMs", 10000,
                "writeTimeoutMs", 300000, "readTimeoutMs", 300000, "dataTokenConfigured", true,
                "dataTokenDisplay", "******")).doesNotContainKeys("dataToken", "rootDir");
        assertThat(codec.maskForDisplay(type, stored)).doesNotContain(TOKEN, "enc:v1:");
    }

    @Test
    void environmentAndFileReferencesArePersistedAsReferencesButNotDisclosed(@TempDir Path directory)
            throws Exception {
        var type = StorageDatasourceType.parse("REMOTE_AGENT");
        Path tokenFile = Files.writeString(directory.resolve("token.txt"), TOKEN + "\nignored");
        for (String reference : List.of("env:REMOTE_TEST_TOKEN", "file:" + tokenFile)) {
            String stored = codec.prepareAdminConfig(type, null, Map.of("endpoint", ENDPOINT,
                    "certSha256", PIN, "dataToken", reference), true);
            assertThat(mapper.readTree(stored).path("dataToken").asText()).isEqualTo(reference);
            assertThat(secrets.resolve(reference)).isEqualTo(TOKEN);
            assertThat(codec.resolve(type, stored).getClass().getSimpleName()).isEqualTo("RemoteAgent");
            assertThat(codec.adminView(type, stored).toString()).doesNotContain(reference, TOKEN);
            assertThat(codec.maskForDisplay(type, stored)).doesNotContain(TOKEN, "env:", "file:");
        }
    }

    @Test
    void acceptsHttpAgentOriginsAndPublicPathsWithoutAPin() throws Exception {
        var type = StorageDatasourceType.REMOTE_AGENT;
        String publicUrl = "http://download.internal:8080/files";
        for (String endpoint : List.of("http://storage-agent.internal:19091", "http://192.168.10.20:19091",
                "http://[fd00::20]:19091", "http://127.0.0.1:19091", "http://[::1]:19091")) {
            String stored = codec.prepareAdminConfig(type, null,
                    Map.of("endpoint", endpoint, "dataToken", TOKEN, "publicUrl", publicUrl), true);
            var config = (StorageDatasourceConfig.RemoteAgent) codec.resolve(type, stored);
            assertThat(config.endpoint()).isEqualTo(endpoint);
            assertThat(config.publicUrl()).isEqualTo(publicUrl);
            assertThat(config.certSha256()).isEmpty();
            assertThat(mapper.readTree(stored).path("dataToken").asText()).startsWith("enc:v1:");
        }
    }

    @Test
    void stillRejectsUnsafeAddressesAndRequiresAWellFormedPinForAllHttpsOrigins() {
        var type = StorageDatasourceType.REMOTE_AGENT;
        for (String endpoint : List.of("http://user:secret@storage-agent.internal",
                "http://storage-agent.internal/not-an-origin", "http://storage-agent.internal?q=secret",
                "http://storage-agent.internal#fragment", "http://storage-agent.internal:0",
                "http://storage-agent.internal:", "ftp://storage-agent.internal")) {
            assertThatThrownBy(() -> codec.prepareAdminConfig(type, null,
                    Map.of("endpoint", endpoint, "dataToken", TOKEN), true))
                    .isInstanceOf(StorageException.class).hasMessageContaining("endpoint").hasMessageNotContaining(TOKEN);
        }
        for (String publicUrl : List.of("http://user:secret@download.internal/files", "http://download.internal/files?q=secret",
                "http://download.internal/files#fragment", "http://download.internal:0/files")) {
            assertThatThrownBy(() -> codec.prepareAdminConfig(type, null,
                    Map.of("endpoint", ENDPOINT, "certSha256", PIN, "dataToken", TOKEN, "publicUrl", publicUrl), true))
                    .isInstanceOf(StorageException.class).hasMessageContaining("publicUrl");
        }
        for (String endpoint : List.of(ENDPOINT, "https://localhost:19091")) {
            assertThatThrownBy(() -> codec.prepareAdminConfig(type, null, Map.of("endpoint", endpoint,
                    "dataToken", TOKEN), true)).isInstanceOf(StorageException.class).hasMessageContaining("certSha256");
            for (String badPin : List.of(" ", "AB:CD", "X2:".repeat(31) + "DD")) {
                assertThatThrownBy(() -> codec.prepareAdminConfig(type, null,
                        Map.of("endpoint", endpoint, "certSha256", badPin, "dataToken", TOKEN), true))
                        .isInstanceOf(StorageException.class).hasMessageContaining("certSha256");
            }
        }
    }

    @Test
    void ignoresHttpPinsEvenWhenInheritedFromAnHttpsOrigin() {
        var type = StorageDatasourceType.REMOTE_AGENT;
        String http = "http://storage-agent.example:19091";
        var changes = new LinkedHashMap<String, Object>(Map.of("endpoint", http, "dataToken", TOKEN));
        for (String pin : java.util.Arrays.asList(null, " ", "not-a-fingerprint", PIN)) {
            changes.put("certSha256", pin);
            String stored = codec.prepareAdminConfig(type, null, changes, true);
            assertThat(codec.adminView(type, stored)).containsEntry("certSha256", "");
        }

        String previous = codec.prepareAdminConfig(type, null,
                Map.of("endpoint", ENDPOINT, "certSha256", PIN, "dataToken", TOKEN), true);
        assertThatThrownBy(() -> codec.prepareAdminConfig(type, previous, Map.of("endpoint", http), true))
                .isInstanceOf(StorageException.class).hasMessageContaining("dataToken");
        String changed = codec.prepareAdminConfig(type, previous, Map.of("endpoint", http, "dataToken", TOKEN), true);
        assertThat(codec.adminView(type, changed)).containsEntry("endpoint", http).containsEntry("certSha256", "");
    }

    @Test
    void stillRequiresAnIndependentDataTokenForHttp() {
        var type = StorageDatasourceType.REMOTE_AGENT;
        var changes = new LinkedHashMap<String, Object>(Map.of("endpoint", "http://127.0.0.1:19091"));
        for (String token : java.util.Arrays.asList(null, " ", "******")) {
            changes.put("dataToken", token);
            assertThatThrownBy(() -> codec.prepareAdminConfig(type, null, changes, true))
                    .isInstanceOf(StorageException.class).hasMessageContaining("dataToken");
        }
    }

    @Test
    void changingOriginsRequiresExplicitReplacementForSavingAndProbing() throws Exception {
        var type = StorageDatasourceType.parse("REMOTE_AGENT");
        String stored = codec.prepareAdminConfig(type, null,
                Map.of("endpoint", ENDPOINT, "certSha256", PIN, "dataToken", TOKEN), true);
        String ciphertext = mapper.readTree(stored).path("dataToken").asText();
        String equivalent = codec.prepareAdminConfig(type, stored,
                Map.of("endpoint", ENDPOINT + "/", "publicUrl", "", "dataToken", "******"), true);
        assertThat(mapper.readTree(equivalent).path("dataToken").asText()).isEqualTo(ciphertext);
        String nextEndpoint = "https://new-agent.example";
        for (String unspecified : List.of("", "******", "●●●", ciphertext)) {
            var changes = Map.<String, Object>of("endpoint", nextEndpoint, "dataToken", unspecified);
            for (boolean persist : List.of(true, false)) {
                assertThatThrownBy(() -> codec.prepareAdminConfig(type, stored, changes, persist))
                        .isInstanceOf(StorageException.class).hasMessageContaining("dataToken");
            }
        }
        Map<String, Object> absentToken = new LinkedHashMap<>();
        absentToken.put("endpoint", nextEndpoint);
        absentToken.put("dataToken", null);
        assertThatThrownBy(() -> codec.prepareAdminConfig(type, stored, absentToken, true))
                .isInstanceOf(StorageException.class).hasMessageContaining("dataToken");
        String newConfig = codec.prepareAdminConfig(type, stored,
                Map.of("endpoint", nextEndpoint, "dataToken", "explicit-new-token"), true);
        assertThat(secrets.resolve(mapper.readTree(newConfig).path("dataToken").asText()))
                .isEqualTo("explicit-new-token");
    }
}
