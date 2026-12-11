package com.lan4jn.file.tools;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class SqliteToDamengMigrationTest {

    @Test
    void shouldMakeReplicaMatchMasterAndRemoveExtraRows() throws Exception {
        try (Connection master = DriverManager.getConnection("jdbc:sqlite::memory:");
             Connection replica = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            createConfigTable(master);
            createConfigTable(replica);

            execute(master, "insert into sys_config(id, config_key, config_value) values (1, 'mode', 'master')");
            execute(master, "insert into sys_config(id, config_key, config_value) values (2, 'limit', '100')");
            execute(replica, "insert into sys_config(id, config_key, config_value) values (1, 'mode', 'replica')");
            execute(replica, "insert into sys_config(id, config_key, config_value) values (3, 'extra', 'remove-me')");

            replica.setAutoCommit(false);
            SqliteToDamengMigration.synchronize(master, replica, true, 10);

            assertEquals(2L, count(replica));
            assertEquals("master", value(replica, 1L));
            assertEquals("100", value(replica, 2L));

            execute(master, "delete from sys_config where id = 2");
            execute(master, "update sys_config set config_value = 'master-2' where id = 1");
            SqliteToDamengMigration.synchronize(master, replica, true, 10);

            assertEquals(1L, count(replica));
            assertEquals("master-2", value(replica, 1L));
        }
    }

    @Test
    void shouldMigrateBusinessDataWhenTargetHasNoLegacyMinioKeyTable() throws Exception {
        try (Connection master = DriverManager.getConnection("jdbc:sqlite::memory:");
             Connection replica = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            createConfigTable(master);
            createConfigTable(replica);
            execute(master, "insert into sys_config values (1, 'mode', 'master')");
            execute(master, "create table sys_minio_api_key (id integer primary key)");
            execute(master, "insert into sys_minio_api_key values (1)");

            replica.setAutoCommit(false);
            SqliteToDamengMigration.synchronize(master, replica, true, 10);

            assertEquals("master", value(replica, 1L));
        }
    }

    @Test
    void shouldLeaveLegacyMinioKeyRowsUntouchedInReplaceMode() throws Exception {
        try (Connection master = DriverManager.getConnection("jdbc:sqlite::memory:");
             Connection replica = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            createConfigTable(master);
            createConfigTable(replica);
            execute(master, "insert into sys_config values (1, 'mode', 'master')");
            execute(master, "create table sys_minio_api_key (id integer primary key)");
            execute(replica, "create table sys_minio_api_key (id integer primary key)");
            execute(master, "insert into sys_minio_api_key values (1)");
            execute(replica, "insert into sys_minio_api_key values (2)");

            replica.setAutoCommit(false);
            SqliteToDamengMigration.synchronize(master, replica, true, 10);

            assertEquals("master", value(replica, 1L));
            assertEquals(List.of("2"), values(replica, "select id from sys_minio_api_key"));
        }
    }

    @Test
    void shouldReplaceStorageMetadataWithoutTreatingUuidAsIdentity() throws Exception {
        try (Connection master = DriverManager.getConnection("jdbc:sqlite::memory:");
             Connection replica = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            createStorageTables(master);
            createStorageTables(replica);
            execute(master, "insert into storage_bucket values ('photos', 'ACTIVE')");
            execute(master, "insert into storage_object values "
                    + "('45ebffb8-11df-4ad0-8f05-dc01435baf3b', 'photos', '2026/image.jpg')");
            execute(replica, "insert into storage_bucket values ('stale', 'ACTIVE')");
            execute(replica, "insert into storage_object values ('stale-id', 'stale', 'stale.txt')");

            // Use real SQL on SQLite, but exercise the DM-specific identity decision.
            DatabaseMetaData metadata = mock(DatabaseMetaData.class, delegatesTo(replica.getMetaData()));
            doReturn("DM DBMS").when(metadata).getDatabaseProductName();
            Connection damengReplica = mock(Connection.class, delegatesTo(replica));
            doReturn(metadata).when(damengReplica).getMetaData();

            replica.setAutoCommit(false);
            SqliteToDamengMigration.synchronize(master, damengReplica, true, 1);
            SqliteToDamengMigration.synchronize(master, damengReplica, true, 1);

            assertEquals(List.of("photos"), values(replica, "select bucket_name from storage_bucket"));
            assertEquals(List.of("45ebffb8-11df-4ad0-8f05-dc01435baf3b"),
                    values(replica, "select id from storage_object where bucket_name = 'photos'"
                            + " and object_key = '2026/image.jpg'"));
            assertEquals(List.of("2026/image.jpg"), values(replica, "select object_key from storage_object"));
        }
    }

    @Test
    void shouldReplaceDatasourcesAndZonesInDependencyOrder() throws Exception {
        try (Connection master = DriverManager.getConnection("jdbc:sqlite::memory:");
             Connection replica = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            for (Connection database : List.of(master, replica)) {
                execute(database, "pragma foreign_keys = on");
                execute(database, "create table storage_datasource (id varchar(64) primary key, config_json varchar(4000))");
                execute(database, "create table storage_zone (id varchar(128) primary key, datasource_id varchar(64) not null,"
                        + " physical_name varchar(255), foreign key (datasource_id) references storage_datasource(id))");
            }
            execute(master, "insert into storage_datasource values ('source-a', '{\"root\":\"/photos\"}')");
            execute(master, "insert into storage_zone values ('zone-a', 'source-a', 'photos')");
            execute(replica, "insert into storage_datasource values ('stale-source', '{}')");
            execute(replica, "insert into storage_zone values ('stale-zone', 'stale-source', 'old-photos')");

            replica.setAutoCommit(false);
            SqliteToDamengMigration.synchronize(master, replica, true, 1);

            assertEquals(List.of("source-a:{\"root\":\"/photos\"}"),
                    values(replica, "select id || ':' || config_json from storage_datasource"));
            assertEquals(List.of("zone-a:source-a:photos"),
                    values(replica, "select id || ':' || datasource_id || ':' || physical_name from storage_zone"));
        }
    }

    @Test
    void shouldReplaceZoneReplicasAndReplicationTasksInDependencyOrder() throws Exception {
        try (Connection master = DriverManager.getConnection("jdbc:sqlite::memory:");
             Connection replica = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            for (Connection database : List.of(master, replica)) {
                execute(database, "pragma foreign_keys = on");
                execute(database, "create table storage_zone (id varchar(128) primary key)");
                execute(database, "create table storage_zone_replica (id varchar(64) primary key,"
                        + " zone_id varchar(128) not null references storage_zone(id), sync_mode varchar(16) not null)");
                execute(database, "create table storage_replication_task (id varchar(64) primary key,"
                        + " replica_id varchar(64) not null references storage_zone_replica(id),"
                        + " object_key varchar(1000) not null, status varchar(16) not null)");
            }
            execute(master, "insert into storage_zone values ('zone-a')");
            execute(master, "insert into storage_zone_replica values ('replica-uuid', 'zone-a', 'ASYNC')");
            execute(master, "insert into storage_replication_task values ('task-uuid', 'replica-uuid', '目录/照片.jpg', 'FAILED')");
            execute(replica, "insert into storage_zone values ('stale-zone')");
            execute(replica, "insert into storage_zone_replica values ('old-replica', 'stale-zone', 'SYNC')");
            execute(replica, "insert into storage_replication_task values ('old-task', 'old-replica', 'stale.txt', 'COMPLETED')");

            replica.setAutoCommit(false);
            SqliteToDamengMigration.synchronize(master, replica, true, 1);

            assertEquals(List.of("zone-a"), values(replica, "select id from storage_zone"));
            assertEquals(List.of("replica-uuid:zone-a:ASYNC"),
                    values(replica, "select id || ':' || zone_id || ':' || sync_mode from storage_zone_replica"));
            assertEquals(List.of("task-uuid:replica-uuid:目录/照片.jpg:FAILED"), values(replica,
                    "select id || ':' || replica_id || ':' || object_key || ':' || status from storage_replication_task"));
        }
    }

    private void createStorageTables(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("pragma foreign_keys = on");
        }
        execute(connection, "create table storage_bucket (bucket_name varchar(128) primary key, status varchar(32))");
        execute(connection, "create table storage_object (id varchar(64) primary key, bucket_name varchar(128) not null,"
                + " object_key varchar(1000) not null, foreign key (bucket_name) references storage_bucket(bucket_name))");
    }

    private List<String> values(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (resultSet.next()) {
                values.add(resultSet.getString(1));
            }
            return values;
        }
    }

    private void createConfigTable(Connection connection) throws Exception {
        execute(connection, "create table sys_config ("
                + "id integer primary key autoincrement, "
                + "config_key varchar(255), "
                + "config_value varchar(255))");
    }

    private void execute(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private long count(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("select count(*) from sys_config")) {
            resultSet.next();
            return resultSet.getLong(1);
        }
    }

    private String value(Connection connection, long id) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "select config_value from sys_config where id = " + id)) {
            resultSet.next();
            return resultSet.getString(1);
        }
    }
}
