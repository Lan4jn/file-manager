package com.lan4jn.file.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqliteStorageStartupLeaseTest {
    @TempDir Path temp;

    @Test
    void holdsTheEffectiveSqliteFileLockUntilTheServerContextCloses() throws Exception {
        Path configured = temp.resolve("configured.db");
        Path effective = temp.resolve("effective.db");
        Path anchor = temp.resolve("effective.db.storage.lock");
        try (var context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "spring.datasource.url", "jdbc:sqlite:" + configured,
                    "spring.datasource.hikari.jdbc-url", "jdbc:sqlite:" + effective + "?busy_timeout=1000")));
            new SqliteStorageStartupLease().initialize(context);
            context.refresh();

            assertThat(anchor).isRegularFile();
            assertThat(temp.resolve("configured.db.storage.lock")).doesNotExist();
            assertThat(effective).doesNotExist();
            try (var contender = FileChannel.open(anchor, StandardOpenOption.WRITE)) {
                assertThatThrownBy(contender::tryLock).isInstanceOf(OverlappingFileLockException.class);
            }
        }
        try (var contender = FileChannel.open(anchor, StandardOpenOption.WRITE);
             var acquired = contender.tryLock()) {
            assertThat(acquired).isNotNull();
        }
    }

    @Test
    void doesNotCreateALockFileForInMemorySqlite() {
        try (var context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "spring.datasource.url", "jdbc:sqlite:" + temp.resolve("unused.db"),
                    "spring.datasource.hikari.jdbc-url", "jdbc:sqlite:file:test-lease?mode=memory&cache=shared")));
            new SqliteStorageStartupLease().initialize(context);
            context.refresh();
            assertThat(temp).isEmptyDirectory();
        }
    }
}
