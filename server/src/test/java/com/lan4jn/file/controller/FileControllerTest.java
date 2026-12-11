package com.lan4jn.file.controller;

import com.lan4jn.file.common.GlobalExceptionHandler;
import com.lan4jn.file.dto.FileTransferExecuteResponse;
import com.lan4jn.file.dto.FileTransferPreviewResponse;
import com.lan4jn.file.dto.FileRenameResponse;
import com.lan4jn.file.dto.UploadResponse;
import com.lan4jn.file.model.BucketInfo;
import com.lan4jn.file.model.BucketStatsRefreshStatus;
import com.lan4jn.file.model.FileInfo;
import com.lan4jn.file.service.ConfigService;
import com.lan4jn.file.service.FileService;
import com.lan4jn.file.service.FileTransferService;
import com.lan4jn.file.service.OperationLogService;
import com.lan4jn.file.service.PermissionAssertService;
import com.lan4jn.file.service.PermissionSnapshot;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.rbac.BucketAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;

class FileControllerTest {

    private MockMvc mockMvc;
    private FileService fileService;
    private PermissionAssertService permissionAssertService;
    private ConfigService configService;
    private OperationLogService operationLogService;
    private FileTransferService fileTransferService;
    private FileController controller;

    @BeforeEach
    void setUp() {
        fileService = mock(FileService.class);
        configService = mock(ConfigService.class);
        permissionAssertService = mock(PermissionAssertService.class);
        operationLogService = mock(OperationLogService.class);
        fileTransferService = mock(FileTransferService.class);
        controller = new FileController(fileService, configService, permissionAssertService, operationLogService,
                fileTransferService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void shouldExposeSinglePublicConstructorForSpringInjection() {
        long publicConstructorCount = Arrays.stream(FileController.class.getConstructors())
                .filter(constructor -> constructor.getDeclaringClass().equals(FileController.class))
                .count();

        assertEquals(1L, publicConstructorCount);
    }

    @Test
    void shouldReturnBucketList() throws Exception {
        BucketInfo bucketInfo = new BucketInfo();
        bucketInfo.setZoneId("zone-a");
        bucketInfo.setDisplayName("团队文档");
        bucketInfo.setPhysicalName("internal-bucket-private");
        bucketInfo.setDatasourceId("local-fs");
        bucketInfo.setDatasourceName("Local storage");
        bucketInfo.setDatasourceType("FS");
        bucketInfo.setReadOnly(true);
        bucketInfo.setDescription("项目资料");
        bucketInfo.setCreationDate(LocalDateTime.now());

        when(fileService.listBuckets("name", "asc")).thenReturn(List.of(bucketInfo));
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                1L, "admin", true, Set.of("ADMIN"), Set.of(), Set.of(), Map.of()
        ));

        mockMvc.perform(get("/api/file/buckets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("zone-a"))
                .andExpect(jsonPath("$.data[0].zoneId").value("zone-a"))
                .andExpect(jsonPath("$.data[0].displayName").value("团队文档"))
                .andExpect(jsonPath("$.data[0].physicalName").doesNotHaveJsonPath())
                .andExpect(content().string(not(containsString("internal-bucket-private"))))
                .andExpect(jsonPath("$.data[0].datasourceId").value("local-fs"))
                .andExpect(jsonPath("$.data[0].datasourceName").value("Local storage"))
                .andExpect(jsonPath("$.data[0].datasourceType").value("FS"))
                .andExpect(jsonPath("$.data[0].readOnly").value(true))
                .andExpect(jsonPath("$.data[0].description").value("项目资料"));

        BucketInfo publicBucket = controller.listBuckets("name", "asc").getData().get(0);
        assertNotSame(bucketInfo, publicBucket);
        assertNull(publicBucket.getPhysicalName());
        assertEquals("internal-bucket-private", bucketInfo.getPhysicalName());
    }

    @Test
    void shouldReturnLogicalDefaultBucket() throws Exception {
        when(fileService.getDefaultBucket()).thenReturn("zone-a");

        mockMvc.perform(get("/api/file/buckets/default"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("zone-a"));
    }

    @Test
    void shouldReturnBucketStatsSnapshotFields() throws Exception {
        BucketInfo bucketInfo = new BucketInfo();
        bucketInfo.setName("bucket-a");
        bucketInfo.setObjectCount(12L);
        bucketInfo.setTotalSize(345L);
        bucketInfo.setStatsStatus("SUCCESS");
        bucketInfo.setStatsUpdatedAt(LocalDateTime.of(2026, 4, 21, 10, 30));

        when(fileService.listBuckets("name", "asc")).thenReturn(List.of(bucketInfo));
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                1L, "admin", true, Set.of("ADMIN"), Set.of(), Set.of(), Map.of()
        ));

        mockMvc.perform(get("/api/file/buckets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].statsStatus").value("SUCCESS"))
                .andExpect(jsonPath("$.data[0].objectCount").value(12))
                .andExpect(jsonPath("$.data[0].totalSize").value(345))
                .andExpect(jsonPath("$.data[0].statsUpdatedAt").exists());
    }

    @Test
    void shouldSuppressInternalBucketStatsFailureDetails() throws Exception {
        BucketInfo bucket = new BucketInfo();
        bucket.setName("zone-a");
        bucket.setStatsStatus("FAILED");
        bucket.setStatsErrorMessage("Unable to read /private/storage-root with key key-private");
        when(fileService.listBuckets("name", "asc")).thenReturn(List.of(bucket));
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                1L, "admin", true, Set.of("ADMIN"), Set.of(), Set.of(), Map.of()
        ));

        mockMvc.perform(get("/api/file/buckets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].statsStatus").value("FAILED"))
                .andExpect(jsonPath("$.data[0].statsErrorMessage").value("文件区统计暂不可用"))
                .andExpect(content().string(not(containsString("/private/storage-root"))))
                .andExpect(content().string(not(containsString("key-private"))));
        assertEquals("Unable to read /private/storage-root with key key-private", bucket.getStatsErrorMessage());
    }

    @Test
    void shouldTriggerBucketStatsRefresh() throws Exception {
        when(fileService.triggerBucketStatsRefresh()).thenReturn(true);

        mockMvc.perform(post("/api/file/buckets/stats/refresh"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.started").value(true));
    }

    @Test
    void shouldReturnBucketStatsRefreshStatus() throws Exception {
        BucketStatsRefreshStatus refreshStatus = new BucketStatsRefreshStatus();
        refreshStatus.setStatus("RUNNING");
        refreshStatus.setProcessedBuckets(1);
        refreshStatus.setTotalBuckets(3);
        when(fileService.getBucketStatsRefreshStatus()).thenReturn(refreshStatus);

        mockMvc.perform(get("/api/file/buckets/stats/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.processedBuckets").value(1))
                .andExpect(jsonPath("$.data.totalBuckets").value(3));
    }

    @Test
    void shouldSuppressInternalRefreshStatusDetails() throws Exception {
        BucketStatsRefreshStatus refreshStatus = new BucketStatsRefreshStatus();
        refreshStatus.setStatus("FAILED");
        refreshStatus.setMessage("Cannot open /private/storage-root with key key-private");
        when(fileService.getBucketStatsRefreshStatus()).thenReturn(refreshStatus);

        mockMvc.perform(get("/api/file/buckets/stats/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message").value("文件区统计刷新失败"))
                .andExpect(content().string(not(containsString("/private/storage-root"))))
                .andExpect(content().string(not(containsString("key-private"))));
        assertEquals("Cannot open /private/storage-root with key key-private", refreshStatus.getMessage());
    }

    @Test
    void shouldSuppressFailureWhileStartingStatsRefresh() throws Exception {
        when(fileService.triggerBucketStatsRefresh())
                .thenThrow(new IllegalStateException("Cannot open /private/storage-root with key key-private"));

        mockMvc.perform(post("/api/file/buckets/stats/refresh"))
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(content().string(not(containsString("/private/storage-root"))))
                .andExpect(content().string(not(containsString("key-private"))));
    }

    @Test
    void shouldLoadOnlyAuthorizedBuckets() throws Exception {
        BucketInfo allowedA = new BucketInfo();
        allowedA.setName("bucket-a");
        BucketInfo allowedB = new BucketInfo();
        allowedB.setName("bucket-b");
        when(fileService.listBuckets(argThat(buckets ->
                buckets != null
                        && buckets.size() == 2
                        && buckets.contains("bucket-a")
                        && buckets.contains("bucket-b")
        ), eq("name"), eq("asc")))
                .thenReturn(List.of(allowedA, allowedB));
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                2L, "user", false, Set.of("USER"), Set.of(), Set.of(),
                Map.of("bucket-a", Set.of("DOWNLOAD"), "bucket-b", Set.of("DOWNLOAD"))
        ));

        mockMvc.perform(get("/api/file/buckets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].name").value("bucket-a"))
                .andExpect(jsonPath("$.data[1].name").value("bucket-b"));

        verify(fileService).listBuckets(argThat(buckets ->
                buckets != null
                        && buckets.size() == 2
                        && buckets.contains("bucket-a")
                        && buckets.contains("bucket-b")
        ), eq("name"), eq("asc"));
        verify(fileService, never()).listBuckets("name", "asc");
    }

    @Test
    void shouldLoadBucketWhenBucketPermissionEntryExistsWithoutActions() throws Exception {
        BucketInfo allowed = new BucketInfo();
        allowed.setName("bucket-a");
        when(fileService.listBuckets(argThat(buckets ->
                buckets != null
                        && buckets.size() == 1
                        && buckets.contains("bucket-a")
        ), eq("name"), eq("asc")))
                .thenReturn(List.of(allowed));
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                2L, "user", false, Set.of("USER"), Set.of(), Set.of(),
                Map.of("bucket-a", Set.of())
        ));

        mockMvc.perform(get("/api/file/buckets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].name").value("bucket-a"));

        verify(fileService).listBuckets(argThat(buckets ->
                buckets != null
                        && buckets.size() == 1
                        && buckets.contains("bucket-a")
        ), eq("name"), eq("asc"));
        verify(fileService, never()).listBuckets("name", "asc");
    }

    @Test
    void shouldLoadAllBucketsWhenWildcardBucketPermissionExists() throws Exception {
        BucketInfo allowed = new BucketInfo();
        allowed.setName("bucket-a");
        when(fileService.listBuckets("name", "asc")).thenReturn(List.of(allowed));
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                2L, "user", false, Set.of("USER"), Set.of(), Set.of(),
                Map.of("*", Set.of("DOWNLOAD"))
        ));

        mockMvc.perform(get("/api/file/buckets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].name").value("bucket-a"));

        verify(fileService).listBuckets("name", "asc");
        verify(fileService, never()).listBuckets(eq(List.of("bucket-a")), eq("name"), eq("asc"));
    }

    @Test
    void shouldReturnFileListForNonPagedRequest() throws Exception {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setObjectName("docs/readme.txt");
        fileInfo.setFileName("readme.txt");
        fileInfo.setIsFolder(false);

        when(fileService.listFiles("", "", "name", "asc")).thenReturn(List.of(fileInfo));

        mockMvc.perform(get("/api/file/list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].fileName").value("readme.txt"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void shouldNotReturnStorageExceptionDetailsFromFileList(int wrapper) throws Exception {
        String privateDetail = "Cannot open /srv/private-root with credential private-token";
        StorageException storageFailure = new StorageException(privateDetail);
        RuntimeException thrown = switch (wrapper) {
            case 1 -> new RuntimeException("获取文件列表失败: " + privateDetail, storageFailure);
            case 2 -> new IllegalStateException(privateDetail, new RuntimeException(storageFailure));
            default -> storageFailure;
        };
        when(fileService.listFiles("", "zone-a", "name", "asc")).thenThrow(thrown);

        mockMvc.perform(get("/api/file/list").param("bucket", "zone-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("存储操作失败"))
                .andExpect(content().string(not(containsString("/srv/private-root"))))
                .andExpect(content().string(not(containsString("private-token"))));
    }

    @Test
    void shouldReturnUploadConfigForFileOperators() throws Exception {
        when(configService.getAllowedExtensions()).thenReturn(Set.of("txt", "pdf"));
        when(configService.getMaxFileSize()).thenReturn(2048L);

        mockMvc.perform(get("/api/file/upload-config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.maxFileSize").value(2048))
                .andExpect(jsonPath("$.data.allowedExtensions.length()").value(2));

        verify(permissionAssertService).assertApiPermission("API_FILE_OPERATE");
    }

    @Test
    void shouldReturnDownloadResponseHeadersForSingleFile() throws Exception {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setObjectName("docs/readme.txt");
        fileInfo.setFileName("readme.txt");
        fileInfo.setContentType("text/plain");
        fileInfo.setSize(12L);

        when(fileService.getFileInfo("docs/readme.txt", "bucket-a")).thenReturn(fileInfo);
        when(fileService.getFileStream("docs/readme.txt", "bucket-a"))
                .thenReturn(new ByteArrayInputStream("hello world!".getBytes(StandardCharsets.UTF_8)));

        mockMvc.perform(get("/api/file/download")
                        .param("objectName", "docs/readme.txt")
                        .param("bucket", "bucket-a"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"readme.txt\""))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "text/plain"))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 12L));

        verify(fileService).getFileInfo("docs/readme.txt", "bucket-a");
        verify(fileService).getFileStream("docs/readme.txt", "bucket-a");
    }

    @Test
    void shouldSupportRangeDownloadForSingleFile() throws Exception {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setObjectName("docs/readme.txt");
        fileInfo.setFileName("readme.txt");
        fileInfo.setContentType("text/plain");
        fileInfo.setSize(12L);

        when(fileService.getFileInfo("docs/readme.txt", "bucket-a")).thenReturn(fileInfo);
        when(fileService.getFileStream("docs/readme.txt", "bucket-a", 6L, 6L))
                .thenReturn(new ByteArrayInputStream("world!".getBytes(StandardCharsets.UTF_8)));

        mockMvc.perform(get("/api/file/download")
                        .param("objectName", "docs/readme.txt")
                        .param("bucket", "bucket-a")
                        .header(HttpHeaders.RANGE, "bytes=6-11"))
                .andExpect(status().is(HttpStatus.PARTIAL_CONTENT.value()))
                .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 6-11/12"))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 6L))
                .andExpect(content().string("world!"));
    }

    @Test
    void shouldReturnBadRequestWhenObjectNameIsBlank() throws Exception {
        mockMvc.perform(get("/api/file/info").param("objectName", " "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("objectName不能为空"));
    }

    @Test
    void shouldRejectBatchDownloadBeforeStartingStreamWhenSizeExceedsLimit() throws Exception {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setObjectName("docs/readme.txt");
        fileInfo.setFileName("readme.txt");
        fileInfo.setSize(20L);

        when(fileService.resolveBatchArchiveEntries(List.of("docs/readme.txt"), "")).thenReturn(List.of(fileInfo));
        when(configService.getBatchDownloadMaxSize()).thenReturn(10L);

        mockMvc.perform(get("/api/file/batch-download").param("objectNames", "docs/readme.txt"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("批量下载总大小超过限制(10 B)"));

        verify(fileService, never()).downloadResolvedFilesAsZip(eq(List.of(fileInfo)), eq(""), any());
    }

    @Test
    void shouldRecordAuditLogWhenCreateFolderSucceeds() throws Exception {
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                1L, "admin", true, Set.of("ADMIN"), Set.of(), Set.of(), Map.of()
        ));
        mockMvc.perform(get("/api/file/info").param("objectName", "docs/readme.txt"));
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/file/folder")
                        .param("path", "docs/new-folder")
                        .param("bucket", "bucket-a")
                        .param("createTestFile", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(fileService).createFolder("docs/new-folder", "bucket-a", false);
        verify(operationLogService).safeRecord(
                eq("admin"),
                eq("FILE"),
                eq("CREATE_FOLDER"),
                eq("FOLDER"),
                eq("docs/new-folder"),
                eq("docs/new-folder"),
                eq(true),
                eq(null),
                eq("bucket-a"),
                eq("docs/new-folder"),
                any()
        );
    }

    @Test
    void shouldRecordFolderFailureWithoutPrivateStorageDetails() throws Exception {
        when(permissionAssertService.currentSnapshot()).thenReturn(new PermissionSnapshot(
                1L, "admin", true, Set.of("ADMIN"), Set.of(), Set.of(), Map.of()
        ));
        doThrow(new RuntimeException("Cannot open /private/storage-root with key key-private"))
                .when(fileService).createFolder("docs/new-folder", "bucket-a", false);

        mockMvc.perform(post("/api/file/folder")
                        .param("path", "docs/new-folder")
                        .param("bucket", "bucket-a")
                        .param("createTestFile", "false"))
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(content().string(not(containsString("/private/storage-root"))))
                .andExpect(content().string(not(containsString("key-private"))));
        verify(operationLogService).safeRecord(eq("admin"), eq("FILE"), eq("CREATE_FOLDER"), eq("FOLDER"),
                eq("docs/new-folder"), eq("docs/new-folder"), eq(false), eq("创建文件夹失败"),
                eq("bucket-a"), eq("docs/new-folder"), any());
    }

    @Test
    void shouldPreviewTransferThroughUnifiedService() throws Exception {
        FileTransferPreviewResponse response = new FileTransferPreviewResponse();
        response.setValid(true);
        when(fileTransferService.preview(any())).thenReturn(response);

        mockMvc.perform(post("/api/file/transfer/preview")
                        .contentType("application/json")
                        .content("{\"operation\":\"COPY\",\"bucket\":\"bucket-a\",\"sources\":[\"docs/readme.txt\"],\"targetFolder\":\"archive/\",\"conflictPolicy\":\"ASK\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true));

        verify(permissionAssertService).assertApiPermission("API_FILE_OPERATE");
        verify(permissionAssertService).assertBucketPermission("bucket-a", BucketAction.BATCH);
    }

    @Test
    void shouldExecuteTransferThroughUnifiedService() throws Exception {
        FileTransferExecuteResponse response = new FileTransferExecuteResponse();
        response.setSuccessCount(1);
        when(fileTransferService.execute(any())).thenReturn(response);

        mockMvc.perform(post("/api/file/transfer/execute")
                        .contentType("application/json")
                        .content("{\"operation\":\"MOVE\",\"bucket\":\"bucket-a\",\"sources\":[\"docs/readme.txt\"],\"targetFolder\":\"archive/\",\"conflictPolicy\":\"OVERWRITE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.successCount").value(1));

        verify(permissionAssertService).assertApiPermission("API_FILE_OPERATE");
        verify(permissionAssertService).assertBucketPermission("bucket-a", BucketAction.BATCH);
    }

    @Test
    void shouldRejectTransferPreviewWhenBucketIsBlankAndSourcesMissing() throws Exception {
        doThrow(new IllegalArgumentException("sources不能为空")).when(fileTransferService).preview(any());

        mockMvc.perform(post("/api/file/transfer/preview")
                        .contentType("application/json")
                        .content("{\"operation\":\"COPY\",\"bucket\":\" \",\"sources\":[],\"targetFolder\":\"archive/\",\"conflictPolicy\":\"ASK\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void shouldRenamePathThroughFileService() throws Exception {
        FileRenameResponse response = new FileRenameResponse();
        response.setSourcePath("docs/source.txt");
        response.setTargetPath("docs/renamed.txt");
        when(fileService.rename("docs/source.txt", "renamed.txt", "bucket-a", "OVERWRITE")).thenReturn(response);

        mockMvc.perform(post("/api/file/rename")
                        .contentType("application/json")
                        .content("{\"bucket\":\"bucket-a\",\"sourcePath\":\"docs/source.txt\",\"targetName\":\"renamed.txt\",\"conflictPolicy\":\"OVERWRITE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targetPath").value("docs/renamed.txt"));
    }
}
