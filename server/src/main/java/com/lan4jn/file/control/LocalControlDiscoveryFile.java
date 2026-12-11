package com.lan4jn.file.control;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.utils.PrivateFileSupport;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;

final class LocalControlDiscoveryFile implements AutoCloseable {
    private static final int MAX_DISCOVERY_BYTES = 1024;

    private final Path target;
    private final FileChannel lock;
    private final byte[] contents;

    private LocalControlDiscoveryFile(Path target, FileChannel lock, byte[] contents) {
        this.target = target;
        this.lock = lock;
        this.contents = contents;
    }

    static LocalControlDiscoveryFile publish(Path path, byte[] discovery, ObjectMapper json) throws IOException {
        Path target = PrivateFileSupport.prepareTarget(path);
        FileChannel lock = PrivateFileSupport.openLockAnchor(target);
        try {
            acquire(lock);
            requireAbsentOrStale(target, json);
            PrivateFileSupport.writeAtomically(target, discovery);
            return new LocalControlDiscoveryFile(target, lock, discovery);
        } catch (IOException | RuntimeException e) {
            try {
                lock.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    private static void acquire(FileChannel channel) throws IOException {
        try {
            if (channel.tryLock() != null) {
                return;
            }
        } catch (OverlappingFileLockException e) {
            throw new IOException("本机控制面发现文件已被另一个实例占用", e);
        }
        throw new IOException("本机控制面发现文件已被另一个实例占用");
    }

    private static void requireAbsentOrStale(Path target, ObjectMapper json) throws IOException {
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            byte[] contents = PrivateFileSupport.read(target, MAX_DISCOVERY_BYTES + 1);
            if (contents.length <= MAX_DISCOVERY_BYTES) {
                JsonNode existing;
                try {
                    existing = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readValue(contents);
                } catch (IOException e) {
                    throw new IOException("本机控制面拒绝覆盖非发现文件");
                }
                if (existing != null && existing.isObject() && existing.size() == 3
                        && existing.path("pid").isIntegralNumber() && existing.path("pid").asLong() > 0
                        && existing.path("port").isIntegralNumber() && existing.path("port").asInt() > 0
                        && existing.path("port").asInt() <= 65535
                        && existing.path("token").asText().matches("[0-9a-f]{64}")) {
                    // No live server holds the lock, so this discovery record is from an interrupted shutdown.
                    return;
                }
            }
        }
        throw new IOException("本机控制面拒绝覆盖非发现文件");
    }

    @Override
    public void close() throws IOException {
        try (lock) {
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                    && MessageDigest.isEqual(contents, PrivateFileSupport.read(target, contents.length + 1))) {
                Files.deleteIfExists(target);
            }
        }
    }
}
