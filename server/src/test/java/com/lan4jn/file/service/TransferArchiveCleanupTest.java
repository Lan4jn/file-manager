package com.lan4jn.file.service;

import com.lan4jn.file.entity.TransferArchiveTask;
import com.lan4jn.file.model.FileInfo;
import com.lan4jn.file.repository.TransferArchiveTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TransferArchiveCleanupTest {

    private static final String TEST_JDBC_URL = "jdbc:sqlite:file:transfer-archive-cleanup?mode=memory&cache=shared";
    private static final int RETENTION_MINUTES = 60;

    @DynamicPropertySource
    static void configureInMemorySqlite(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> TEST_JDBC_URL);
        registry.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        registry.add("spring.datasource.hikari.jdbc-url", () -> TEST_JDBC_URL);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 1);
        registry.add("spring.jpa.database-platform", () -> "com.lan4jn.file.config.StorageSqliteDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    @TempDir
    Path tempDir;

    @Autowired
    TransferArchiveTaskRepository repository;

    @Autowired
    DataSource dataSource;

    private FileService fileService;
    private TransferArchiveTaskService service;
    private Path archiveDir;
    private long now;

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = dataSource.getConnection()) {
            assertEquals(TEST_JDBC_URL, connection.getMetaData().getURL());
        }
        repository.deleteAllInBatch();
        archiveDir = Files.createDirectory(tempDir.resolve("archives"));
        now = System.currentTimeMillis();
        fileService = mock(FileService.class);
        service = serviceAt(archiveDir);
    }

    private TransferArchiveTaskService serviceAt(Path directory) {
        ConfigService configService = mock(ConfigService.class);
        when(configService.getArchiveTaskRetentionMinutes()).thenReturn(RETENTION_MINUTES);
        when(configService.getArchiveTaskMaxConcurrent()).thenReturn(1);
        return new TransferArchiveTaskService(repository, fileService, configService, mock(ShareService.class),
                directory.toString());
    }

    @Test
    void removesExpiredZipAndClearsLocationEvenIfFileIsAlreadyMissing() throws Exception {
        Path expiredZip = Files.writeString(archiveDir.resolve("expired.zip"), "zip");
        TransferArchiveTask expired = saveTask("COMPLETED", expiredZip, now);
        TransferArchiveTask missing = saveTask("COMPLETED", archiveDir.resolve("missing.zip"), now - 1);

        service.cleanupExpiredArchives();

        assertFalse(Files.exists(expiredZip));
        assertNull(reload(expired).getArchiveLocation());
        assertNull(reload(missing).getArchiveLocation());
        assertEquals("COMPLETED", reload(expired).getStatus());
    }

    @Test
    void cleansUpLegacyLocationsWithAHarmlessDotSegment() throws Exception {
        Path zip = Files.writeString(archiveDir.resolve("legacy.zip"), "zip");
        TransferArchiveTask expired = saveTask("COMPLETED", archiveDir.resolve(".").resolve("legacy.zip"), now);

        service.cleanupExpiredArchives();

        assertFalse(Files.exists(zip));
        assertNull(reload(expired).getArchiveLocation());
    }

    @Test
    void rejectsDownloadFromOutsideTheArchiveDirectory() throws Exception {
        Path zip = Files.writeString(tempDir.resolve("other.zip"), "unrelated");
        TransferArchiveTask ready = saveTask("COMPLETED", zip, null);

        assertThrows(IllegalArgumentException.class, () -> {
            try (var stream = service.openArchiveDownload(ready.getId(), "owner", null, null).inputStream()) {
                stream.read();
            }
        });
    }

    @Test
    void removesOnlyOldOrphanZipsAndPreservesAllActiveArchiveReferences() throws Exception {
        Path orphan = oldFile("orphan.ZIP");
        Path failed = oldFile("failed.zip");
        saveTask("FAILED", failed, null);
        Path pending = oldFile("pending.zip");
        saveTask("PENDING", pending, null);
        Path running = oldFile("running.zip");
        saveTask("RUNNING", running, now + Duration.ofHours(1).toMillis());
        Path completed = oldFile("completed.zip");
        saveTask("COMPLETED", completed, now + Duration.ofHours(1).toMillis());
        saveTask("COMPLETED", completed, now - 1);
        Path renewed = Files.writeString(archiveDir.resolve("recent.zip"), "zip");
        Path nonZip = oldFile("unrelated.txt");

        service.cleanupExpiredArchives();

        assertFalse(Files.exists(orphan));
        assertFalse(Files.exists(failed));
        List.of(pending, running, completed, renewed, nonZip).forEach(path -> assertTrue(Files.exists(path), path.toString()));
    }

    @Test
    void rejectsOutsidePathsTraversalAndZipDirectories() throws Exception {
        Path sibling = Files.createDirectory(tempDir.resolve("archives-other"));
        Path outsideZip = Files.writeString(sibling.resolve("outside.zip"), "unrelated");
        Path nested = Files.createDirectory(archiveDir.resolve("nested"));
        Path directory = Files.createDirectory(archiveDir.resolve("folder.zip"));
        Files.setLastModifiedTime(directory, oldTime());
        Path recentZip = Files.writeString(archiveDir.resolve("recent.zip"), "zip");
        TransferArchiveTask outside = saveTask("COMPLETED", outsideZip, now);
        TransferArchiveTask traversal = saveTask("COMPLETED", nested.resolve("..").resolve(recentZip.getFileName()), now);
        TransferArchiveTask directoryTask = saveTask("COMPLETED", directory, now);

        service.cleanupExpiredArchives();

        assertEquals("unrelated", Files.readString(outsideZip));
        assertTrue(Files.exists(recentZip));
        assertTrue(Files.isDirectory(directory));
        assertEquals(outsideZip.toString(), reload(outside).getArchiveLocation());
        assertEquals(traversal.getArchiveLocation(), reload(traversal).getArchiveLocation());
        assertEquals(directory.toString(), reload(directoryTask).getArchiveLocation());
    }

    @Test
    void ignoresZipSymlinksAndSymlinkedArchiveDirectory() throws Exception {
        Path targetDir = Files.createDirectory(tempDir.resolve("target"));
        Path targetZip = Files.writeString(targetDir.resolve("target.zip"), "unrelated");
        Files.setLastModifiedTime(targetZip, oldTime());
        Path zipLink = archiveDir.resolve("link.zip");
        Path dirLink = tempDir.resolve("archive-link");
        try {
            Files.createSymbolicLink(zipLink, targetZip);
            Files.createSymbolicLink(dirLink, targetDir);
        } catch (IOException | UnsupportedOperationException | SecurityException ex) {
            assumeTrue(false, "当前文件系统不允许创建符号链接: " + ex.getMessage());
        }
        saveTask("COMPLETED", zipLink, now);

        service.cleanupExpiredArchives();

        ConfigService configService = mock(ConfigService.class);
        when(configService.getArchiveTaskRetentionMinutes()).thenReturn(RETENTION_MINUTES);
        service = new TransferArchiveTaskService(repository, fileService, configService, mock(ShareService.class),
                dirLink.toString());
        saveTask("COMPLETED", dirLink.resolve("target.zip"), now);
        service.cleanupExpiredArchives();

        assertTrue(Files.exists(zipLink, LinkOption.NOFOLLOW_LINKS));
        assertEquals("unrelated", Files.readString(targetZip));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void ignoresArchiveRootReachedThroughAWindowsJunction() throws Exception {
        Path targetDir = Files.createDirectory(tempDir.resolve("target"));
        Path targetZip = Files.writeString(targetDir.resolve("target.zip"), "unrelated");
        Files.setLastModifiedTime(targetZip, oldTime());
        Path junction = tempDir.resolve("archive-link");
        Process mklink = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), targetDir.toString())
                .redirectErrorStream(true).start();
        assertTrue(mklink.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, mklink.exitValue());

        ConfigService configService = mock(ConfigService.class);
        when(configService.getArchiveTaskRetentionMinutes()).thenReturn(RETENTION_MINUTES);
        service = new TransferArchiveTaskService(repository, fileService, configService, mock(ShareService.class),
                junction.toString());
        TransferArchiveTask expired = saveTask("COMPLETED", junction.resolve("target.zip"), now);

        service.cleanupExpiredArchives();

        assertEquals("unrelated", Files.readString(targetZip));
        assertEquals(expired.getArchiveLocation(), reload(expired).getArchiveLocation());
    }

    @Test
    void removesPartialZipImmediatelyWhenStreamingFails() throws Exception {
        TransferArchiveTask pending = queueTask();
        doAnswer(invocation -> {
            OutputStream stream = invocation.getArgument(2);
            stream.write(42);
            throw new IOException("stream interrupted");
        }).when(fileService).downloadResolvedFilesAsZip(any(), eq("bucket-a"), any(OutputStream.class));

        service.runPendingTasks();

        TransferArchiveTask failed = reload(pending);
        assertEquals("FAILED", failed.getStatus());
        assertNull(failed.getArchiveLocation());
        try (var files = Files.list(archiveDir)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void preservesAnExistingFileIfCreatingTheArchiveFails() throws Exception {
        TransferArchiveTask pending = queueTask();
        Path existing = Files.writeString(expectedZip(pending), "existing ZIP");
        doAnswer(invocation -> {
            OutputStream stream = invocation.getArgument(2);
            stream.write(42);
            throw new IOException("stream interrupted");
        }).when(fileService).downloadResolvedFilesAsZip(any(), eq("bucket-a"), any(OutputStream.class));

        service.runPendingTasks();

        assertEquals("existing ZIP", Files.readString(existing));
    }

    @Test
    void doesNotDeleteAnOldZipWhileItsTaskIsStillWritingIt() throws Exception {
        TransferArchiveTask pending = queueTask();
        Path zip = expectedZip(pending);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            OutputStream stream = invocation.getArgument(2);
            Files.setLastModifiedTime(zip, oldTime());
            writing.countDown();
            if (!resume.await(10, TimeUnit.SECONDS)) {
                throw new IOException("test did not resume writer");
            }
            stream.write(42);
            return null;
        }).when(fileService).downloadResolvedFilesAsZip(any(), eq("bucket-a"), any(OutputStream.class));

        CompletableFuture<Void> worker = CompletableFuture.runAsync(service::runPendingTasks);
        try {
            assertTrue(writing.await(10, TimeUnit.SECONDS));
            service.cleanupExpiredArchives();
            assertTrue(Files.exists(zip));
        } finally {
            resume.countDown();
            worker.get(10, TimeUnit.SECONDS);
        }
        assertEquals("COMPLETED", reload(pending).getStatus());
        assertEquals(zip.toString(), reload(pending).getArchiveLocation());
    }

    private TransferArchiveTask queueTask() {
        when(fileService.resolveBatchArchiveEntries(List.of("readme.txt"), "bucket-a"))
                .thenReturn(List.of(new FileInfo()));
        return repository.findById(service.createBatchArchiveTask("owner", "bucket-a", List.of("readme.txt"))).orElseThrow();
    }

    private Path expectedZip(TransferArchiveTask task) {
        return archiveDir.resolve(task.getId() + "-batch-download-1.zip");
    }

    private TransferArchiveTask saveTask(String status, Path location, Long expireTime) {
        TransferArchiveTask task = new TransferArchiveTask();
        task.setTaskType("BATCH");
        task.setScene("FILE");
        task.setStatus(status);
        task.setStage("COMPLETED".equals(status) ? "READY" : status);
        task.setOwnerUsername("owner");
        task.setBucketName("bucket-a");
        task.setArchiveLocation(location.toString());
        task.setCreateTime(now);
        task.setExpireTime(expireTime);
        return repository.save(task);
    }

    private TransferArchiveTask reload(TransferArchiveTask task) {
        return repository.findById(task.getId()).orElseThrow();
    }

    private Path oldFile(String name) throws IOException {
        return Files.setLastModifiedTime(Files.writeString(archiveDir.resolve(name), "zip"), oldTime());
    }

    private FileTime oldTime() {
        return FileTime.from(Instant.ofEpochMilli(now).minus(Duration.ofMinutes(RETENTION_MINUTES + 5)));
    }
}
