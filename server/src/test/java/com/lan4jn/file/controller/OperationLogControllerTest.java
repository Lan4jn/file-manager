package com.lan4jn.file.controller;

import com.lan4jn.file.common.GlobalExceptionHandler;
import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.service.OperationLogService;
import com.lan4jn.file.service.PermissionAssertService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OperationLogControllerTest {

    @Test
    void shouldSuppressHistoricalFolderErrorDetailsWithoutChangingTheAuditRow() throws Exception {
        String detail = "Cannot open /srv/private-storage using secret-private";
        OperationLog row = new OperationLog();
        row.setId(31L);
        row.setOperatorUsername("alice");
        row.setModule("FILE");
        row.setAction("CREATE_FOLDER");
        row.setBucketName("zone-a");
        row.setObjectName("docs/logical-folder");
        row.setSuccess(false);
        row.setErrorMessage(detail);
        OperationLogService logs = mock(OperationLogService.class);
        PermissionAssertService permission = mock(PermissionAssertService.class);
        when(logs.query("alice", "FILE", "CREATE_FOLDER", false, null, null, 2, 10))
                .thenReturn(new PageResult<>(List.of(row), 14, 2, 10));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new OperationLogController(logs, permission)).build();

        mockMvc.perform(get("/api/audit-logs").param("username", "alice").param("module", "FILE")
                        .param("action", "CREATE_FOLDER").param("success", "false").param("page", "2").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(14))
                .andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.pages").value(2))
                .andExpect(jsonPath("$.data.items[0].id").value(31))
                .andExpect(jsonPath("$.data.items[0].action").value("CREATE_FOLDER"))
                .andExpect(jsonPath("$.data.items[0].bucketName").value("zone-a"))
                .andExpect(jsonPath("$.data.items[0].objectName").value("docs/logical-folder"))
                .andExpect(jsonPath("$.data.items[0].success").value(false))
                .andExpect(jsonPath("$.data.items[0].errorMessage").value("创建文件夹失败"))
                .andExpect(content().string(not(containsString("/srv/private-storage"))))
                .andExpect(content().string(not(containsString("secret-private"))));
        assertEquals(detail, row.getErrorMessage());
    }

    @Test
    void shouldDeclareAuditLogReadPermissionCode() throws Exception {
        Class<?> permissionCodesClass = Class.forName("com.lan4jn.file.rbac.PermissionCodes");
        Field field = permissionCodesClass.getDeclaredField("API_AUDIT_LOG_READ");
        assertNotNull(field);
    }

    @Test
    void shouldExposeAuditLogQueryEndpointContractAndProtectIt() throws Exception {
        if (!Files.exists(Paths.get("src/main/java/com/lan4jn/file/controller/OperationLogController.java"))) {
            fail("缺少 OperationLogController.java");
        }

        Class<?> controllerClass = Class.forName("com.lan4jn.file.controller.OperationLogController");
        RequestMapping classMapping = controllerClass.getAnnotation(RequestMapping.class);
        assertNotNull(classMapping);
        assertTrue(Arrays.asList(classMapping.value()).contains("/api/audit-logs"));

        Method queryMethod = Arrays.stream(controllerClass.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(GetMapping.class))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少 GET 查询接口"));
        assertNotNull(queryMethod);

        Constructor<?> constructor = controllerClass.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        PermissionAssertService permissionAssertService = null;
        for (int i = 0; i < constructor.getParameterCount(); i++) {
            Class<?> parameterType = constructor.getParameterTypes()[i];
            args[i] = mock(parameterType);
            if (PermissionAssertService.class.equals(parameterType)) {
                permissionAssertService = (PermissionAssertService) args[i];
            }
        }
        assertNotNull(permissionAssertService);

        Object controller = constructor.newInstance(args);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        try {
            mockMvc.perform(get("/api/audit-logs"));
        } catch (Exception ignored) {
        }

        verify(permissionAssertService).assertApiPermission("API_AUDIT_LOG_READ");
    }
}
