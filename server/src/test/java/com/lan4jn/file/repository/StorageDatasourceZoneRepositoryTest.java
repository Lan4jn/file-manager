package com.lan4jn.file.repository;

import com.lan4jn.file.config.StorageSqliteDialect;
import com.lan4jn.file.entity.StorageDatasourceEntity;
import com.lan4jn.file.entity.StorageZoneEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(showSql = false)
@ContextConfiguration(classes = StorageDatasourceZoneRepositoryTest.JpaConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext
class StorageDatasourceZoneRepositoryTest {

    @TempDir
    static Path databaseDirectory;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private StorageDatasourceRepository datasources;

    @Autowired
    private StorageZoneRepository zones;

    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = StorageDatasourceEntity.class)
    @EnableJpaRepositories(basePackageClasses = StorageDatasourceRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {StorageDatasourceRepository.class, StorageZoneRepository.class}))
    static class JpaConfig {
    }

    @DynamicPropertySource
    static void useTemporarySqlite(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + databaseDirectory.resolve("storage-zones.db"));
        registry.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        registry.add("spring.jpa.database-platform", StorageSqliteDialect.class::getName);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "update");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @Test
    void createsStorageTablesAndNamedIndexesOnSqliteUpdate() {
        assertThat(columns("storage_datasource")).containsExactlyInAnyOrder("id", "name", "type", "config_json",
                "read_only", "enabled", "is_default", "description", "create_time", "update_time");
        assertThat(columns("storage_zone")).containsExactlyInAnyOrder("id", "datasource_id", "name", "physical_name",
                "description", "read_only", "status", "create_time", "update_time");
        assertThat(stringColumns("storage_datasource")).containsExactlyInAnyOrder("id:varchar(64)",
                "name:varchar(128)", "type:varchar(32)", "config_json:varchar(4000)", "description:varchar(500)");
        assertThat(stringColumns("storage_zone")).containsExactlyInAnyOrder("id:varchar(128)",
                "datasource_id:varchar(64)", "name:varchar(128)", "physical_name:varchar(255)",
                "description:varchar(500)", "status:varchar(32)");
        assertThat(requiredColumns("storage_datasource")).containsExactlyInAnyOrder("id", "name", "type",
                "config_json", "read_only", "enabled", "is_default");
        assertThat(requiredColumns("storage_zone")).containsExactlyInAnyOrder("id", "datasource_id", "name",
                "physical_name", "read_only", "status");
        assertThat(primaryKeyColumns("storage_datasource")).containsExactly("id");
        assertThat(primaryKeyColumns("storage_zone")).containsExactly("id");
        assertThat(indexColumns("uk_storage_datasource_name")).containsExactly("name");
        assertThat(indexColumns("uk_storage_zone_ds_physical")).containsExactly("datasource_id", "physical_name");
        assertThat(indexColumns("uk_storage_zone_ds_name")).containsExactly("datasource_id", "name");
        assertThat(indexColumns("idx_storage_zone_datasource")).containsExactly("datasource_id", "status");
        assertThat(jdbc.queryForObject("select \"unique\" from pragma_index_list(?) where name = ?", Integer.class,
                "storage_zone", "idx_storage_zone_datasource")).isZero();
    }

    @Test
    void persistsDatasourceAndZoneWithAssignedIds() {
        StorageDatasourceEntity source = new StorageDatasourceEntity();
        source.setId("assigned-source");
        source.setName("photos-source");
        source.setType("LOCAL_ENCRYPTED");
        source.setConfigJson("{\"location\":\"photos\"}");
        source.setReadOnly(true);
        source.setEnabled(true);
        source.setDefaultSource(true);
        source.setDescription("Storage root");
        source.setCreateTime(101L);
        source.setUpdateTime(102L);
        datasources.saveAndFlush(source);

        StorageZoneEntity zone = new StorageZoneEntity();
        zone.setId("assigned-zone");
        zone.setDatasourceId(source.getId());
        zone.setName("photos-zone");
        zone.setPhysicalName("pictures");
        zone.setDescription("Photo directory");
        zone.setReadOnly(true);
        zone.setStatus("DISABLED");
        zone.setCreateTime(201L);
        zone.setUpdateTime(202L);
        zones.saveAndFlush(zone);
        entityManager.clear();

        assertThat(datasources.findById("assigned-source")).hasValueSatisfying(stored -> {
            assertThat(stored.getName()).isEqualTo("photos-source");
            assertThat(stored.getType()).isEqualTo("LOCAL_ENCRYPTED");
            assertThat(stored.getConfigJson()).isEqualTo("{\"location\":\"photos\"}");
            assertThat(stored.isReadOnly()).isTrue();
            assertThat(stored.isEnabled()).isTrue();
            assertThat(stored.isDefaultSource()).isTrue();
            assertThat(stored.getDescription()).isEqualTo("Storage root");
            assertThat(stored.getCreateTime()).isEqualTo(101L);
            assertThat(stored.getUpdateTime()).isEqualTo(102L);
        });
        assertThat(zones.findById("assigned-zone")).hasValueSatisfying(stored -> {
            assertThat(stored.getDatasourceId()).isEqualTo("assigned-source");
            assertThat(stored.getName()).isEqualTo("photos-zone");
            assertThat(stored.getPhysicalName()).isEqualTo("pictures");
            assertThat(stored.getDescription()).isEqualTo("Photo directory");
            assertThat(stored.isReadOnly()).isTrue();
            assertThat(stored.getStatus()).isEqualTo("DISABLED");
            assertThat(stored.getCreateTime()).isEqualTo(201L);
            assertThat(stored.getUpdateTime()).isEqualTo(202L);
        });
    }

    @Test
    void rejectsDuplicateDatasourceNames() {
        insertDatasource("source-a", "same-source-name");

        assertUniqueViolation(() -> insertDatasource("source-b", "same-source-name"));
    }

    @Test
    void rejectsDuplicatePhysicalNamesWithinOneDatasource() {
        insertDatasource("source-a", "source-a");
        insertZone("zone-a", "source-a", "photos", "physical-dir");

        assertUniqueViolation(() -> insertZone("zone-b", "source-a", "different-name", "physical-dir"));
    }

    @Test
    void rejectsDuplicateZoneNamesWithinOneDatasource() {
        insertDatasource("source-a", "source-a");
        insertZone("zone-a", "source-a", "photos", "physical-dir");

        assertUniqueViolation(() -> insertZone("zone-b", "source-a", "photos", "different-dir"));
    }

    @Test
    void permitsSameZoneAndPhysicalNamesAcrossDatasources() {
        insertDatasource("source-a", "source-a");
        insertDatasource("source-b", "source-b");
        insertZone("zone-a", "source-a", "photos", "physical-dir");
        insertZone("zone-b", "source-b", "photos", "physical-dir");

        assertThat(jdbc.queryForList("select datasource_id from storage_zone order by datasource_id", String.class))
                .containsExactly("source-a", "source-b");
    }

    @Test
    void rejectsDuplicateReplicaDatasourceWithinOneZone() {
        String insertReplica = "insert into storage_zone_replica"
                + " (id, zone_id, replica_datasource_id, replica_physical_name, sync_mode) values (?, ?, ?, ?, 'ASYNC')";
        jdbc.update(insertReplica, "replica-a", "zone-a", "source-a", "photos");
        jdbc.update(insertReplica, "replica-b", "zone-a", "source-b", "more-photos");
        jdbc.update(insertReplica, "replica-c", "zone-b", "source-a", "videos");

        assertUniqueViolation(() -> jdbc.update(insertReplica, "replica-d", "zone-a", "source-a", "other-photos"));
        assertThat(indexColumns("uk_zone_replica_ds")).containsExactly("zone_id", "replica_datasource_id");
    }

    private List<String> columns(String table) {
        return jdbc.queryForList("select name from pragma_table_info(?)", String.class, table);
    }

    private List<String> stringColumns(String table) {
        return jdbc.queryForList("select name || ':' || lower(type) from pragma_table_info(?)"
                + " where lower(type) like 'varchar(%'", String.class, table);
    }

    private List<String> requiredColumns(String table) {
        return jdbc.queryForList("select name from pragma_table_info(?) where \"notnull\" = 1", String.class, table);
    }

    private List<String> primaryKeyColumns(String table) {
        return jdbc.queryForList("select name from pragma_table_info(?) where pk > 0 order by pk", String.class, table);
    }

    private List<String> indexColumns(String indexName) {
        return jdbc.query("pragma index_info(" + indexName + ")", (row, index) -> row.getString("name"));
    }

    private void insertDatasource(String id, String name) {
        jdbc.update("insert into storage_datasource (id, name, type, config_json, read_only, enabled, is_default)"
                + " values (?, ?, 'FS', '{}', false, true, false)", id, name);
    }

    private void insertZone(String id, String datasourceId, String name, String physicalName) {
        jdbc.update("insert into storage_zone (id, datasource_id, name, physical_name, read_only, status)"
                + " values (?, ?, ?, ?, false, 'ACTIVE')", id, datasourceId, name, physicalName);
    }

    private static void assertUniqueViolation(Runnable insert) {
        assertThatThrownBy(insert::run).hasRootCauseInstanceOf(SQLiteException.class)
                .rootCause().isInstanceOfSatisfying(SQLiteException.class,
                        cause -> assertThat(cause.getResultCode()).isEqualTo(SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE));
    }
}
