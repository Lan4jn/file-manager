package com.lan4jn.file.service;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.model.FileInfo;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageObjectSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FileQueryServiceTest {

    private final ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
    private FileQueryService fileQueryService;

    @BeforeEach
    void setUp() {
        fileQueryService = new FileQueryService(storageProvider, new FileDomainSupport(storageProvider, null));
    }

    @Test
    void shouldKeepFoldersFirstWhenListingFirstPage() {
        when(storageProvider.listObjects("bucket-a", "", false)).thenReturn(List.of(
                new StorageObjectSummary("a-file.txt", 128, false, null, null),
                new StorageObjectSummary("docs/", 0, true, null, null)));

        PageResult<FileInfo> page = fileQueryService.listFiles(
                "", "", "bucket-a", "http://public", "name", "asc", true, 1, 10);

        assertEquals(List.of("docs", "a-file.txt"), page.getItems().stream().map(FileInfo::getFileName).toList());
        assertTrue(page.getItems().get(0).getIsFolder());
        assertFalse(page.isHasMore());
    }

    @Test
    void shouldNotForceFoldersFirstWhenExplicitSortingIsRequested() {
        when(storageProvider.listObjects("bucket-a", "", false)).thenReturn(List.of(
                new StorageObjectSummary("docs/", 0, true, null, null),
                new StorageObjectSummary("a-file.txt", 128, false, null, null)));

        PageResult<FileInfo> page = fileQueryService.listFiles("", "", "bucket-a", "http://public", "name", "asc", false, 1, 10);

        assertEquals(List.of("a-file.txt", "docs"), page.getItems().stream().map(FileInfo::getFileName).toList());
        assertFalse(page.getItems().get(0).getIsFolder());
        assertTrue(page.getItems().get(1).getIsFolder());
    }

    @Test
    void shouldReturnRealTotalCountForPagedListing() {
        when(storageProvider.listObjects("bucket-a", "", false)).thenReturn(List.of(
                new StorageObjectSummary("docs/", 0, true, null, null),
                new StorageObjectSummary("a.txt", 32, false, null, null),
                new StorageObjectSummary("b.txt", 64, false, null, null)));

        PageResult<FileInfo> page = fileQueryService.listFiles("", "", "bucket-a", "http://public", "name", "asc", true, 1, 1);

        assertEquals(3, page.getTotal());
        assertEquals(1, page.getItems().size());
        assertTrue(page.isHasMore());
    }
}
