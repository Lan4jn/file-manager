package com.lan4jn.file.service;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.model.FileInfo;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageObjectSummary;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FileServiceTest {

    @Test
    void shouldOnlyExposeLeafDirectoryNameForFolderObject() {
        FileService fileService = new FileService(mock(ObjectStorageProvider.class), null);

        String fileName = ReflectionTestUtils.invokeMethod(fileService, "getFileName", "docs/reports/2026/");

        assertEquals("2026", fileName);
    }

    @Test
    void shouldReturnFoldersBeforeFilesOnFirstPage() {
        ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
        FileService fileService = new FileService(storageProvider, null);
        ReflectionTestUtils.setField(fileService, "defaultBucket", "bucket-a");
        ReflectionTestUtils.setField(fileService, "publicUrl", "https://files.example.com");

        when(storageProvider.listObjects("bucket-a", "", false)).thenReturn(List.of(
                entry("docs/", true, 0),
                entry("readme.txt", false, 12),
                entry("images/", true, 0),
                entry("archive.zip", false, 99)
        ));

        PageResult<FileInfo> page = fileService.listFiles("", "bucket-a", "name", "asc", 1, 10);

        assertEquals(List.of("docs", "images", "readme.txt", "archive.zip"),
                page.getItems().stream().map(FileInfo::getFileName).toList());
        assertFalse(page.isHasMore());
        assertEquals(4, page.getTotal());
    }

    @Test
    void shouldPageFoldersFirstThenContinueWithFiles() {
        ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
        FileService fileService = new FileService(storageProvider, null);
        ReflectionTestUtils.setField(fileService, "defaultBucket", "bucket-a");
        ReflectionTestUtils.setField(fileService, "publicUrl", "https://files.example.com");

        List<StorageObjectSummary> listing = List.of(
                entry("z-last-folder/", true, 0),
                entry("alpha.txt", false, 1),
                entry("beta.txt", false, 2),
                entry("a-first-folder/", true, 0),
                entry("gamma.txt", false, 3),
                entry("delta.txt", false, 4),
                entry("epsilon.txt", false, 5),
                entry("eta.txt", false, 6),
                entry("iota.txt", false, 7),
                entry("kappa.txt", false, 8),
                entry("lambda.txt", false, 9),
                entry("theta.txt", false, 10)
        );

        when(storageProvider.listObjects("bucket-a", "", false)).thenReturn(listing);

        PageResult<FileInfo> firstPage = fileService.listFiles("", "bucket-a", "name", "asc", 1, 10);
        PageResult<FileInfo> secondPage = fileService.listFiles("", "bucket-a", "name", "asc", 2, 10);

        assertEquals(List.of(
                        "a-first-folder",
                        "z-last-folder",
                        "alpha.txt",
                        "beta.txt",
                        "gamma.txt",
                        "delta.txt",
                        "epsilon.txt",
                        "eta.txt",
                        "iota.txt",
                        "kappa.txt"),
                firstPage.getItems().stream().map(FileInfo::getFileName).toList());
        assertTrue(firstPage.isHasMore());
        assertEquals(List.of("lambda.txt", "theta.txt"),
                secondPage.getItems().stream().map(FileInfo::getFileName).toList());
        assertFalse(secondPage.isHasMore());
        assertEquals(12, secondPage.getTotal());
    }

    private StorageObjectSummary entry(String objectName, boolean isDir, long size) {
        return new StorageObjectSummary(objectName, size, isDir, LocalDateTime.of(2026, 3, 23, 2, 15, 30), null);
    }
}
