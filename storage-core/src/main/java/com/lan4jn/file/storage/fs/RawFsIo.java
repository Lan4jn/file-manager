package com.lan4jn.file.storage.fs;

import com.lan4jn.file.storage.StorageException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

final class RawFsIo {
    private static final int BUFFER_SIZE = 64 * 1024;

    private RawFsIo() {
    }

    static FileChannel newFile(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    static FileChannel readFile(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    static void move(Path source, Path target, boolean replace) throws IOException {
        if (replace) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    static String copyExactly(InputStream in, FileChannel out, long size) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[BUFFER_SIZE];
        long remaining = size;
        while (remaining > 0) {
            int count = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count == 0) {
                int single = in.read();
                if (single < 0) {
                    throw new StorageException("对象数据少于声明大小");
                }
                buffer[0] = (byte) single;
                count = 1;
            } else if (count < 0) {
                throw new StorageException("对象数据少于声明大小");
            }
            if (out != null) {
                ByteBuffer block = ByteBuffer.wrap(buffer, 0, count);
                while (block.hasRemaining()) {
                    out.write(block);
                }
            }
            digest.update(buffer, 0, count);
            remaining -= count;
        }
        if (in.read() != -1) {
            throw new StorageException("对象数据超过声明大小");
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static String digest(Path path, long size) throws IOException {
        try (InputStream input = Channels.newInputStream(readFile(path))) {
            return copyExactly(input, null, size);
        }
    }

    static void transfer(FileChannel source, FileChannel target, long size) throws IOException {
        long copied = 0;
        while (copied < size) {
            long count = source.transferTo(copied, size - copied, target);
            if (count <= 0) {
                throw new IOException("不能完整复制原始数据");
            }
            copied += count;
        }
        if (source.size() != size) {
            throw new IOException("原始文件大小已改变");
        }
    }

    static InputStream openRange(Path path, long start, long count) throws IOException {
        FileChannel channel = readFile(path);
        try {
            channel.position(start);
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
        return new FilterInputStream(Channels.newInputStream(channel)) {
            private long remaining = count;

            @Override
            public int read() throws IOException {
                if (remaining == 0) {
                    return -1;
                }
                int value = in.read();
                if (value < 0) {
                    throw new IOException("原始文件在读取期间被截短");
                }
                remaining--;
                return value;
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, bytes.length);
                if (length == 0) {
                    return 0;
                }
                if (remaining == 0) {
                    return -1;
                }
                int read = in.read(bytes, offset, (int) Math.min(remaining, length));
                if (read < 0) {
                    throw new IOException("原始文件在读取期间被截短");
                }
                remaining -= read;
                return read;
            }

            @Override
            public long skip(long amount) throws IOException {
                long skipped = Math.max(0, Math.min(remaining, amount));
                channel.position(channel.position() + skipped);
                remaining -= skipped;
                return skipped;
            }

            @Override
            public int available() {
                return (int) Math.min(remaining, Integer.MAX_VALUE);
            }
        };
    }

    static void writeJson(Path path, Object value) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(RawFsStorageProvider.JSON.writeValueAsBytes(value));
        try (FileChannel channel = newFile(path)) {
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    static <T> T readJson(Path path, Class<T> type) throws IOException {
        try (InputStream input = Channels.newInputStream(readFile(path))) {
            return RawFsStorageProvider.JSON.readValue(input, type);
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
