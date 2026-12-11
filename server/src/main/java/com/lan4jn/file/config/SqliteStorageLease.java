package com.lan4jn.file.config;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Prevents two Server instances from opening the same disk SQLite database. */
final class SqliteStorageLease implements AutoCloseable {
    private static final String PREFIX = "jdbc:sqlite:";
    private static final Set<Path> HELD = new HashSet<>();
    private static final class PragmaNames {
        private static final Set<String> VALUES = load();

        private static Set<String> load() {
            // Xerial initializes its Pragma enum from SQLiteConfig's static initializer, not the reverse.
            new SQLiteConfig();
            return Arrays.stream(SQLiteConfig.Pragma.values()).map(SQLiteConfig.Pragma::getPragmaName)
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    private final Path anchor;
    private final FileChannel channel;
    private boolean closed;

    private SqliteStorageLease(Path anchor, FileChannel channel) {
        this.anchor = anchor;
        this.channel = channel;
    }

    /** Resolves the effective JDBC URL configured for Boot's application datasource. */
    public static String configuredUrl(Environment environment) {
        Binder binder = Binder.get(environment);
        String type = binder.bind("spring.datasource.type", String.class).orElse("com.zaxxer.hikari.HikariDataSource");
        String main = binder.bind("spring.datasource.url", String.class).orElse(null);
        if ("com.zaxxer.hikari.HikariDataSource".equalsIgnoreCase(type)) {
            return binder.bind("spring.datasource.hikari.jdbc-url", String.class).orElse(main);
        }
        return main;
    }

    /** Returns null for a busy database, and a no-op lease for non-file databases. */
    public static SqliteStorageLease tryAcquire(String jdbcUrl) throws IOException {
        Path database = diskPath(jdbcUrl);
        if (database == null) {
            return new SqliteStorageLease(null, null);
        }
        Path absolute = database.toAbsolutePath();
        Path canonical = Files.exists(absolute, LinkOption.NOFOLLOW_LINKS) ? absolute.toRealPath()
                : Files.createDirectories(absolute.getParent()).toRealPath().resolve(absolute.getFileName());
        Path anchor = canonical.resolveSibling(canonical.getFileName() + ".storage.lock");
        synchronized (HELD) {
            // Avoid opening a second channel to this anchor inside the same process.
            if (HELD.contains(anchor)) {
                return null;
            }
            // Never remove this file: contenders must all lock the same file identity.
            FileChannel channel = FileChannel.open(anchor, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            boolean acquired = false;
            try {
                acquired = channel.tryLock() != null;
                if (acquired) {
                    HELD.add(anchor);
                    return new SqliteStorageLease(anchor, channel);
                }
                return null;
            } catch (OverlappingFileLockException inUse) {
                return null;
            } finally {
                if (!acquired) {
                    channel.close();
                }
            }
        }
    }

    private static Path diskPath(String jdbcUrl) throws IOException {
        if (jdbcUrl == null || !jdbcUrl.trim().toLowerCase(Locale.ROOT).startsWith(PREFIX)) {
            return null;
        }
        String address = jdbcUrl.trim().substring(PREFIX.length());
        int queryOffset = address.indexOf('?');
        String name = queryOffset < 0 ? address : address.substring(0, queryOffset);
        String query = queryOffset < 0 ? "" : address.substring(queryOffset + 1);
        try {
            if (name.startsWith("file:")) {
                URI location = new URI(name);
                if (isMemoryUri(query)) {
                    return null;
                }
                if (location.isOpaque()) {
                    String relative = location.getSchemeSpecificPart();
                    return relative.equals(":memory:") ? null : Path.of(relative);
                }
                if (location.getAuthority() != null && !location.getAuthority().equals("localhost")) {
                    throw new IOException("SQLite 文件 URI 必须指向本机路径");
                }
                return Path.of(new URI("file", null, location.getPath(), null));
            }
            // Xerial strips known PRAGMA options; other parameters change the actual native filename.
            for (String option : query.split("&")) {
                if (!option.isBlank() && !PragmaNames.VALUES.contains(option.split("=", 2)[0].trim()
                        .toLowerCase(Locale.ROOT))) {
                    throw new IOException("SQLite URI 参数需要使用 file: URL");
                }
            }
            return name.isEmpty() || name.equals(":memory:") ? null : Path.of(name);
        } catch (IllegalArgumentException | URISyntaxException invalid) {
            throw new IOException("SQLite 数据库路径无效", invalid);
        }
    }

    private static boolean isMemoryUri(String query) {
        String mode = "";
        for (String option : query.split("&")) {
            String[] parts = option.split("=", 2);
            if (parts.length == 2 && URLDecoder.decode(parts[0], StandardCharsets.UTF_8).equals("mode")) {
                mode = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return mode.equals("memory");
    }

    @Override
    public void close() throws IOException {
        synchronized (HELD) {
            if (channel != null && !closed) {
                try {
                    channel.close();
                } finally {
                    closed = true;
                    HELD.remove(anchor);
                }
            }
        }
    }
}
