package com.lan4jn.file.service;

import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FileDomainSupportTest {

    private final ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
    private final FileDomainSupport support = new FileDomainSupport(storageProvider, null);

    @Test
    void shouldRetryTransientGetObjectFailures() {
        ByteArrayInputStream response = new ByteArrayInputStream(new byte[]{1});
        String throttled = "A timeout exceeded while waiting to proceed with the request, please reduce your request rate";
        when(storageProvider.getObject("bucket-a", "docs/readme.txt", null, null))
                .thenThrow(new StorageException(throttled), new StorageException(throttled))
                .thenReturn(response);

        assertSame(response, support.getFileStream("docs/readme.txt", "bucket-a", "bucket-a"));

        verify(storageProvider, times(3)).getObject("bucket-a", "docs/readme.txt", null, null);
    }

    @Test
    void shouldRetryTransientGetObjectFailuresWithoutLosingTheRange() {
        ByteArrayInputStream response = new ByteArrayInputStream(new byte[]{1});
        when(storageProvider.getObject("bucket-a", "docs/readme.txt", 12L, 1L))
                .thenThrow(new StorageException("Timed out", new IOException("Timed out")),
                        new StorageException("Connection reset", new IOException("Connection reset")))
                .thenReturn(response);

        assertSame(response, support.getFileStream("docs/readme.txt", "", "bucket-a", 12L, 1L));

        verify(storageProvider, times(3)).getObject("bucket-a", "docs/readme.txt", 12L, 1L);
    }

    @Test
    void shouldNotRetryPermanentReadFailures() {
        IOException cause = new IOException("Access denied");
        StorageException failure = new StorageException("Access denied", cause);
        when(storageProvider.getObject("bucket-a", "secret.txt", null, null)).thenThrow(failure);

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> support.getFileStream("secret.txt", "bucket-a", "bucket-b"));

        assertSame(failure, error.getCause());
        assertSame(cause, error.getCause().getCause());
        verify(storageProvider).getObject("bucket-a", "secret.txt", null, null);
    }

    @Test
    void shouldRejectPresignedUrlsWhenStorageDoesNotSupportThem() {
        UnsupportedOperationException download = assertThrows(UnsupportedOperationException.class,
                () -> support.getPresignedDownloadUrl("bucket-a", "docs/key", "file.txt", 60));
        UnsupportedOperationException upload = assertThrows(UnsupportedOperationException.class,
                () -> support.getPresignedUploadUrl("bucket-a", "docs/key", 60));

        assertEquals("当前存储模式不支持直传/直链", download.getMessage());
        assertEquals(download.getMessage(), upload.getMessage());
    }

    @Test
    void shouldSignDownloadsWithTheOriginalAttachmentFilename() {
        when(storageProvider.supportsPresignedUrl()).thenReturn(true);
        when(storageProvider.getPresignedDownloadUrl("bucket-a", "docs/key", "中 a.txt", 60))
                .thenReturn("signed-download");

        assertEquals("signed-download", support.getPresignedDownloadUrl("bucket-a", "docs/key", "中 a.txt", 60));
    }
}
