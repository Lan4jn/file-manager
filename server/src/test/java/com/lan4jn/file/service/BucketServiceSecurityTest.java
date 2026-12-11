package com.lan4jn.file.service;

import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.repository.BucketStatsSnapshotRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageBucketInfo;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectSummary;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BucketServiceSecurityTest {

    @Test
    void shouldDescribeOnlyAuthorizedBucketsWithoutEnumeratingObjects() throws Exception {
        ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
        LocalDateTime createdAt = LocalDateTime.ofInstant(Instant.parse("2026-04-21T10:15:30Z"),
                ZoneId.systemDefault());
        when(storageProvider.listBuckets()).thenReturn(List.of(
                new StorageBucketInfo("bucket-a", createdAt),
                new StorageBucketInfo("bucket-b", createdAt.plusDays(1)),
                new StorageBucketInfo("bucket-private", createdAt.plusDays(2))));
        BucketService bucketService = new BucketService(storageProvider);

        List<BucketInfo> buckets = bucketService.listBuckets(List.of("bucket-b", "bucket-a"), "name", "asc");

        assertEquals(List.of("bucket-a", "bucket-b"), buckets.stream().map(BucketInfo::getName).toList());
        assertEquals(createdAt, buckets.get(0).getCreationDate());
        verify(storageProvider).listBuckets();
        verify(storageProvider, never()).listObjects(anyString(), any(), anyBoolean());
    }

    @Test
    void shouldDeleteDirectoryMarkerBeforeRemovingBucketAndSnapshot() throws Exception {
        ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
        BucketStatsSnapshotRepository repository = mock(BucketStatsSnapshotRepository.class);
        BucketService bucketService = new BucketService(storageProvider, repository);
        LocalDateTime modifiedAt = LocalDateTime.of(2026, 4, 21, 10, 15, 30);
        when(storageProvider.listObjects("bucket-a", null, true)).thenReturn(List.of(
                new StorageObjectSummary("folder/", 0L, false, modifiedAt, null),
                new StorageObjectSummary("folder/file.txt", 128L, false, modifiedAt, null)));

        bucketService.deleteBucket("bucket-a");

        InOrder order = inOrder(storageProvider, repository);
        order.verify(storageProvider).deleteObject("bucket-a", "folder/");
        order.verify(storageProvider).deleteObject("bucket-a", "folder/file.txt");
        order.verify(storageProvider).deleteBucket("bucket-a");
        order.verify(repository).deleteByBucketName("bucket-a");
    }

    @Test
    void shouldNotRemoveBucketOrSnapshotWhenListingFails() throws Exception {
        ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
        BucketStatsSnapshotRepository repository = mock(BucketStatsSnapshotRepository.class);
        BucketService bucketService = new BucketService(storageProvider, repository);
        StorageException failure = new StorageException("scan failed", new IOException("storage unavailable"));
        when(storageProvider.listObjects("bucket-a", null, true)).thenThrow(failure);

        RuntimeException error = assertThrows(RuntimeException.class, () -> bucketService.deleteBucket("bucket-a"));

        assertEquals("删除Bucket失败: scan failed", error.getMessage());
        assertSame(failure, error.getCause());
        verify(storageProvider, never()).deleteBucket("bucket-a");
        verifyNoInteractions(repository);
    }
}
