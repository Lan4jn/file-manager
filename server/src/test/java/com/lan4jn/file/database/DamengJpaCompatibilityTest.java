package com.lan4jn.file.database;

import com.lan4jn.file.entity.StorageObjectEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Operation;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;
import com.lan4jn.file.entity.StorageZoneReplicaEntity;
import com.lan4jn.file.entity.TransferArchiveTask;
import com.lan4jn.file.entity.User;
import com.lan4jn.file.model.OperationLog;
import com.lan4jn.file.model.UserShareMessage;
import com.lan4jn.file.repository.StorageObjectRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "DM_TEST_ENABLED", matches = "(?i)true")
class DamengJpaCompatibilityTest {

    @DynamicPropertySource
    static void configureDameng(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.driver-class-name", () -> "dm.jdbc.driver.DmDriver");
        registry.add("spring.datasource.url", () -> requiredEnvironment("DM_TEST_URL"));
        registry.add("spring.datasource.username", () -> requiredEnvironment("DM_TEST_USERNAME"));
        registry.add("spring.datasource.password", () -> requiredEnvironment("DM_TEST_PASSWORD"));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.DmDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> environment("DM_TEST_DDL_AUTO", "create-drop"));
    }

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private StorageObjectRepository storageObjects;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void shouldCreateDatasourceZoneSchemaOnDm8() {
        assertEquals(List.of("CONFIG_JSON", "CREATE_TIME", "DESCRIPTION", "ENABLED", "ID", "IS_DEFAULT", "NAME",
                        "READ_ONLY", "TYPE", "UPDATE_TIME"),
                columnNames("STORAGE_DATASOURCE"));
        assertEquals(List.of("CREATE_TIME", "DATASOURCE_ID", "DESCRIPTION", "ID", "NAME", "PHYSICAL_NAME", "READ_ONLY",
                        "STATUS", "UPDATE_TIME"),
                columnNames("STORAGE_ZONE"));
        assertEquals(List.of("BUCKET_NAME", "CREATE_TIME", "DATASOURCE_ID", "PHYSICAL_NAME", "STATUS", "UPDATE_TIME"),
                columnNames("STORAGE_BUCKET"));
        assertEquals(List.of("NAME"), uniqueColumns("UK_STORAGE_DATASOURCE_NAME"));
        assertEquals(List.of("DATASOURCE_ID", "PHYSICAL_NAME"), uniqueColumns("UK_STORAGE_ZONE_DS_PHYSICAL"));
        assertEquals(List.of("DATASOURCE_ID", "NAME"), uniqueColumns("UK_STORAGE_ZONE_DS_NAME"));
        assertEquals(List.of("DATASOURCE_ID", "STATUS"), jdbc.queryForList(
                "select upper(column_name) from user_ind_columns where upper(index_name) = ? order by column_position",
                String.class, "IDX_STORAGE_ZONE_DATASOURCE"));
    }

    @Test
    void shouldCreateReplicationSchemaOnDm8() {
        assertEquals(List.of("CREATE_TIME", "ENABLED", "ID", "LAST_ERROR", "LAST_SYNCED_AT", "LAST_VERIFIED_AT",
                        "PRIORITY", "RECOVERY_INCOMPLETE", "REPLICA_DATASOURCE_ID", "REPLICA_PHYSICAL_NAME", "SYNC_MODE",
                        "UPDATE_TIME", "ZONE_ID"),
                columnNames("STORAGE_ZONE_REPLICA"));
        assertEquals(List.of("CREATE_TIME", "EXPECTED_SHA256", "EXPECTED_SIZE", "ID", "LAST_ERROR", "MAX_RETRIES",
                        "NEXT_RETRY_AT", "OBJECT_KEY", "OPERATION", "REPLICA_ID", "RETRY_COUNT", "STATUS", "TARGET_KEY",
                        "UPDATE_TIME", "ZONE_ID"),
                columnNames("STORAGE_REPLICATION_TASK"));
        assertEquals(List.of("ZONE_ID", "REPLICA_DATASOURCE_ID"), uniqueColumns("UK_ZONE_REPLICA_DS"));
        assertEquals(List.of("ZONE_ID", "ENABLED", "PRIORITY"), indexColumns("IDX_ZONE_REPLICA_ZONE"));
        assertEquals(List.of("STATUS", "NEXT_RETRY_AT", "CREATE_TIME"), indexColumns("IDX_REPL_TASK_DISPATCH"));
        assertEquals(List.of("ZONE_ID", "OBJECT_KEY", "STATUS"), indexColumns("IDX_REPL_TASK_ZONE_KEY"));
        assertEquals(List.of("REPLICA_ID", "STATUS"), indexColumns("IDX_REPL_TASK_REPLICA"));
    }

    @Test
    void shouldStoreLongUnicodeTaskKeyAndApplyDatabaseDefaultsOnDm8() {
        String zoneId = "z".repeat(128);
        String replicaId = UUID.randomUUID().toString();
        jdbc.update("insert into storage_zone_replica (id, zone_id, replica_datasource_id, replica_physical_name, sync_mode)"
                + " values (?, ?, ?, ?, ?)", replicaId, zoneId, "source-a", "photos", "ASYNC");
        var replica = entityManager.find(StorageZoneReplicaEntity.class, replicaId);
        assertTrue(replica.isEnabled());
        assertFalse(replica.isRecoveryIncomplete());
        assertEquals(100, replica.getPriority());
        assertEquals(StorageZoneReplicaEntity.SyncMode.ASYNC, replica.getSyncMode());

        // This mixed Unicode/ASCII key is exactly 1000 bytes in UTF-8, DM8's VARCHAR(1000) byte-mode limit.
        String objectKey = "目录/" + "文".repeat(330) + "xyz";
        String taskId = UUID.randomUUID().toString();
        jdbc.update("insert into storage_replication_task (id, zone_id, replica_id, operation, object_key, status)"
                + " values (?, ?, ?, ?, ?, ?)", taskId, zoneId, replicaId, "PUT", objectKey, "PENDING");
        var task = entityManager.find(StorageReplicationTaskEntity.class, taskId);
        assertEquals(objectKey, task.getObjectKey());
        assertEquals(Operation.PUT, task.getOperation());
        assertEquals(Status.PENDING, task.getStatus());
        assertEquals(0, task.getRetryCount());
        assertEquals(8, task.getMaxRetries());
        assertEquals(taskId, jdbc.queryForObject("select id from storage_replication_task"
                + " where zone_id = ? and object_key = ? and status = ?", String.class, zoneId, objectKey, "PENDING"));
    }

    private List<String> indexColumns(String index) {
        return jdbc.queryForList("select upper(column_name) from user_ind_columns"
                + " where upper(index_name) = ? order by column_position", String.class, index);
    }

    private List<String> columnNames(String table) {
        return jdbc.queryForList("select upper(column_name) from user_tab_columns where upper(table_name) = ? order by 1",
                String.class, table);
    }

    private List<String> uniqueColumns(String constraint) {
        return jdbc.queryForList("select upper(cols.column_name) from user_cons_columns cols"
                + " join user_constraints uc on uc.constraint_name = cols.constraint_name"
                + " and uc.table_name = cols.table_name"
                + " where upper(cols.constraint_name) = ? and uc.constraint_type = 'U' order by cols.position",
                String.class, constraint);
    }

    @Test
    void shouldQueryTrashPageExpirationAndReferencesOnDm8() {
        String bucket = "dm-trash-" + UUID.randomUUID();
        String blob = UUID.randomUUID().toString();
        String batch = UUID.randomUUID().toString();
        var first = storageRow(bucket, "__trash__/first", "a/FILE_A", "TRASHED", blob, batch, 1L, 11L);
        var latest = storageRow(bucket, "__trash__/latest", "b/file_b", "TRASHED", blob, batch, 2L, 12L);
        var live = storageRow(bucket, "live/file", null, "ACTIVE", blob, null, null, null);
        storageObjects.saveAllAndFlush(List.of(first, latest, live));
        entityManager.clear();

        var page = storageObjects.findTrashPage("TRASHED", List.of(bucket), "FILE_",
                PageRequest.of(0, 1, Sort.by(Sort.Direction.DESC, "deletedAt", "id")));
        assertEquals(2L, page.getTotalElements());
        assertEquals(latest.getId(), page.getContent().get(0).getId());
        assertEquals(batch, page.getContent().get(0).getTrashBatchId());
        assertEquals(3L, storageObjects.countByBlobId(blob));
        var expired = storageObjects.findAllByStatusAndExpireAtLessThanEqual("TRASHED", 11L);
        assertTrue(expired.stream().anyMatch(row -> first.getId().equals(row.getId())));
        assertTrue(expired.stream().noneMatch(row -> latest.getId().equals(row.getId())));
    }

    private static StorageObjectEntity storageRow(String bucket, String key, String original, String status,
                                                   String blob, String batch, Long deletedAt, Long expireAt) {
        StorageObjectEntity row = new StorageObjectEntity();
        row.setBucketName(bucket);
        row.setObjectKey(key);
        row.setOriginalKey(original);
        row.setStatus(status);
        row.setBlobId(blob);
        row.setTrashBatchId(batch);
        row.setDeletedAt(deletedAt);
        row.setExpireAt(expireAt);
        return row;
    }

    @Test
    void shouldPersistIdentityBooleanTimestampAndClobFields() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            String productName = connection.getMetaData().getDatabaseProductName();
            assertTrue(productName.toUpperCase().contains("DM"), productName);
        }

        User user = new User();
        user.setUsername("dm-test-" + System.nanoTime());
        user.setPassword("encoded-password");
        user.setEnabled(true);
        user.setCreateTime(System.currentTimeMillis());
        entityManager.persistAndFlush(user);

        TransferArchiveTask task = new TransferArchiveTask();
        task.setTaskType("BATCH");
        task.setScene("FILE");
        task.setStatus("PENDING");
        task.setStage("QUEUED");
        task.setOwnerUsername(user.getUsername());
        task.setBucketName("bucket-a");
        task.setSourceDescriptor("x".repeat(3500));
        task.setErrorMessage("e".repeat(1500));
        task.setCreateTime(System.currentTimeMillis());
        entityManager.persistAndFlush(task);

        OperationLog operationLog = new OperationLog();
        operationLog.setOperatorUsername(user.getUsername());
        operationLog.setSuccess(true);
        operationLog.setDetailJson("{\"detail\":\"" + "d".repeat(1500) + "\"}");
        operationLog.setCreateTime(LocalDateTime.now());
        entityManager.persistAndFlush(operationLog);

        UserShareMessage message = new UserShareMessage();
        message.setRecipientUserId(user.getId());
        message.setMessageType("FEEDBACK");
        message.setBody("b".repeat(1500));
        message.setRead(false);
        message.setDeleted(false);
        message.setCreateTime(LocalDateTime.now());
        entityManager.persistAndFlush(message);

        entityManager.clear();
        TransferArchiveTask storedTask = entityManager.find(TransferArchiveTask.class, task.getId());
        User storedUser = entityManager.find(User.class, user.getId());
        OperationLog storedLog = entityManager.find(OperationLog.class, operationLog.getId());
        UserShareMessage storedMessage = entityManager.find(UserShareMessage.class, message.getId());

        assertNotNull(storedTask);
        assertEquals(3500, storedTask.getSourceDescriptor().length());
        assertEquals(Boolean.TRUE, storedUser.getEnabled());
        assertEquals(operationLog.getDetailJson(), storedLog.getDetailJson());
        assertEquals(message.getBody(), storedMessage.getBody());
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalStateException("缺少达梦测试环境变量: " + name);
        }
        return value.trim();
    }

    private static String environment(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }
}
