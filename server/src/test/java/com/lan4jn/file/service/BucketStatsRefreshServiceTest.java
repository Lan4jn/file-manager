package com.lan4jn.file.service;

import com.lan4jn.file.entity.BucketStatsSnapshot;
import com.lan4jn.file.repository.BucketStatsSnapshotRepository;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectSummary;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BucketStatsRefreshServiceTest {

    private static final LocalDateTime MODIFIED_AT = LocalDateTime.of(2026, 4, 21, 10, 15, 30);

    @Test
    void scheduledRefreshDoesNotLoadStorageUntilApplicationIsReady() {
        ObjectStorageProvider storage = mock(ObjectStorageProvider.class);
        BucketStatsRefreshService service = new BucketStatsRefreshService(storage,
                mock(BucketStatsSnapshotRepository.class), new BucketService(storage));
        when(storage.listBuckets()).thenReturn(List.of());

        service.refreshAllBucketsOnSchedule();
        verify(storage, never()).listBuckets();

        service.enableScheduledRefresh();
        service.refreshAllBucketsOnSchedule();
        verify(storage).listBuckets();
    }

    @Test
    void refreshingBucketCountsStoredMarkersButSkipsListingDirectories() {
        ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
        BucketStatsSnapshotRepository repository = mock(BucketStatsSnapshotRepository.class);
        BucketStatsRefreshService service = new BucketStatsRefreshService(
                storageProvider, repository, new BucketService(storageProvider));

        when(storageProvider.listObjects("bucket-a", null, true)).thenReturn(List.of(
                new StorageObjectSummary("alpha.txt", 128L, false, MODIFIED_AT, null),
                new StorageObjectSummary("beta.txt", 256L, false, MODIFIED_AT, null),
                new StorageObjectSummary("marker/", 0L, false, MODIFIED_AT, null),
                new StorageObjectSummary("prefix/", 0L, true, null, null)));
        when(repository.findById("bucket-a")).thenReturn(Optional.empty());

        service.refreshBucket("bucket-a");

        ArgumentCaptor<BucketStatsSnapshot> captor = ArgumentCaptor.forClass(BucketStatsSnapshot.class);
        verify(repository).save(captor.capture());

        BucketStatsSnapshot saved = captor.getValue();
        assertEquals("bucket-a", saved.getBucketName());
        assertEquals("SUCCESS", saved.getStatus());
        assertEquals(3L, saved.getObjectCount());
        assertEquals(384L, saved.getTotalSize());
        assertNull(saved.getErrorMessage());
        assertNotNull(saved.getLastCalculatedAt());
        assertNotNull(saved.getUpdatedAt());
    }

    @Test
    void failingBucketRefreshPreservesPreviousStatsAndMarksFailure() {
        ObjectStorageProvider storageProvider = mock(ObjectStorageProvider.class);
        BucketStatsSnapshotRepository repository = mock(BucketStatsSnapshotRepository.class);
        BucketStatsRefreshService service = new BucketStatsRefreshService(
                storageProvider, repository, new BucketService(storageProvider));
        LocalDateTime lastCalculatedAt = LocalDateTime.of(2026, 4, 20, 8, 30);
        BucketStatsSnapshot previous = new BucketStatsSnapshot();
        previous.setBucketName("bucket-a");
        previous.setObjectCount(7L);
        previous.setTotalSize(777L);
        previous.setStatus("SUCCESS");
        previous.setLastCalculatedAt(lastCalculatedAt);
        previous.setUpdatedAt(lastCalculatedAt);

        when(storageProvider.listObjects("bucket-a", null, true)).thenThrow(new StorageException(
                "Exception not handled", new RuntimeException("Exception not handled", new IOException("scan failed"))));
        when(repository.findById("bucket-a")).thenReturn(Optional.of(previous));

        service.refreshBucket("bucket-a");

        ArgumentCaptor<BucketStatsSnapshot> captor = ArgumentCaptor.forClass(BucketStatsSnapshot.class);
        verify(repository).save(captor.capture());

        BucketStatsSnapshot saved = captor.getValue();
        assertEquals("bucket-a", saved.getBucketName());
        assertEquals("FAILED", saved.getStatus());
        assertEquals(7L, saved.getObjectCount());
        assertEquals(777L, saved.getTotalSize());
        assertEquals("scan failed", saved.getErrorMessage());
        assertEquals(lastCalculatedAt, saved.getLastCalculatedAt());
        assertNotNull(saved.getUpdatedAt());
    }
}
