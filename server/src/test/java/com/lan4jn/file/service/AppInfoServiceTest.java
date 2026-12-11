package com.lan4jn.file.service;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppInfoServiceTest {

    private static final String CURRENT_VERSION = "2.0-beta-build162";

    private final AppInfoService appInfoService = new AppInfoService();

    @Test
    void shouldReadCurrentVersionFromBuildMetadata() throws Exception {
        Properties properties = new Properties();
        try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream("app-info.properties")) {
            properties.load(inputStream);
        }

        assertEquals(CURRENT_VERSION, properties.getProperty("app.version"));
        assertEquals(CURRENT_VERSION, appInfoService.getCurrentVersion());
    }

    @Test
    void shouldDocumentCurrentBuildAsLatestVersionNote() throws Exception {
        try (InputStream inputStream = getClass().getResourceAsStream("/version-notes/v2.0-beta.md")) {
            assertNotNull(inputStream);
            String latestBuildHeading = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith("## build"))
                    .findFirst().orElse(null);
            assertEquals("## build162", latestBuildHeading);
        }
    }

    @Test
    void shouldListVersionNotesInDescendingOrder() {
        List<AppInfoService.VersionNoteInfo> versions = appInfoService.listVersionNotes();

        assertFalse(versions.isEmpty());
        assertEquals(new AppInfoService.VersionNoteInfo("v2.0-beta", "v2.0-beta.md"), versions.get(0));
        assertTrue(versions.contains(new AppInfoService.VersionNoteInfo("v2.0", "v2.0.md")));
        assertTrue(versions.contains(new AppInfoService.VersionNoteInfo("v1.9", "v1.9.md")));
        List<String> actualOrder = versions.stream()
                .map(AppInfoService.VersionNoteInfo::version)
                .toList();
        assertEquals(actualOrder.stream().sorted(Comparator.reverseOrder()).toList(), actualOrder);
    }
}
