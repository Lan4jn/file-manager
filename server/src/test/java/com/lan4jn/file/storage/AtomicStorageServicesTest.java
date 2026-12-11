package com.lan4jn.file.storage;

import com.lan4jn.file.dto.FileTransferExecuteRequest;
import com.lan4jn.file.dto.FileTransferExecuteResponse;
import com.lan4jn.file.service.ConfigService;
import com.lan4jn.file.service.FileService;
import com.lan4jn.file.service.FileTransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AtomicStorageServicesTest {

    private static final String BUCKET = "bucket-a";

    private final ObjectStorageProvider storage = mock(ObjectStorageProvider.class);
    private final ConfigService config = mock(ConfigService.class);
    private final FileService files = new FileService(storage, config);
    private final FileTransferService transfers = new FileTransferService(storage, config, new StorageProperties(), BUCKET);

    @BeforeEach
    void useAtomicProvider() {
        when(storage.supportsAtomicNamespaceOps()).thenReturn(true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"docs/", "docs/report.txt"})
    void deletesExactlyOneNamespaceEntry(String source) {
        files.deleteFile(source, BUCKET);

        verify(storage).supportsAtomicNamespaceOps();
        verify(storage).deleteObject(BUCKET, source);
        verifyNoMoreInteractions(storage);
    }

    @ParameterizedTest
    @CsvSource({"parent/docs/, updated, parent/updated/", "parent/docs.txt, updated.txt, parent/updated.txt"})
    void renamesThroughOneNamespaceOperation(String source, String name, String target) {
        assertEquals(target, files.rename(source, name, BUCKET, "OVERWRITE").getTargetPath());

        verify(storage).objectExists(BUCKET, target);
        verify(storage).supportsAtomicNamespaceOps();
        verify(storage).renameObject(BUCKET, source, target);
        verifyNoMoreInteractions(storage);
    }

    @Test
    void validatesRenameConflictBeforeMutatingEitherPath() {
        when(storage.objectExists(BUCKET, "parent/existing/")).thenReturn(true);

        assertThrows(IllegalStateException.class,
                () -> files.rename("parent/docs/", "existing", BUCKET, "ASK"));

        verify(storage, never()).renameObject(anyString(), anyString(), anyString());
        verify(storage, never()).deleteObject(anyString(), anyString());
        verify(storage, never()).copyObject(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void preservesMissingDirectoryValidationWithoutListingItsSubtree() {
        doThrow(new StorageObjectNotFoundException("not found")).when(storage)
                .renameObject(BUCKET, "parent/missing/", "parent/updated/");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> files.rename("parent/missing/", "updated", BUCKET, "OVERWRITE"));

        assertEquals("源目录不存在", failure.getMessage());
        verify(storage, never()).listObjects(anyString(), anyString(), anyBoolean());
    }

    @Test
    void letsProviderRejectOverwriteWithoutDeletingExistingTarget() {
        String target = "parent/existing/";
        when(storage.objectExists(BUCKET, target)).thenReturn(true);
        doThrow(new StorageException("target already exists")).when(storage).renameObject(BUCKET, "parent/docs/", target);

        assertThrows(RuntimeException.class,
                () -> files.rename("parent/docs/", "existing", BUCKET, "OVERWRITE"));

        verify(storage).renameObject(BUCKET, "parent/docs/", target);
        verify(storage, never()).deleteObject(anyString(), anyString());
        verify(storage, never()).copyObject(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void movesAcrossBucketsWithoutCopyDeleteFallback() {
        files.moveFile("docs/report.txt", "archive/report.txt", BUCKET, "bucket-b");

        verify(storage).supportsAtomicNamespaceOps();
        verify(storage).moveObject(BUCKET, "docs/report.txt", "bucket-b", "archive/report.txt");
        verifyNoMoreInteractions(storage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MOVE", "COPY"})
    void transfersDirectoryAsOneOperation(String operation) {
        when(storage.objectExists(BUCKET, "docs/")).thenReturn(true);
        when(storage.objectExists(BUCKET, "archive/")).thenReturn(true);

        FileTransferExecuteResponse result = transfers.execute(transfer(operation, List.of("docs/")));

        assertEquals(1, result.getSuccessCount());
        assertEquals(List.of("archive/docs/"), result.getResolvedTargets());
        if ("MOVE".equals(operation)) {
            verify(storage).moveObject(BUCKET, "docs/", BUCKET, "archive/docs/");
            verify(storage, never()).copyObject(anyString(), anyString(), anyString(), anyString());
        } else {
            verify(storage).copyObject(BUCKET, "docs/", BUCKET, "archive/docs/");
            verify(storage, never()).moveObject(anyString(), anyString(), anyString(), anyString());
            verify(storage, never()).copyObject(eq(BUCKET), anyString(), eq(BUCKET),
                    org.mockito.ArgumentMatchers.startsWith(".transfer-backup/"));
        }
        verify(storage, never()).deleteObject(anyString(), anyString());
        verify(storage, never()).listObjects(anyString(), anyString(), anyBoolean());
    }

    @Test
    void rejectsMissingDirectoryThroughNamespaceLookupWithoutRecursiveListing() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> transfers.execute(transfer("COPY", List.of("missing/"))));

        assertEquals("源目录不存在: missing/", failure.getMessage());
        verify(storage, never()).listObjects(anyString(), anyString(), anyBoolean());
        verify(storage, never()).copyObject(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void propagatesSingleItemFailureWithoutRevertingIt() {
        when(storage.objectExists(BUCKET, "archive/")).thenReturn(true);
        when(storage.objectExists(BUCKET, "docs/a.txt")).thenReturn(true);
        doThrow(new StorageException("copy failed")).when(storage)
                .copyObject(BUCKET, "docs/a.txt", BUCKET, "archive/a.txt");

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> transfers.execute(transfer("COPY", List.of("docs/a.txt"))));

        assertEquals("文件转移失败: 文件复制失败: copy failed", failure.getMessage());
        verify(storage).copyObject(BUCKET, "docs/a.txt", BUCKET, "archive/a.txt");
        verify(storage, never()).deleteObject(anyString(), anyString());
    }

    @Test
    void reportsBatchFailuresWithoutRevertingSuccessfulItems() {
        when(storage.objectExists(BUCKET, "archive/")).thenReturn(true);
        when(storage.objectExists(BUCKET, "docs/a.txt")).thenReturn(true);
        when(storage.objectExists(BUCKET, "docs/b.txt")).thenReturn(true);
        when(storage.objectExists(BUCKET, "docs/c.txt")).thenReturn(true);
        doThrow(new StorageException("move failed")).when(storage)
                .moveObject(BUCKET, "docs/b.txt", BUCKET, "archive/b.txt");

        FileTransferExecuteResponse result = transfers.execute(
                transfer("MOVE", List.of("docs/a.txt", "docs/b.txt", "docs/c.txt")));

        assertEquals(2, result.getSuccessCount());
        assertEquals(List.of("archive/a.txt", "archive/c.txt"), result.getResolvedTargets());
        assertEquals(1, result.getFailedCount());
        assertEquals(List.of("docs/b.txt"), result.getFailedSources());
        verify(storage).moveObject(BUCKET, "docs/a.txt", BUCKET, "archive/a.txt");
        verify(storage).moveObject(BUCKET, "docs/b.txt", BUCKET, "archive/b.txt");
        verify(storage).moveObject(BUCKET, "docs/c.txt", BUCKET, "archive/c.txt");
        verify(storage, never()).moveObject(eq(BUCKET), org.mockito.ArgumentMatchers.startsWith("archive/"),
                eq(BUCKET), anyString());
        verify(storage, never()).deleteObject(anyString(), anyString());
        verify(storage, never()).copyObject(anyString(), anyString(), anyString(), anyString());
    }

    private FileTransferExecuteRequest transfer(String operation, List<String> sources) {
        FileTransferExecuteRequest request = new FileTransferExecuteRequest();
        request.setOperation(operation);
        request.setBucket(BUCKET);
        request.setSources(sources);
        request.setTargetFolder("archive");
        request.setConflictPolicy("OVERWRITE");
        return request;
    }
}
