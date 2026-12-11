package com.lan4jn.file.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExternalConfigProcessorTest {

    @TempDir
    Path directory;

    @Test
    void environmentWhitelistReplacesAnEmptyDefaultWhitelist() throws IOException {
        assertEquals(List.of("production"), loadBuckets("[]", "[production]"));
    }

    @Test
    void environmentWhitelistDropsTrailingDefaultEntries() throws IOException {
        assertEquals(List.of("production"), loadBuckets("[one, two]", "[production]"));
    }

    @Test
    void environmentCanExplicitlyClearTheDefaultWhitelist() throws IOException {
        assertEquals(List.of(), loadBuckets("[one, two]", "[]"));
    }

    private List<String> loadBuckets(String defaultYaml, String environmentYaml) throws IOException {
        String yaml = "app:\n  storage-migration:\n    include-buckets: ";
        Path base = Files.writeString(directory.resolve("application.yml"), yaml + defaultYaml + "\n");
        Path override = Files.writeString(directory.resolve("application-test.yml"), yaml + environmentYaml + "\n");
        Map<String, Object> properties = new LinkedHashMap<>();
        ExternalConfigProcessor processor = new ExternalConfigProcessor();
        ReflectionTestUtils.invokeMethod(processor, "loadConfigFile", properties, base.toFile(), false);
        ReflectionTestUtils.invokeMethod(processor, "loadConfigFile", properties, override.toFile(), true);
        return new Binder(new MapConfigurationPropertySource(properties))
                .bind("app.storage-migration.include-buckets", Bindable.listOf(String.class))
                .orElseGet(List::of);
    }
}
