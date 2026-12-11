package com.lan4jn.file.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalControlDiscoveryFileTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;

    @Test
    void refusesToReplaceAnUnrelatedExistingFile() throws IOException {
        Path target = temp.resolve("unrelated-file");
        Files.writeString(target, "existing data");
        assertThatThrownBy(() -> LocalControlDiscoveryFile.publish(target, discovery('a'), JSON))
                .isInstanceOf(IOException.class);
        assertThat(Files.readString(target)).isEqualTo("existing data");
    }

    @Test
    void preventsAnotherLivePublisherFromReplacingDiscovery() throws IOException {
        Path target = temp.resolve("control.token");
        try (var first = LocalControlDiscoveryFile.publish(target, discovery('a'), JSON)) {
            assertThatThrownBy(() -> LocalControlDiscoveryFile.publish(target, discovery('b'), JSON))
                    .isInstanceOf(IOException.class).hasMessageContaining("占用");
            assertThat(Files.readAllBytes(target)).isEqualTo(discovery('a'));
        }
        assertThat(target).doesNotExist();
    }

    @Test
    void replacesAStaleDiscoveryRecordWhenItCanAcquireTheLock() throws IOException {
        Path target = temp.resolve("control.token");
        Files.write(target, discovery('a'));
        try (var published = LocalControlDiscoveryFile.publish(target, discovery('b'), JSON)) {
            assertThat(Files.readAllBytes(target)).isEqualTo(discovery('b'));
        }
        assertThat(target).doesNotExist();
    }

    private static byte[] discovery(char character) {
        return ("{\"port\":19081,\"token\":\"" + String.valueOf(character).repeat(64) + "\",\"pid\":123}")
                .getBytes(StandardCharsets.UTF_8);
    }
}
