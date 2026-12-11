package com.lan4jn.file.controller;

import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.config.JwtAuthenticationFilter;
import com.lan4jn.file.config.SecurityConfig;
import com.lan4jn.file.config.Sha512PasswordEncoder;
import com.lan4jn.file.dto.TrashItemDTO;
import com.lan4jn.file.dto.TrashRestoreConflict;
import com.lan4jn.file.dto.TrashRestoreResponse;
import com.lan4jn.file.dto.TrashStatusDTO;
import com.lan4jn.file.service.BearerIdentityService;
import com.lan4jn.file.service.StorageTrashService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.User;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(TrashController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, Sha512PasswordEncoder.class})
class TrashControllerTest {

    private static final String TRASH = "/api/trash";
    private static final String ID = "0c068b12-6a11-4b01-b2fb-8b0c973b41e6";
    private static final String BUCKET = "bucket-a";
    private static final String KEY = "docs/report.txt";
    private static final String TOKEN = "test-trash-token";
    private static final String IDS = "\"ids\":[\"" + ID + "\"]";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private StorageTrashService trashService;

    @MockBean
    private BearerIdentityService bearerIdentityService;

    @BeforeEach
    void authenticateTestToken() {
        when(bearerIdentityService.resolve(TOKEN))
                .thenReturn(User.withUsername("member").password("unused").roles("USER").build());
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "list", "restore", "purge", "empty"})
    void shouldRejectUnauthenticatedRequests(String endpoint) throws Exception {
        boolean read = endpoint.equals("status") || endpoint.equals("list");
        mockMvc.perform(read ? get(TRASH + "/" + endpoint) : post(TRASH + "/" + endpoint))
                .andExpect(status().isForbidden());

        verifyNoInteractions(trashService);
    }

    @Test
    void shouldReturnUnsupportedStatusWithZeroCountersForAuthenticatedRequest() throws Exception {
        when(trashService.getStatus()).thenReturn(new TrashStatusDTO(false, "minio", 0, 0, 0, 0));

        mockMvc.perform(authenticated(get(TRASH + "/status")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.supported").value(false))
                .andExpect(jsonPath("$.data.providerType").value("minio"))
                .andExpect(jsonPath("$.data.retentionDays").value(0))
                .andExpect(jsonPath("$.data.itemCount").value(0))
                .andExpect(jsonPath("$.data.totalPlainSize").value(0))
                .andExpect(jsonPath("$.data.totalStoredSize").value(0));
    }

    @Test
    void shouldReturnPageResultWithFiltersAndOneBasedPage() throws Exception {
        String sha256 = "7987dd5cafd95b266cb1dc61cff67c6cadbb80d766dfdce716c6d96566d9d066";
        TrashItemDTO item = new TrashItemDTO(ID, BUCKET, KEY, "report.txt", false, 48, 96, sha256,
                Instant.parse("2026-05-15T08:30:00Z"), Instant.parse("2026-06-14T08:30:00Z"), "member",
                "Team files", "local-fs", "Local storage");
        when(trashService.listItems(BUCKET, "report", 2, 10)).thenReturn(new PageResult<>(List.of(item), 11, 2, 10));

        mockMvc.perform(authenticated(get(TRASH + "/list")
                        .param("bucket", BUCKET).param("keyword", "report").param("page", "2").param("size", "10")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.items[0].id").value(ID))
                .andExpect(jsonPath("$.data.items[0].bucketName").value(BUCKET))
                .andExpect(jsonPath("$.data.items[0].zoneName").value("Team files"))
                .andExpect(jsonPath("$.data.items[0].datasourceId").value("local-fs"))
                .andExpect(jsonPath("$.data.items[0].datasourceName").value("Local storage"))
                .andExpect(jsonPath("$.data.items[0].originalKey").value(KEY))
                .andExpect(jsonPath("$.data.items[0].fileName").value("report.txt"))
                .andExpect(jsonPath("$.data.items[0].folder").value(false))
                .andExpect(jsonPath("$.data.items[0].plainSize").value(48))
                .andExpect(jsonPath("$.data.items[0].storedSize").value(96))
                .andExpect(jsonPath("$.data.items[0].sha256").value(sha256))
                .andExpect(jsonPath("$.data.items[0].deletedAt").value("2026-05-15T08:30:00Z"))
                .andExpect(jsonPath("$.data.items[0].expireAt").value("2026-06-14T08:30:00Z"))
                .andExpect(jsonPath("$.data.items[0].deletedBy").value("member"))
                .andExpect(jsonPath("$.data.total").value(11))
                .andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.size").value(10))
                .andExpect(jsonPath("$.data.pages").value(2));
    }

    @Test
    void shouldUseDefaultPageAndSizeWithoutFilters() throws Exception {
        when(trashService.listItems(null, null, 1, 20)).thenReturn(new PageResult<>(List.of(), 0, 1, 20));

        mockMvc.perform(authenticated(get(TRASH + "/list")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.size").value(20));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"ASK"})
    void shouldReturnStructuredConflictsWithoutRestoringForAsk(String policy) throws Exception {
        when(trashService.restoreItems(List.of(ID), policy))
                .thenReturn(new TrashRestoreResponse(0, List.of(new TrashRestoreConflict(ID, BUCKET, KEY)), List.of()));
        String policyProperty = policy == null ? "" : ",\"conflictPolicy\":\"" + policy + "\"";

        mockMvc.perform(trashPost("restore", "{" + IDS + policyProperty + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.restoredCount").value(0))
                .andExpect(jsonPath("$.data.restoredKeys").isEmpty())
                .andExpect(jsonPath("$.data.conflicts[0].id").value(ID))
                .andExpect(jsonPath("$.data.conflicts[0].bucketName").value(BUCKET))
                .andExpect(jsonPath("$.data.conflicts[0].originalKey").value(KEY));
    }

    @ParameterizedTest
    @CsvSource({"RENAME,docs/report (1).txt", "OVERWRITE,docs/report.txt"})
    void shouldReturnRestoredKeysForExplicitConflictPolicy(String policy, String restoredKey) throws Exception {
        when(trashService.restoreItems(List.of(ID), policy))
                .thenReturn(new TrashRestoreResponse(1, List.of(), List.of(restoredKey)));

        mockMvc.perform(trashPost("restore", "{" + IDS + ",\"conflictPolicy\":\"" + policy + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.restoredCount").value(1))
                .andExpect(jsonPath("$.data.restoredKeys[0]").value(restoredKey))
                .andExpect(jsonPath("$.data.conflicts").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"IGNORE,\"IGNORE\"", "2,2"})
    void shouldExposeBadRequestWhenServiceRejectsUnknownOrNumericPolicy(String policy, String jsonPolicy) throws Exception {
        when(trashService.restoreItems(List.of(ID), policy)).thenThrow(new IllegalArgumentException("conflictPolicy不支持"));

        mockMvc.perform(trashPost("restore", "{" + IDS + ",\"conflictPolicy\":" + jsonPolicy + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("conflictPolicy不支持"));
    }

    @Test
    void shouldReturnPurgedCountForSelectedIds() throws Exception {
        when(trashService.purgeItems(List.of(ID))).thenReturn(Map.of("purgedCount", 1));

        mockMvc.perform(trashPost("purge", "{" + IDS + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.purgedCount").value(1));
    }

    @Test
    void shouldReturnPurgedCountForSpecifiedBucket() throws Exception {
        when(trashService.emptyTrash(BUCKET)).thenReturn(Map.of("purgedCount", 2));

        mockMvc.perform(trashPost("empty", "{\"bucket\":\"" + BUCKET + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.purgedCount").value(2));
    }

    @Test
    void shouldEmptyAccessibleTrashWhenBucketIsOmitted() throws Exception {
        when(trashService.emptyTrash(null)).thenReturn(Map.of("purgedCount", 3));

        mockMvc.perform(trashPost("empty", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.purgedCount").value(3));
    }

    @ParameterizedTest
    @ValueSource(strings = {"restore", "purge", "empty"})
    void shouldRejectMissingRequestBodies(String endpoint) throws Exception {
        mockMvc.perform(authenticated(post(TRASH + "/" + endpoint).contentType(MediaType.APPLICATION_JSON)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请求体格式错误"));

        verifyNoInteractions(trashService);
    }

    @Test
    void shouldRejectNonArrayIdsBeforeCallingService() throws Exception {
        mockMvc.perform(trashPost("purge", "{\"ids\":\"" + ID + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请求体格式错误"));

        verifyNoInteractions(trashService);
    }

    @Test
    void shouldReturnBadRequestWhenServiceRejectsEmptyIds() throws Exception {
        when(trashService.purgeItems(List.of())).thenThrow(new IllegalArgumentException("ids不能为空"));

        mockMvc.perform(trashPost("purge", "{\"ids\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("ids不能为空"));
    }

    @Test
    void shouldReturnForbiddenResultWhenServiceDeniesBucketAccess() throws Exception {
        when(trashService.emptyTrash(BUCKET)).thenThrow(new SecurityException("无权清空此存储桶"));

        mockMvc.perform(trashPost("empty", "{\"bucket\":\"" + BUCKET + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.message").value("无权清空此存储桶"));
    }

    private static MockHttpServletRequestBuilder trashPost(String endpoint, String body) {
        return authenticated(post(TRASH + "/" + endpoint).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static MockHttpServletRequestBuilder authenticated(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN);
    }
}
