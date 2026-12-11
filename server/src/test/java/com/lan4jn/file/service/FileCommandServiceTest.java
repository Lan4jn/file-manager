package com.lan4jn.file.service;

import com.lan4jn.file.dto.UploadResponse;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneEntity;
import com.lan4jn.file.repository.StorageZoneRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry;
import com.lan4jn.file.storage.routing.DynamicStorageRegistry.ManagedDatasource;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FileCommandServiceTest {

    private ObjectStorageProvider storageProvider;
    private FileDomainSupport support;
    private FileCommandService fileCommandService;

    @BeforeEach
    void setUp() {
        storageProvider = mock(ObjectStorageProvider.class);
        support = mock(FileDomainSupport.class);
        fileCommandService = new FileCommandService(storageProvider, support);
    }

    @Test
    void shouldRejectUploadWhenExtensionIsNotAllowed() {
        MultipartFile multipartFile = mock(MultipartFile.class);
        when(multipartFile.getOriginalFilename()).thenReturn("tool.exe");
        when(support.prepareUpload("tool.exe", 0L, "", "", "bucket-a"))
                .thenThrow(new RuntimeException("不允许上传此类型文件: exe"));

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> fileCommandService.uploadFile(multipartFile, "", "", "bucket-a", "http://public"));

        assertTrue(exception.getMessage().contains("exe"));
        verifyNoInteractions(storageProvider);
    }

    @Test
    void shouldRetryUploadFileConfirmationWhenObjectIsTemporarilyInvisible() throws Exception {
        MultipartFile multipartFile = mock(MultipartFile.class);
        InputStream stream = spy(new ByteArrayInputStream(new byte[256]));
        StorageObjectStat stat = new StorageObjectStat("docs/large.zip", 256L, "application/zip", "zip-etag",
                LocalDateTime.parse("2026-01-01T00:00:00"), null);
        when(multipartFile.getOriginalFilename()).thenReturn("large.zip");
        when(multipartFile.getSize()).thenReturn(256L);
        when(multipartFile.getContentType()).thenReturn("application/zip");
        when(multipartFile.getInputStream()).thenReturn(stream);
        when(support.prepareUpload("large.zip", 256L, "docs", "", "bucket-a"))
                .thenReturn(new FileDomainSupport.PreparedUpload("bucket-a", "docs/large.zip", "large.zip", 256L));
        when(storageProvider.statObject("bucket-a", "docs/large.zip"))
                .thenThrow(new StorageObjectNotFoundException("The specified key does not exist"))
                .thenThrow(new StorageObjectNotFoundException("对象不存在"))
                .thenReturn(stat);

        fileCommandService.uploadFile(multipartFile, "docs", "", "bucket-a", "http://public");

        InOrder order = inOrder(storageProvider, stream);
        order.verify(storageProvider).putObject("bucket-a", "docs/large.zip", stream, 256L, "application/zip");
        order.verify(stream).close();
        order.verify(storageProvider, times(3)).statObject("bucket-a", "docs/large.zip");
        verify(support).buildUploadResponse("docs/large.zip", "large.zip", 256L, "application/zip",
                "bucket-a", "http://public", stat);
    }

    @Test
    void shouldReturnApplicationUploadResponseWhenConfirmationNeverSeesObject() throws Exception {
        MultipartFile multipartFile = mock(MultipartFile.class);
        UploadResponse uploadResponse = new UploadResponse();
        uploadResponse.setObjectName("docs/large.iso");
        uploadResponse.setFileName("large.iso");
        uploadResponse.setSize(512L);
        uploadResponse.setContentType("application/octet-stream");
        when(multipartFile.getOriginalFilename()).thenReturn("large.iso");
        when(multipartFile.getSize()).thenReturn(512L);
        when(multipartFile.getContentType()).thenReturn("application/octet-stream");
        when(multipartFile.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(support.prepareUpload("large.iso", 512L, "docs", "", "bucket-a"))
                .thenReturn(new FileDomainSupport.PreparedUpload("bucket-a", "docs/large.iso", "large.iso", 512L));
        when(storageProvider.statObject("bucket-a", "docs/large.iso"))
                .thenThrow(new StorageObjectNotFoundException("Object does not exist"));
        when(support.buildUploadResponse(
                "docs/large.iso",
                "large.iso",
                512L,
                "application/octet-stream",
                "bucket-a",
                "http://public",
                null
        )).thenReturn(uploadResponse);

        UploadResponse result = fileCommandService.uploadFile(
                multipartFile, "docs", "", "bucket-a", "http://public");

        assertEquals("docs/large.iso", result.getObjectName());
        verify(storageProvider, times(10)).statObject("bucket-a", "docs/large.iso");
    }

    @Test
    void shouldRetryCompleteDirectUploadWhenObjectIsTemporarilyInvisible() {
        StorageObjectStat stat = new StorageObjectStat("docs/app.tar.gz", 128L, "application/gzip", "gzip-etag",
                LocalDateTime.parse("2026-01-01T00:00:00"), null);
        when(storageProvider.statObject("bucket-a", "docs/app.tar.gz"))
                .thenThrow(new StorageObjectNotFoundException("Object does not exist"))
                .thenThrow(new StorageObjectNotFoundException("Object does not exist"))
                .thenReturn(stat);

        fileCommandService.completeDirectUpload(
                "bucket-a", "docs/app.tar.gz", "app.tar.gz", "application/gzip", 128L, "http://public");

        verify(storageProvider, times(3)).statObject("bucket-a", "docs/app.tar.gz");
        verify(support).buildUploadResponse("docs/app.tar.gz", "app.tar.gz", 128L, "application/gzip",
                "bucket-a", "http://public", stat);
    }

    @Test
    void shouldNotConfirmBrowserUploadFromStaleReplica() {
        var registry = mock(DynamicStorageRegistry.class);
        var zones = mock(StorageZoneRepository.class);
        var zone = new StorageZoneEntity();
        zone.setId("bucket-a");
        zone.setDatasourceId("primary");
        zone.setPhysicalName("physical-a");
        zone.setStatus("ACTIVE");
        when(zones.findById("bucket-a")).thenReturn(Optional.of(zone));
        var datasource = new StorageDatasourceEntity();
        datasource.setId("primary");
        datasource.setEnabled(true);
        when(registry.getManagedDatasource("primary")).thenReturn(new ManagedDatasource(datasource, storageProvider, null));
        ZoneRoutingStorageProvider router = spy(new ZoneRoutingStorageProvider(registry, zones));
        String key = "docs/new.txt";
        doReturn(new StorageObjectStat(key, 15L, "text/plain", "stale-etag", null, null))
                .when(router).statObject("bucket-a", key);
        when(storageProvider.statObject("physical-a", key))
                .thenThrow(new StorageException("primary offline"));
        FileCommandService routedCommands = new FileCommandService(router, support);

        assertThrows(RuntimeException.class, () -> routedCommands.completeDirectUpload(
                "bucket-a", key, "new.txt", "text/plain", 15L, "http://public"));
        verifyNoInteractions(support);
    }

    @Test
    void shouldDeleteNestedObjectsBeforeFolderMarker() throws Exception {
        StorageObjectSummary nestedFile = new StorageObjectSummary("docs/readme.txt", 16L, false,
                LocalDateTime.parse("2026-01-01T00:00:00"), null);
        StorageObjectSummary directory = new StorageObjectSummary("docs/virtual/", 0L, true, null, null);
        when(support.resolveBucket("", "bucket-a")).thenReturn("bucket-a");
        when(storageProvider.listObjects("bucket-a", "docs/", true)).thenReturn(List.of(nestedFile, directory));
        when(support.objectExists("bucket-a", "docs/")).thenReturn(true);

        fileCommandService.deleteFile("docs/", "", "bucket-a");

        ArgumentCaptor<String> objectCaptor = ArgumentCaptor.forClass(String.class);
        verify(storageProvider, times(4)).deleteObject(eq("bucket-a"), objectCaptor.capture());
        List<String> deletedObjects = objectCaptor.getAllValues();
        assertEquals(List.of("docs/readme.txt", "docs/"), deletedObjects.subList(0, 2));
    }

    @Test
    void shouldRollbackCopiedTargetWhenMoveDeleteFails() throws Exception {
        when(support.resolveBucket("source-bucket", "bucket-a")).thenReturn("source-bucket");
        when(support.resolveBucket("dest-bucket", "bucket-a")).thenReturn("dest-bucket");
        doThrow(new StorageException("delete failed")).when(storageProvider)
                .deleteObject("source-bucket", "source.txt");

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> fileCommandService.moveFile("source.txt", "dest.txt", "source-bucket", "dest-bucket", "bucket-a"));

        assertTrue(exception.getMessage().contains("移动失败"));
        InOrder order = inOrder(storageProvider);
        ArgumentCaptor<String> backupCaptor = ArgumentCaptor.forClass(String.class);
        order.verify(storageProvider).copyObject("source-bucket", "source.txt", "dest-bucket", "dest.txt");
        order.verify(storageProvider).copyObject(eq("source-bucket"), eq("source.txt"), eq("source-bucket"),
                backupCaptor.capture());
        order.verify(storageProvider).deleteObject("source-bucket", "source.txt");
        order.verify(storageProvider).copyObject("source-bucket", backupCaptor.getValue(), "source-bucket", "source.txt");
        order.verify(storageProvider).deleteObject("source-bucket", backupCaptor.getValue());
        order.verify(storageProvider).deleteObject("dest-bucket", "dest.txt");
    }

    @Test
    void shouldRollbackFolderCreationWhenTestFileCreationFails() throws Exception {
        when(support.resolveBucket("", "bucket-a")).thenReturn("bucket-a");
        doNothing().when(support).createFolderMarker("docs/", "bucket-a");
        doThrow(new RuntimeException("test file failed")).when(support).createTestFile("docs/", "bucket-a");

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> fileCommandService.createFolder("docs", "", "bucket-a", true));

        assertTrue(exception.getMessage().contains("创建文件夹失败"));
        InOrder order = inOrder(support);
        order.verify(support).deleteObjectQuietly("docs/test.txt", "bucket-a");
        order.verify(support).deleteObjectQuietly("docs/", "bucket-a");
    }

    @Test
    void shouldRestoreDeletedObjectsWhenBatchDeleteFails() throws Exception {
        when(support.resolveBucket("", "bucket-a")).thenReturn("bucket-a");
        doThrow(new StorageException("delete failed")).when(storageProvider).deleteObject("bucket-a", "b.txt");

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> fileCommandService.deleteFiles(List.of("a.txt", "b.txt"), "", "bucket-a"));

        assertTrue(exception.getMessage().contains("批量删除失败"));
        InOrder order = inOrder(storageProvider);
        ArgumentCaptor<String> backupCaptor = ArgumentCaptor.forClass(String.class);
        order.verify(storageProvider).copyObject(eq("bucket-a"), eq("a.txt"), eq("bucket-a"), backupCaptor.capture());
        order.verify(storageProvider).copyObject(eq("bucket-a"), eq("b.txt"), eq("bucket-a"), backupCaptor.capture());
        List<String> backupObjects = backupCaptor.getAllValues();
        assertTrue(backupObjects.get(0).startsWith(".rollback/"));
        assertTrue(backupObjects.get(0).endsWith("/a.txt"));
        assertTrue(backupObjects.get(1).startsWith(".rollback/"));
        assertTrue(backupObjects.get(1).endsWith("/b.txt"));
        order.verify(storageProvider).deleteObject("bucket-a", "a.txt");
        order.verify(storageProvider).deleteObject("bucket-a", "b.txt");
        order.verify(storageProvider).copyObject("bucket-a", backupObjects.get(0), "bucket-a", "a.txt");
        order.verify(storageProvider).copyObject("bucket-a", backupObjects.get(1), "bucket-a", "b.txt");
        order.verify(storageProvider).deleteObject("bucket-a", backupObjects.get(0));
        order.verify(storageProvider).deleteObject("bucket-a", backupObjects.get(1));
    }

    @Test
    void shouldRenameFileWithinSameFolder() throws Exception {
        when(support.resolveBucket("", "bucket-a")).thenReturn("bucket-a");
        when(support.objectExists("bucket-a", "docs/renamed.txt")).thenReturn(false);

        String target = fileCommandService.rename("docs/source.txt", "renamed.txt", "", "bucket-a", "OVERWRITE");

        assertEquals("docs/renamed.txt", target);
        verify(storageProvider).copyObject("bucket-a", "docs/source.txt", "bucket-a", "docs/renamed.txt");
    }

    @Test
    void shouldAutoRenameWhenRenameConflictPolicyRequested() throws Exception {
        when(support.resolveBucket("", "bucket-a")).thenReturn("bucket-a");
        when(support.objectExists("bucket-a", "docs/renamed.txt")).thenReturn(true);
        when(support.objectExists("bucket-a", "docs/renamed_2.txt")).thenReturn(false);

        String target = fileCommandService.rename("docs/source.txt", "renamed.txt", "", "bucket-a", "RENAME");

        assertEquals("docs/renamed_2.txt", target);
        verify(storageProvider).copyObject("bucket-a", "docs/source.txt", "bucket-a", "docs/renamed_2.txt");
    }

    @Test
    void shouldRejectRenameWhenTargetNameContainsPathSeparator() {
        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> fileCommandService.rename("docs/source.txt", "bad/name.txt", "", "bucket-a", "OVERWRITE"));

        assertTrue(exception.getMessage().contains("名称不合法"));
    }

    @Test
    void shouldRenameFolderWithinSameParent() throws Exception {
        StorageObjectSummary nestedFile = new StorageObjectSummary("docs/source/readme.txt", 16L, false,
                LocalDateTime.parse("2026-01-01T00:00:00"), null);
        when(support.resolveBucket("", "bucket-a")).thenReturn("bucket-a");
        when(storageProvider.listObjects("bucket-a", "docs/source/", true)).thenReturn(List.of(nestedFile));
        when(support.objectExists("bucket-a", "docs/source/")).thenReturn(true);
        when(support.objectExists("bucket-a", "docs/renamed/")).thenReturn(false);

        String target = fileCommandService.rename("docs/source/", "renamed", "", "bucket-a", "OVERWRITE");

        assertEquals("docs/renamed/", target);
        verify(storageProvider).copyObject("bucket-a", "docs/source/readme.txt", "bucket-a", "docs/renamed/readme.txt");
    }

    @Test
    void shouldPreserveRenameFailureMessageWhenDirectoryListingFails() {
        when(support.resolveBucket("", "bucket-a")).thenReturn("bucket-a");
        IOException cause = new IOException("list failed");
        StorageException failure = new StorageException("list failed", cause);
        when(storageProvider.listObjects("bucket-a", "docs/source/", true)).thenThrow(failure);

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> fileCommandService.rename("docs/source/", "renamed", "", "bucket-a", "OVERWRITE"));

        assertEquals("重命名失败: list failed", exception.getMessage());
        assertSame(failure, exception.getCause());
        assertSame(cause, exception.getCause().getCause());
    }
}
