package com.lan4jn.file.storage;

import com.lan4jn.file.config.MinioMultipartClient;
import io.minio.BucketExistsArgs;
import io.minio.CopyObjectArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveBucketArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.InvalidResponseException;
import io.minio.http.Method;
import io.minio.messages.Bucket;
import io.minio.messages.Contents;
import io.minio.messages.ErrorResponse;
import io.minio.messages.Item;
import io.minio.messages.Part;
import okhttp3.Headers;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MinioStorageProviderTest {

    private static final String BUCKET = "test-bucket";
    private static final String OBJECT = "docs/notes.txt";
    private static final ZonedDateTime MODIFIED = ZonedDateTime.parse("2024-02-09T10:15:30Z");

    private final MinioClient client = mock(MinioClient.class);
    private final MinioMultipartClient multipartClient = mock(MinioMultipartClient.class);
    private final ObjectStorageProvider provider = new MinioStorageProvider(client, multipartClient);

    @Test
    void listsBucketsWithSystemLocalCreationDate() throws Exception {
        Bucket bucket = mock(Bucket.class);
        when(bucket.name()).thenReturn(BUCKET);
        when(bucket.creationDate()).thenReturn(MODIFIED);
        when(client.listBuckets()).thenReturn(List.of(bucket));

        assertEquals(List.of(new StorageBucketInfo(BUCKET,
                MODIFIED.withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime())), provider.listBuckets());
    }

    @Test
    void forwardsBucketExistenceCreationAndDeletion() throws Exception {
        when(client.bucketExists(any(BucketExistsArgs.class))).thenAnswer(invocation ->
                BUCKET.equals(invocation.getArgument(0, BucketExistsArgs.class).bucket()));
        ObjectStorageProvider wrapped = MinioStorageProvider.wrap(client);

        assertTrue(wrapped.bucketExists(BUCKET));
        assertFalse(wrapped.bucketExists("missing-bucket"));
        wrapped.createBucket(BUCKET);
        wrapped.deleteBucket(BUCKET);

        ArgumentCaptor<MakeBucketArgs> make = ArgumentCaptor.forClass(MakeBucketArgs.class);
        ArgumentCaptor<RemoveBucketArgs> remove = ArgumentCaptor.forClass(RemoveBucketArgs.class);
        verify(client).makeBucket(make.capture());
        verify(client).removeBucket(remove.capture());
        assertEquals(BUCKET, make.getValue().bucket());
        assertEquals(BUCKET, remove.getValue().bucket());
    }

    @Test
    void putsStreamWithDeclaredSizeAndContentType() throws Exception {
        byte[] data = {1, 2, 3};
        provider.putObject(BUCKET, OBJECT, new ByteArrayInputStream(data), data.length, "text/plain");

        ArgumentCaptor<PutObjectArgs> args = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(client).putObject(args.capture());
        assertEquals(BUCKET, args.getValue().bucket());
        assertEquals(OBJECT, args.getValue().object());
        assertEquals(data.length, args.getValue().objectSize());
        assertEquals("text/plain", args.getValue().contentType());
        assertArrayEquals(data, args.getValue().stream().readAllBytes());
    }

    @Test
    void passesGetRangeWithoutSubstitutingAbsentValues() throws Exception {
        byte[] data = {3, 4, 5};
        GetObjectResponse response = new GetObjectResponse(new Headers.Builder().build(), BUCKET, null, OBJECT,
                new ByteArrayInputStream(data));
        when(client.getObject(any(GetObjectArgs.class))).thenReturn(response);

        try (InputStream input = provider.getObject(BUCKET, OBJECT, 2L, 3L)) {
            assertSame(response, input);
            assertArrayEquals(data, input.readAllBytes());
        }
        provider.getObject(BUCKET, OBJECT, null, null);

        ArgumentCaptor<GetObjectArgs> args = ArgumentCaptor.forClass(GetObjectArgs.class);
        verify(client, times(2)).getObject(args.capture());
        GetObjectArgs ranged = args.getAllValues().get(0);
        assertEquals(BUCKET, ranged.bucket());
        assertEquals(OBJECT, ranged.object());
        assertEquals(2L, ranged.offset());
        assertEquals(3L, ranged.length());
        GetObjectArgs full = args.getAllValues().get(1);
        assertNull(full.offset());
        assertNull(full.length());
    }

    @Test
    void statsObjectWithSdkMetadataAndSystemLocalTimestamp() throws Exception {
        Headers headers = new Headers.Builder()
                .add("Content-Length", "8")
                .add("Content-Type", "text/plain")
                .add("ETag", "\"stat-etag\"")
                .add("Last-Modified", "Fri, 09 Feb 2024 10:15:30 GMT")
                .build();
        when(client.statObject(any(StatObjectArgs.class)))
                .thenReturn(new StatObjectResponse(headers, BUCKET, null, OBJECT));

        assertEquals(new StorageObjectStat(OBJECT, 8L, "text/plain", "stat-etag",
                MODIFIED.withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime(), null),
                provider.statObject(BUCKET, OBJECT));
        assertTrue(provider.objectExists(BUCKET, OBJECT));
    }

    @Test
    void copiesAndDeletesRequestedKeys() throws Exception {
        provider.copyObject(BUCKET, OBJECT, "other-bucket", "copy.txt");
        provider.deleteObject(BUCKET, OBJECT);

        ArgumentCaptor<CopyObjectArgs> copy = ArgumentCaptor.forClass(CopyObjectArgs.class);
        ArgumentCaptor<RemoveObjectArgs> remove = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(client).copyObject(copy.capture());
        verify(client).removeObject(remove.capture());
        assertEquals(BUCKET, copy.getValue().source().bucket());
        assertEquals(OBJECT, copy.getValue().source().object());
        assertEquals("other-bucket", copy.getValue().bucket());
        assertEquals("copy.txt", copy.getValue().object());
        assertEquals(BUCKET, remove.getValue().bucket());
        assertEquals(OBJECT, remove.getValue().object());
    }

    @Test
    void listsObjectsWithPrefixRecursionAndSdkDirectoryFlag() {
        Item file = mock(Item.class);
        when(file.objectName()).thenReturn(OBJECT);
        when(file.size()).thenReturn(8L);
        when(file.lastModified()).thenReturn(MODIFIED);
        when(file.etag()).thenReturn("list-etag");
        Item marker = mock(Item.class);
        when(marker.objectName()).thenReturn("docs/marker/");
        when(marker.lastModified()).thenReturn(MODIFIED);
        when(marker.etag()).thenReturn("marker-etag");
        Item directory = new Contents("docs/sub/");
        when(client.listObjects(any(ListObjectsArgs.class)))
                .thenReturn(List.of(new Result<>(file), new Result<>(directory), new Result<>(marker)));

        List<StorageObjectSummary> entries = provider.listObjects(BUCKET, "docs/", true);
        assertEquals(List.of(
                new StorageObjectSummary(OBJECT, 8L, false,
                        MODIFIED.withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime(), "list-etag"),
                new StorageObjectSummary("docs/sub/", 0L, true, null, null),
                new StorageObjectSummary("docs/marker/", 0L, false,
                        MODIFIED.withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime(), "marker-etag")), entries);

        ArgumentCaptor<ListObjectsArgs> args = ArgumentCaptor.forClass(ListObjectsArgs.class);
        verify(client).listObjects(args.capture());
        assertEquals(BUCKET, args.getValue().bucket());
        assertEquals("docs/", args.getValue().prefix());
        assertTrue(args.getValue().recursive());
    }

    @Test
    void wrapsErrorsFromListingResultsWithTheOriginalCause() {
        IOException failure = new IOException("listing failed");
        Item first = new Contents("docs/sub/");
        when(client.listObjects(any(ListObjectsArgs.class)))
                .thenReturn(List.of(new Result<>(first), new Result<>(failure)));

        assertSame(failure, assertThrows(StorageException.class,
                () -> provider.listObjects(BUCKET, null, false)).getCause());
    }

    @Test
    void recognizesNoSuchKeyAndHttp404AsMissingObjects() throws Exception {
        ErrorResponseException noSuchKey = responseError("NoSuchKey", 400);
        ErrorResponseException notFound = responseError("NotFound", 404);
        when(client.statObject(any(StatObjectArgs.class))).thenThrow(noSuchKey, notFound);

        assertSame(noSuchKey, assertThrows(StorageObjectNotFoundException.class,
                () -> provider.statObject(BUCKET, OBJECT)).getCause());
        assertFalse(provider.objectExists(BUCKET, OBJECT));
    }

    @Test
    void recognizesSdkNonXmlHttp404AsMissingObject() throws Exception {
        InvalidResponseException missing = new InvalidResponseException(404, "text/html", "Missing object", null);
        when(client.getObject(any(GetObjectArgs.class))).thenThrow(missing);

        assertSame(missing, assertThrows(StorageObjectNotFoundException.class,
                () -> provider.getObject(BUCKET, OBJECT, null, null)).getCause());
    }

    @Test
    void doesNotReadHttp404FromTheBodyOfAnSdkNonXmlHttp403() throws Exception {
        InvalidResponseException forbidden = new InvalidResponseException(403, "text/html",
                "<p>Non-XML response from server. Response code: 404, Content-Type: text/html</p>", null);
        when(client.getObject(any(GetObjectArgs.class))).thenThrow(forbidden);

        StorageException error = assertThrows(StorageException.class,
                () -> provider.getObject(BUCKET, OBJECT, null, null));
        assertEquals(StorageException.class, error.getClass());
        assertTrue(error.isRequestRejected());
        assertSame(forbidden, error.getCause());
    }

    @Test
    void propagatesOtherObjectExistenceFailures() throws Exception {
        ErrorResponseException forbidden = responseError("AccessDenied", 403);
        when(client.statObject(any(StatObjectArgs.class))).thenThrow(forbidden);

        StorageException error = assertThrows(StorageException.class, () -> provider.objectExists(BUCKET, OBJECT));
        assertEquals(StorageException.class, error.getClass());
        assertTrue(error.isRequestRejected());
        assertSame(forbidden, error.getCause());
        assertEquals(forbidden.getMessage(), error.getMessage());
    }

    @Test
    void missingBucketIsAnInfrastructureFailureRatherThanAnObjectMiss() throws Exception {
        ErrorResponseException missingBucket = responseError("NoSuchBucket", 404);
        when(client.statObject(any(StatObjectArgs.class))).thenThrow(missingBucket);

        StorageException error = assertThrows(StorageException.class, () -> provider.objectExists(BUCKET, OBJECT));
        assertEquals(StorageException.class, error.getClass());
        assertFalse(error.isRequestRejected());
        assertSame(missingBucket, error.getCause());
    }

    @Test
    void usesOperationMessageWhenSdkMessageIsBlank() throws Exception {
        IOException failure = new IOException("   ");
        when(client.statObject(any(StatObjectArgs.class))).thenThrow(failure);

        StorageException error = assertThrows(StorageException.class, () -> provider.statObject(BUCKET, OBJECT));
        assertEquals("MinIO failed to stat object", error.getMessage());
        assertSame(failure, error.getCause());
    }

    @Test
    void presignsDownloadWithUtf8ContentDispositionAndUploadWithPut() throws Exception {
        when(client.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenReturn("https://example.test/download", "https://example.test/upload");

        assertEquals("https://example.test/download", provider.getPresignedDownloadUrl(BUCKET, OBJECT, "资料 #.txt", 240));
        assertEquals("https://example.test/upload", provider.getPresignedUploadUrl(BUCKET, OBJECT, 180));

        ArgumentCaptor<GetPresignedObjectUrlArgs> args = ArgumentCaptor.forClass(GetPresignedObjectUrlArgs.class);
        verify(client, times(2)).getPresignedObjectUrl(args.capture());
        GetPresignedObjectUrlArgs download = args.getAllValues().get(0);
        assertEquals(Method.GET, download.method());
        assertEquals(BUCKET, download.bucket());
        assertEquals(OBJECT, download.object());
        assertEquals(240, download.expiry());
        assertEquals("attachment; filename*=UTF-8''%E8%B5%84%E6%96%99%20%23.txt",
                download.extraQueryParams().get("response-content-disposition").iterator().next());
        GetPresignedObjectUrlArgs upload = args.getAllValues().get(1);
        assertEquals(Method.PUT, upload.method());
        assertEquals(BUCKET, upload.bucket());
        assertEquals(OBJECT, upload.object());
        assertEquals(180, upload.expiry());
        assertTrue(upload.extraQueryParams().isEmpty());
    }

    @Test
    void exposesBackendCapabilitiesWithoutClaimingAtomicOperationsOrTrash() {
        assertEquals("minio", provider.providerType());
        assertFalse(provider.supportsAtomicNamespaceOps());
        assertFalse(provider.supportsTrash());
        assertTrue(provider.supportsPresignedUrl());
        assertThrows(UnsupportedOperationException.class, () -> provider.renameObject(BUCKET, OBJECT, "new"));
        assertThrows(UnsupportedOperationException.class,
                () -> provider.moveObject(BUCKET, OBJECT, "other-bucket", "new"));
    }

    @Test
    void delegatesMultipartLifecycleAndConvertsParts() throws Exception {
        ObjectStorageProvider multipartOnly = new MinioStorageProvider(null, multipartClient);
        String uploadId = "upload-id";
        InputStream data = new ByteArrayInputStream(new byte[]{1, 2, 3});
        Part listed = mock(Part.class);
        when(listed.partNumber()).thenReturn(2);
        when(listed.etag()).thenReturn("part-etag");
        when(listed.partSize()).thenReturn(3L);
        when(multipartClient.createMultipartUpload(BUCKET, OBJECT, "text/plain")).thenReturn(uploadId);
        when(multipartClient.uploadPartStream(BUCKET, OBJECT, uploadId, 2, data, 3L)).thenReturn("part-etag");
        when(multipartClient.listParts(BUCKET, OBJECT, uploadId)).thenReturn(List.of(listed));
        when(multipartClient.completeMultipartUpload(eq(BUCKET), eq(OBJECT), eq(uploadId), any()))
                .thenAnswer(invocation -> {
                    List<Part> parts = invocation.getArgument(3);
                    assertEquals(1, parts.size());
                    assertEquals(2, parts.get(0).partNumber());
                    assertEquals("part-etag", parts.get(0).etag());
                    return "final-etag";
                });

        assertEquals(uploadId, multipartOnly.createMultipartUpload(BUCKET, OBJECT, "text/plain", 12L, 9L));
        assertEquals("part-etag", multipartOnly.uploadPart(BUCKET, OBJECT, uploadId, 2, data, 3L));
        List<StorageMultipartPart> parts = multipartOnly.listParts(BUCKET, OBJECT, uploadId);
        assertEquals(List.of(new StorageMultipartPart(2, "part-etag", 3L)), parts);
        assertEquals("final-etag", multipartOnly.completeMultipartUpload(BUCKET, OBJECT, uploadId, parts));
        multipartOnly.abortMultipartUpload(BUCKET, OBJECT, uploadId);
        verify(multipartClient).abortMultipartUpload(BUCKET, OBJECT, uploadId);
    }

    @Test
    void givesMissingMultipartUploadPrecedenceOverHttp404() throws Exception {
        ErrorResponseException missing = responseError("NoSuchUpload", 404);
        when(multipartClient.listParts(BUCKET, OBJECT, "missing")).thenThrow(missing);

        assertSame(missing, assertThrows(StorageMultipartUploadNotFoundException.class,
                () -> provider.listParts(BUCKET, OBJECT, "missing")).getCause());
    }

    @Test
    void reportsHealthFromListBucketsWithoutLocalCapacityOrEncryption() throws Exception {
        when(client.listBuckets()).thenReturn(List.of()).thenThrow(new IOException("backend unavailable"));

        StorageHealth healthy = provider.healthCheck();
        assertEquals("minio", healthy.providerType());
        assertTrue(healthy.healthy());
        assertFalse(healthy.encryptionEnabled());
        assertNull(healthy.usableSpaceBytes());
        assertNull(healthy.totalSpaceBytes());
        StorageHealth unhealthy = provider.healthCheck();
        assertEquals("minio", unhealthy.providerType());
        assertFalse(unhealthy.healthy());
        assertFalse(unhealthy.encryptionEnabled());
        assertFalse(unhealthy.message().isBlank());
        assertFalse(unhealthy.message().contains("backend unavailable"));
        assertNull(unhealthy.usableSpaceBytes());
        assertNull(unhealthy.totalSpaceBytes());
    }

    private static ErrorResponseException responseError(String code, int status) {
        Response response = new Response.Builder()
                .request(new Request.Builder().url("http://localhost:9000/" + BUCKET + "/" + OBJECT).build())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message(code)
                .build();
        return new ErrorResponseException(new ErrorResponse(code, code, BUCKET, OBJECT, null, null, null), response, "");
    }
}
