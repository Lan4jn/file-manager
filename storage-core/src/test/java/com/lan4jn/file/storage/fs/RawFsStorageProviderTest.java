package com.lan4jn.file.storage.fs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.dto.TrashRestoreStrategy;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.TrashEntry;
import com.lan4jn.file.storage.TrashRestoreResult;
import com.lan4jn.file.storage.TrashSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RawFsStorageProviderTest {
    private static final Instant NOW = Instant.parse("2026-03-03T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String ZONE = "原始区";

    @TempDir
    Path temporary;
    private Path root;
    private RawFsStorageProvider provider;

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createDirectory(temporary.resolve("raw-storage"));
        Files.createDirectory(root.resolve(ZONE));
        provider = new RawFsStorageProvider(root, false, 0, 7, CLOCK);
    }

    @Test
    void scansExistingDirectoriesAndFilesWithPrefixSemantics() throws IOException {
        Files.createDirectories(root.resolve(ZONE).resolve("docs/empty"));
        Files.writeString(root.resolve(ZONE).resolve("docs/a.txt"), "alpha");
        Files.writeString(root.resolve(ZONE).resolve("docs-note"), "note");
        Files.createDirectory(root.resolve(".hidden"));
        Files.createDirectory(root.resolve("a..b"));
        Files.writeString(root.resolve("not-zone.txt"), "unrelated");

        assertEquals("fs", provider.providerType());
        assertTrue(provider.supportsAtomicNamespaceOps());
        assertTrue(provider.supportsTrash());
        assertFalse(provider.supportsPresignedUrl());
        assertThrows(UnsupportedOperationException.class, () -> provider.getPresignedDownloadUrl(ZONE, "a", "a", 60));
        assertThrows(UnsupportedOperationException.class, () -> provider.getPresignedUploadUrl(ZONE, "a", 60));
        assertEquals(List.of(ZONE), provider.listBuckets().stream().map(item -> item.name()).toList());
        assertNotNull(provider.listBuckets().get(0).creationDate());
        assertTrue(provider.bucketExists(ZONE));
        assertEquals(List.of("docs-note", "docs/"), keys(provider.listObjects(ZONE, null, false)));
        assertEquals(List.of("docs-note", "docs/", "docs/a.txt", "docs/empty/"),
                keys(provider.listObjects(ZONE, "do", true)));
        assertEquals(List.of("docs/a.txt", "docs/empty/"), provider.listObjects(ZONE, "docs/", false).stream()
                .filter(item -> !item.objectName().equals("docs/")).map(StorageObjectSummary::objectName).toList());
        assertTrue(provider.objectExists(ZONE, "docs/empty/"));
        assertEquals(5, provider.statObject(ZONE, "docs/a.txt").size());
        assertNotNull(provider.statObject(ZONE, "docs/a.txt").lastModified());
        assertThrows(StorageObjectNotFoundException.class, () -> provider.getObject(ZONE, "missing", null, null));
    }

    @Test
    void unavailableRootIsAnInfrastructureFailureRatherThanAnObjectMiss() throws IOException {
        Files.move(root, temporary.resolve("detached-root"));

        assertEquals(StorageException.class,
                assertThrows(StorageException.class, () -> provider.getObject(ZONE, "key", null, null)).getClass());
        assertEquals(StorageException.class,
                assertThrows(StorageException.class, () -> provider.statObject(ZONE, "key")).getClass());
        assertEquals(StorageException.class,
                assertThrows(StorageException.class, () -> provider.objectExists(ZONE, "key")).getClass());
        assertEquals(StorageException.class,
                assertThrows(StorageException.class, () -> provider.listObjects(ZONE, null, true)).getClass());
    }

    @Test
    void managesEmptyZonesAndRealFolderMarkers() {
        provider.createBucket("新区域");
        provider.createBucket("新区域");
        provider.putObject("新区域", "nested/empty/", bytes(""), 0, null);
        assertTrue(Files.isDirectory(root.resolve("新区域/nested/empty")));
        assertThrows(StorageException.class, () -> provider.deleteBucket("新区域"));
        provider.deleteObject("新区域", "nested/");
        provider.deleteBucket("新区域");
        assertFalse(provider.bucketExists("新区域"));
    }

    @Test
    void supportsBoundedAndOpenEndedRangesInReadOnlyMode() throws IOException {
        Files.writeString(root.resolve(ZONE).resolve("stock.txt"), "012345");
        RawFsStorageProvider reader = new RawFsStorageProvider(root, true, Long.MAX_VALUE, 7, CLOCK);
        assertFalse(reader.supportsAtomicNamespaceOps());
        assertFalse(reader.supportsTrash());
        assertFalse(reader.supportsPresignedUrl());
        assertEquals("23", read(reader, "stock.txt", 2L, 2L));
        assertEquals("45", read(reader, "stock.txt", 4L, null));
        assertEquals("01", read(reader, "stock.txt", null, 2L));
        assertEquals("", read(reader, "stock.txt", 6L, 0L));
        assertThrows(StorageException.class, () -> read(reader, "stock.txt", 5L, 2L));
        assertThrows(StorageException.class, () -> read(reader, "stock.txt", -1L, null));
        assertEquals(List.of("stock.txt"), keys(reader.listObjects(ZONE, null, true)));
        assertFalse(Files.exists(root.resolve(".staging")));
        assertFalse(Files.exists(root.resolve(".trash")));
        assertTrue(reader.healthCheck().healthy());
    }

    @Test
    void rejectsEveryMutationBeforeValidatingItsArgumentsWhenReadOnly() {
        RawFsStorageProvider reader = new RawFsStorageProvider(root, true, 0, 7, CLOCK);
        List<org.junit.jupiter.api.function.Executable> mutations = List.of(
                () -> reader.createBucket(".."), () -> reader.deleteBucket(null),
                () -> reader.putObject(null, null, null, -1, null),
                () -> reader.deleteObject(null, null), () -> reader.copyObject(null, null, null, null),
                () -> reader.renameObject(null, null, null), () -> reader.moveObject(null, null, null, null),
                () -> reader.createMultipartUpload(null, null, null, -1, -1),
                () -> reader.uploadPart(null, null, null, -1, null, -1),
                () -> reader.listParts(null, null, null),
                () -> reader.completeMultipartUpload(null, null, null, null),
                () -> reader.abortMultipartUpload(null, null, null),
                () -> reader.restoreTrash(null, null, null), () -> reader.purgeTrash(null),
                () -> reader.emptyTrash(null), () -> reader.collectGarbage(null, null));
        for (var mutation : mutations) {
            assertEquals("当前数据源为只读模式", assertThrows(StorageException.class, mutation).getMessage());
        }
    }

    @Test
    void rejectsTraversalAndWindowsAliasesAcrossOperations() {
        for (String zone : List.of(".trash", ".private", "an..other", "a/b", "a\\b", "a\n", "C:", "NUL", "STAGIN~1")) {
            assertThrows(StorageException.class, () -> provider.createBucket(zone), zone);
            assertThrows(StorageException.class, () -> provider.bucketExists(zone), zone);
        }
        for (String key : List.of("../secret", "a/../../secret", "/key", "a//key", "a/./key", "a\\key",
                "C:key", "C:/key", "key:secret", "key. ", "key.", "a/.. /key", "NUL.txt", "COM¹.txt", "TRASH~1/file", "a\u007f")) {
            assertThrows(StorageException.class, () -> provider.objectExists(ZONE, key), key);
            assertThrows(StorageException.class, () -> provider.putObject(ZONE, key, bytes(""), 0, null), key);
        }
        assertThrows(StorageException.class, () -> provider.listObjects(ZONE, "a/../", true));
        assertThrows(StorageException.class, () -> provider.listParts(ZONE, "a", "../other"));
        assertThrows(StorageException.class, () -> provider.purgeTrash("../other"));
        assertThrows(StorageException.class, () -> provider.emptyTrash(null));
    }

    @Test
    void refusesLinksInZoneObjectAndInternalPathsWithoutTouchingTheirTargets() throws IOException {
        Path outside = Files.createDirectory(temporary.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "keep");
        Path zone = root.resolve(ZONE);
        try {
            Files.createSymbolicLink(zone.resolve("escape"), outside);
            Files.createSymbolicLink(zone.resolve("linked-file"), outside.resolve("secret.txt"));
            Files.createSymbolicLink(root.resolve("link-zone"), outside);
            Files.createSymbolicLink(root.resolve(".staging"), outside);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(false, "当前环境无法创建符号链接: " + e);
        }

        assertEquals(List.of(ZONE), provider.listBuckets().stream().map(item -> item.name()).toList());
        assertTrue(provider.listObjects(ZONE, null, true).isEmpty());
        assertThrows(StorageException.class, () -> provider.bucketExists("link-zone"));
        assertThrows(StorageException.class, () -> provider.getObject(ZONE, "linked-file", null, null));
        assertThrows(StorageException.class, () -> provider.listObjects(ZONE, "escape/", true));
        assertThrows(StorageException.class, () -> provider.deleteObject(ZONE, "escape/"));
        assertThrows(StorageException.class, () -> provider.moveObject(ZONE, "linked-file", ZONE, "new"));
        assertThrows(StorageException.class, () -> provider.putObject(ZONE, "escape/secret.txt", bytes("x"), 1, null));
        assertThrows(StorageException.class, () -> provider.putObject(ZONE, "regular.txt", bytes("x"), 1, null));
        assertFalse(provider.healthCheck().healthy());
        assertEquals("keep", Files.readString(outside.resolve("secret.txt")));
        try (var paths = Files.list(outside)) {
            assertEquals(List.of("secret.txt"), paths.map(path -> path.getFileName().toString()).toList());
        }
    }

    @Test
    void refusesWindowsJunctionsInsideTheRoot() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path outside = Files.createDirectory(temporary.resolve("junction-target"));
        Files.writeString(outside.resolve("sentinel.txt"), "outside");
        Path junction = root.resolve(ZONE).resolve("junction");
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), outside.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        assumeTrue(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0, "当前环境无法创建目录联接");
        try {
            assertTrue(provider.listObjects(ZONE, null, true).isEmpty());
            assertThrows(StorageException.class, () -> provider.listObjects(ZONE, "junction/", true));
            assertThrows(StorageException.class, () -> provider.getObject(ZONE, "junction/sentinel.txt", null, null));
            assertThrows(StorageException.class, () -> provider.putObject(ZONE, "junction/sentinel.txt", bytes("x"), 1, null));
            assertThrows(StorageException.class, () -> provider.deleteObject(ZONE, "junction/"));
            assertEquals("outside", Files.readString(outside.resolve("sentinel.txt")));
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void refusesWindowsInternalDirectoryAliasesBeforeCreatingTemporaryData() throws IOException {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path alias = Files.createDirectory(root.resolve(".STAGING"));
        assumeTrue(Files.exists(root.resolve(".staging")), "当前 Windows 目录启用了大小写敏感模式");
        assertThrows(StorageException.class, () -> provider.putObject(ZONE, "never-published", bytes("x"), 1, null));
        assertThrows(StorageException.class, () -> provider.createMultipartUpload(ZONE, "never-published", null, 1, 1));
        try (var paths = Files.list(alias)) {
            assertEquals(List.of(), paths.toList());
        }
        assertFalse(provider.healthCheck().healthy());
        assertFalse(Files.exists(root.resolve(ZONE).resolve("never-published")));
    }

    @Test
    void stagesAndAtomicallyReplacesOnlyAfterReadingTheExactLength() throws IOException {
        Path target = root.resolve(ZONE).resolve("data.txt");
        Files.writeString(target, "original");
        assertThrows(StorageException.class, () -> provider.putObject(ZONE, "data.txt", bytes("x"), 2, null));
        assertThrows(StorageException.class, () -> provider.putObject(ZONE, "data.txt", bytes("xx"), 1, null));
        assertThrows(StorageException.class, () -> provider.putObject(ZONE, "data.txt", new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("test interrupted upload");
            }
        }, 1, null));
        assertEquals("original", Files.readString(target));
        assertEquals(0, provider.healthCheck().stagingFileCount());
        provider.putObject(ZONE, "data.txt", bytes("new"), 3, "text/plain");
        assertEquals("new", Files.readString(target));
        assertEquals(0, provider.healthCheck().stagingFileCount());
    }

    @Test
    void copiesAndMovesRealDirectoriesWithoutReplacingConflicts() throws IOException {
        provider.createBucket("other");
        provider.putObject(ZONE, "source/nested/file", bytes("one"), 3, null);
        provider.putObject(ZONE, "source/empty/", bytes(""), 0, null);
        assertThrows(StorageException.class, () -> provider.renameObject(ZONE, "source/", "source/sub/"));
        assertThrows(StorageException.class, () -> provider.copyObject(ZONE, "source/", ZONE, "source/clone/"));
        provider.copyObject(ZONE, "source/", "other", "copy");
        assertEquals("one", Files.readString(root.resolve("other/copy/nested/file")));
        assertTrue(Files.isDirectory(root.resolve("other/copy/empty")));
        provider.renameObject(ZONE, "source/", "parent/renamed");
        assertFalse(Files.exists(root.resolve(ZONE).resolve("source")));
        assertThrows(StorageException.class, () -> provider.moveObject(ZONE, "parent/renamed/", "other", "copy/"));
        assertEquals("one", Files.readString(root.resolve(ZONE).resolve("parent/renamed/nested/file")));
        assertEquals("one", Files.readString(root.resolve("other/copy/nested/file")));
        provider.moveObject(ZONE, "parent/renamed/", "other", "x/y/");
        assertTrue(Files.isDirectory(root.resolve("other/x/y/empty")));
        assertFalse(Files.exists(root.resolve(ZONE).resolve("parent/renamed")));
        provider.copyObject("other", "x/y/nested/file", ZONE, "file-copy");
        assertEquals("one", read(provider, "file-copy", null, null));
    }

    @Test
    void persistsMultipartPartsAndCompletesInPartNumberOrder() throws IOException {
        provider.putObject(ZONE, "joined.dat", bytes("old"), 3, null);
        String id = provider.createMultipartUpload(ZONE, "joined.dat", null, 7, 3);
        Path upload = root.resolve(".staging/uploads").resolve(id);
        assertTrue(Files.isRegularFile(upload.resolve("meta.json")));
        provider.uploadPart(ZONE, "joined.dat", id, 3, bytes("g"), 1);
        assertThrows(StorageException.class, () -> provider.uploadPart(ZONE, "joined.dat", id, 2, bytes("d"), 1));
        assertThrows(StorageException.class, () -> provider.uploadPart(ZONE, "joined.dat", id, 1, bytes("a"), 3));
        assertEquals(List.of(3), provider.listParts(ZONE, "joined.dat", id).stream().map(StorageMultipartPart::partNumber).toList());
        assertThrows(StorageException.class, () -> provider.completeMultipartUpload(ZONE, "joined.dat", id, List.of()));
        assertEquals("old", read(provider, "joined.dat", null, null));
        provider.uploadPart(ZONE, "joined.dat", id, 2, bytes("def"), 3);
        provider.uploadPart(ZONE, "joined.dat", id, 1, bytes("abc"), 3);
        assertEquals("abc", Files.readString(upload.resolve("part-000001.tmp")));
        assertFalse(Files.exists(upload.resolve("part-000001.writing")));
        RawFsStorageProvider reopened = new RawFsStorageProvider(root, false, 0, 7, CLOCK);
        List<StorageMultipartPart> parts = reopened.listParts(ZONE, "joined.dat", id);
        assertEquals(List.of(1, 2, 3), parts.stream().map(StorageMultipartPart::partNumber).toList());
        assertThrows(StorageException.class, () -> reopened.completeMultipartUpload(ZONE, "joined.dat", id,
                List.of(new StorageMultipartPart(1, "wrong", 3), parts.get(1), parts.get(2))));
        assertThrows(StorageMultipartUploadNotFoundException.class, () -> reopened.listParts(ZONE, "unrelated", id));
        assertNotNull(reopened.completeMultipartUpload(ZONE, "joined.dat", id, List.of(parts.get(2), parts.get(0), parts.get(1))));
        assertEquals("abcdefg", read(reopened, "joined.dat", null, null));
        assertFalse(Files.exists(upload));
    }

    @Test
    void rejectsModifiedMultipartDataAndSupportsAbortWithoutTouchingTarget() throws IOException {
        provider.putObject(ZONE, "target", bytes("old"), 3, null);
        String id = provider.createMultipartUpload(ZONE, "target", null, 3, 3);
        provider.uploadPart(ZONE, "target", id, 1, bytes("abc"), 3);
        var parts = provider.listParts(ZONE, "target", id);
        Path upload = root.resolve(".staging/uploads").resolve(id);
        Files.writeString(upload.resolve("part-000001.tmp"), "xyz");
        assertThrows(StorageException.class, () -> provider.completeMultipartUpload(ZONE, "target", id, parts));
        provider.abortMultipartUpload(ZONE, "target", id);
        assertFalse(Files.exists(upload));
        assertEquals("old", read(provider, "target", null, null));
    }

    @Test
    void movesTrashPayloadAndRecordsActorTimesAndSize() throws IOException {
        provider = new RawFsStorageProvider(root, false, 0, 7, CLOCK, () -> "operator");
        provider.putObject(ZONE, "tree/a", bytes("one"), 3, null);
        provider.putObject(ZONE, "tree/child/b", bytes("two!"), 4, null);
        provider.deleteObject(ZONE, "tree/");
        TrashEntry entry = provider.listTrash(ZONE).get(0);
        assertEquals(new TrashEntry(entry.id(), ZONE, "tree/", true, 7, 7, "operator", NOW.toEpochMilli(),
                NOW.plus(Duration.ofDays(7)).toEpochMilli()), entry);
        assertEquals(new TrashSummary(1, 7, 7), provider.summarizeTrash(null));
        Path trash = root.resolve(".trash").resolve(entry.id());
        assertEquals("two!", Files.readString(trash.resolve("payload/child/b")));
        assertFalse(Files.exists(root.resolve(ZONE).resolve("tree")));
        JsonNode meta = new ObjectMapper().readTree(Files.readString(trash.resolve("meta.json")));
        assertEquals(8, meta.size());
        assertEquals(entry.id(), meta.get("id").asText());
        assertEquals("tree/", meta.get("originalKey").asText());
        assertEquals(NOW.toEpochMilli(), meta.get("deletedAt").asLong());
        assertEquals(new TrashRestoreResult(true, "tree/"), provider.restoreTrash(entry.id(), TrashRestoreStrategy.ASK, "restorer"));
        assertTrue(provider.listTrash(null).isEmpty());
        assertEquals("two!", read(provider, "tree/child/b", null, null));
    }

    @Test
    void readsActorAtDeletionAndPersistsItAcrossProviderInstances() {
        AtomicReference<String> actor = new AtomicReference<>("not-the-deleter");
        RawFsStorageProvider writer = new RawFsStorageProvider(root, false, 0, 7, CLOCK, actor::get);
        writer.putObject(ZONE, "report.txt", bytes("report"), 6, null);
        actor.set("deleting-user");
        writer.deleteObject(ZONE, "report.txt");
        actor.set("later-user");

        assertEquals("deleting-user", provider.listTrash(ZONE).get(0).deletedBy());
    }

    @Test
    void recordsNoActorWithoutAnIdentitySupplier() {
        provider.putObject(ZONE, "anonymous.txt", bytes("data"), 4, null);
        provider.deleteObject(ZONE, "anonymous.txt");

        assertNull(provider.listTrash(ZONE).get(0).deletedBy());
    }

    @Test
    void reportsAskConflictsChoosesFreeRenameAndTrashesOverwriteTargets() throws IOException {
        provider.putObject(ZONE, "name.txt", bytes("original"), 8, null);
        provider.deleteObject(ZONE, "name.txt");
        String first = provider.listTrash(null).get(0).id();
        provider.putObject(ZONE, "name.txt", bytes("active"), 6, null);
        provider.putObject(ZONE, "name_restored_2.txt", bytes("reserved"), 8, null);
        assertEquals(new TrashRestoreResult(false, "name.txt"), provider.restoreTrash(first, null, "user"));
        assertEquals(new TrashRestoreResult(false, "name.txt"), provider.restoreTrash(first, TrashRestoreStrategy.ASK, "user"));
        assertEquals("active", read(provider, "name.txt", null, null));
        assertEquals(1, provider.listTrash(null).size());
        assertEquals(new TrashRestoreResult(true, "name_restored_3.txt"),
                provider.restoreTrash(first, TrashRestoreStrategy.RENAME, "user"));
        assertEquals("original", read(provider, "name_restored_3.txt", null, null));
        provider.deleteObject(ZONE, "name.txt");
        String second = provider.listTrash(null).get(0).id();
        provider.putObject(ZONE, "name.txt", bytes("replacement"), 11, null);
        assertEquals(new TrashRestoreResult(true, "name.txt"), provider.restoreTrash(second, TrashRestoreStrategy.OVERWRITE, "restorer"));
        assertEquals("active", read(provider, "name.txt", null, null));
        TrashEntry replaced = provider.listTrash(null).get(0);
        assertEquals("restorer", replaced.deletedBy());
        assertEquals("replacement", Files.readString(root.resolve(".trash").resolve(replaced.id()).resolve("payload")));
    }

    @Test
    void purgesOneEntryOrOneZoneAndCollectsOnlyExpiredTrash() {
        provider.createBucket("other");
        provider.putObject(ZONE, "first", bytes("a"), 1, null);
        provider.putObject(ZONE, "second", bytes("b"), 1, null);
        provider.putObject("other", "second", bytes("c"), 1, null);
        provider.deleteObject(ZONE, "first");
        provider.deleteObject(ZONE, "second");
        provider.deleteObject("other", "second");
        String id = provider.listTrash(ZONE).get(0).id();
        assertTrue(provider.purgeTrash(id));
        assertFalse(provider.purgeTrash(id));
        assertEquals(1, provider.emptyTrash(ZONE));
        assertEquals(1, provider.listTrash("other").size());
        provider.collectGarbage(NOW.plus(Duration.ofDays(7)).minusMillis(1), upload -> false);
        assertEquals(1, provider.listTrash(null).size());
        provider.collectGarbage(NOW.plus(Duration.ofDays(7)), upload -> false);
        assertTrue(provider.listTrash(null).isEmpty());
    }

    @Test
    void gcRetiresExpiredMetadataStubsButNotUnknownTrashContents() throws IOException {
        provider.putObject(ZONE, "first", bytes("a"), 1, null);
        provider.putObject(ZONE, "second", bytes("b"), 1, null);
        provider.deleteObject(ZONE, "first");
        provider.deleteObject(ZONE, "second");
        List<TrashEntry> entries = provider.listTrash(ZONE);
        Path stub = root.resolve(".trash").resolve(entries.get(0).id());
        Path uncertain = root.resolve(".trash").resolve(entries.get(1).id());
        Files.delete(stub.resolve("payload"));
        Files.delete(uncertain.resolve("payload"));
        Files.writeString(uncertain.resolve("unexpected.txt"), "preserve");
        provider.collectGarbage(NOW.plus(Duration.ofDays(7)).minusMillis(1), id -> false);
        assertTrue(Files.exists(stub.resolve("meta.json")));
        provider.collectGarbage(NOW.plus(Duration.ofDays(7)), id -> false);
        assertFalse(Files.exists(stub));
        assertEquals("preserve", Files.readString(uncertain.resolve("unexpected.txt")));
    }

    @Test
    void healthReportsRootFileStoreAndActualStagingUsage() throws IOException {
        Path stage = Files.createDirectories(root.resolve(".staging/tmp"));
        Files.writeString(stage.resolve("one.tmp"), "123");
        Files.writeString(stage.resolve("two.tmp"), "4567");
        RawFsStorageProvider lowSpace = new RawFsStorageProvider(root, false, Long.MAX_VALUE, 7, CLOCK);
        FileStore store = Files.getFileStore(root);
        StorageHealth health = lowSpace.healthCheck();
        assertFalse(health.healthy());
        assertFalse(health.encryptionEnabled());
        assertEquals(store.getTotalSpace(), health.totalSpaceBytes());
        assertTrue(health.usableSpaceBytes() > 0 && health.usableSpaceBytes() <= health.totalSpaceBytes());
        assertEquals(2, health.stagingFileCount());
        assertEquals(7, health.stagingTotalBytes());
        assertThrows(StorageException.class, () -> lowSpace.putObject(ZONE, "no-space", bytes("data"), 4, null));
        assertFalse(Files.exists(root.resolve(ZONE).resolve("no-space")));
    }

    @Test
    void gcKeepsOwnedAndCurrentlyWrittenStagingButRemovesOldOrphans() throws Exception {
        FileTime old = FileTime.from(NOW.minus(Duration.ofHours(25)));
        String activeId = provider.createMultipartUpload(ZONE, "owned", null, 1, 1);
        String orphanId = provider.createMultipartUpload(ZONE, "orphan", null, 1, 1);
        Path staging = root.resolve(".staging");
        Path active = staging.resolve("uploads").resolve(activeId);
        Path orphan = staging.resolve("uploads").resolve(orphanId);
        for (Path dir : List.of(active, orphan)) {
            Files.setLastModifiedTime(dir.resolve("meta.json"), old);
            Files.setLastModifiedTime(dir, old);
        }
        Path tmp = Files.createDirectories(staging.resolve("tmp"));
        Path stale = Files.writeString(tmp.resolve("stale.tmp"), "stale");
        Files.setLastModifiedTime(stale, old);
        Path fresh = Files.writeString(tmp.resolve("fresh.tmp"), "fresh");
        Files.setLastModifiedTime(fresh, FileTime.from(NOW.minus(Duration.ofHours(23))));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        try {
            Future<?> upload = executor.submit(() -> provider.putObject(ZONE, "in-progress", new InputStream() {
                private boolean read;

                @Override
                public int read() throws IOException {
                    if (read) {
                        return -1;
                    }
                    entered.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS)) {
                            throw new IOException("test upload timed out");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                    read = true;
                    return 'z';
                }
            }, 1, null));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Path writing;
            try (var paths = Files.list(tmp)) {
                writing = paths.filter(path -> !path.equals(stale) && !path.equals(fresh)).findFirst().orElseThrow();
            }
            Files.setLastModifiedTime(writing, old);
            assertFalse(Files.exists(root.resolve(ZONE).resolve("in-progress")));
            provider.collectGarbage(NOW, activeId::equals);
            assertTrue(Files.exists(active));
            assertFalse(Files.exists(orphan));
            assertFalse(Files.exists(stale));
            assertTrue(Files.exists(fresh));
            assertTrue(Files.exists(writing));
            resume.countDown();
            upload.get(5, TimeUnit.SECONDS);
            assertEquals("z", read(provider, "in-progress", null, null));
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    private static List<String> keys(List<StorageObjectSummary> items) {
        return items.stream().map(StorageObjectSummary::objectName).toList();
    }

    private static InputStream bytes(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(RawFsStorageProvider source, String key, Long offset, Long length) throws IOException {
        try (InputStream input = source.getObject(ZONE, key, offset, length)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
