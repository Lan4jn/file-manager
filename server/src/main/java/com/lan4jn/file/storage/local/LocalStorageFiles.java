package com.lan4jn.file.storage.local;

import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageHealth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.LongSummaryStatistics;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Local disk layout. The only variable path components are internal UUIDs and part numbers. */
final class LocalStorageFiles {
    private static final Logger log = LoggerFactory.getLogger(LocalStorageFiles.class);
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");

    final Path root;
    final Path blobs;
    final Path staging;
    final Path multipart;
    private final Path gc;
    private final long minimumFreeSpace;
    private final boolean readOnly;

    LocalStorageFiles(String rootDir, long minimumFreeSpace) {
        this(rootDir, minimumFreeSpace, false);
    }

    LocalStorageFiles(String rootDir, long minimumFreeSpace, boolean readOnly) {
        if (rootDir == null || rootDir.isBlank() || minimumFreeSpace < 0) {
            throw new StorageException("Invalid local storage root or minimum free space");
        }
        this.readOnly = readOnly;
        try {
            Path configuredRoot = Path.of(rootDir).toAbsolutePath().normalize();
            root = (readOnly ? configuredRoot : Files.createDirectories(configuredRoot)).toRealPath();
            Path blobDirectory = root.resolve("blobs");
            Path work = root.resolve("staging");
            if (readOnly) {
                blobs = blobDirectory;
                staging = work.resolve("tmp");
                multipart = work.resolve("uploads");
                gc = work.resolve("gc");
                if (!readableDirectory(root) || !readableDirectory(blobs)) {
                    throw new StorageException("Local storage root or blob directory is not readable");
                }
            } else {
                blobs = directory(blobDirectory);
                directory(work);
                staging = directory(work.resolve("tmp"));
                multipart = directory(work.resolve("uploads"));
                gc = directory(work.resolve("gc"));
                if (!Files.getFileStore(blobs).equals(Files.getFileStore(staging))) {
                    throw new StorageException("Local staging and blobs must be on the same file store");
                }
            }
            this.minimumFreeSpace = minimumFreeSpace;
        } catch (IOException e) {
            throw new StorageException("Cannot initialize local storage", e);
        }
    }

    private static boolean readableDirectory(Path path) {
        return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(path);
    }

    private static Path directory(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(path);
            forceDirectory(path.getParent());
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new StorageException("Invalid local storage directory");
        }
        return path;
    }

    static boolean isUuid(String value) {
        return value != null && UUID_TEXT.matcher(value).matches();
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    Path blob(String id, boolean encryptionEnabled) {
        if (!isUuid(id)) {
            throw new StorageException("Invalid local blob ID");
        }
        return blobs.resolve(id.substring(0, 2)).resolve(id.substring(2, 4))
                .resolve(id + (encryptionEnabled ? ".enc" : ".dat"));
    }

    void markBlobGcIntents(Set<BlobGcIntent> intents) throws IOException {
        if (intents.isEmpty()) {
            return;
        }
        if (!safeWorkDirectory(gc)) {
            throw new IOException("Local GC intent directory is unavailable");
        }
        for (BlobGcIntent intent : intents) {
            try (FileChannel marker = FileChannel.open(intentPath(intent), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                marker.force(true);
            }
        }
        forceDirectory(gc);
    }

    List<BlobGcIntent> readBlobGcIntents() throws IOException {
        if (!safeWorkDirectory(gc)) {
            throw new IOException("Local GC intent directory is unavailable");
        }
        List<BlobGcIntent> result = new ArrayList<>();
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(gc)) {
            for (Path path : paths) {
                String name = path.getFileName().toString();
                boolean encrypted = name.endsWith(".enc");
                if (encrypted || name.endsWith(".dat")) {
                    String id = name.substring(0, name.length() - 4);
                    if (isUuid(id) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        result.add(new BlobGcIntent(id, encrypted));
                    }
                }
            }
        }
        return result;
    }

    void clearBlobGcIntent(BlobGcIntent intent) throws IOException {
        if (!safeWorkDirectory(gc)) {
            throw new IOException("Local GC intent directory is unavailable");
        }
        if (Files.deleteIfExists(intentPath(intent))) {
            forceDirectory(gc);
        }
    }

    private Path intentPath(BlobGcIntent intent) {
        return gc.resolve(blob(intent.id(), intent.encrypted()).getFileName());
    }

    record BlobGcIntent(String id, boolean encrypted) {
    }

    void deleteBlob(String id, boolean encrypted) throws IOException {
        Path path = blob(id, encrypted);
        Path shard = path.getParent();
        for (Path directory : List.of(blobs, shard.getParent(), shard)) {
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Invalid local blob directory");
            }
        }
        Files.deleteIfExists(path);
        forceDirectory(shard);
    }

    void collectStaging(long olderThan, Set<Path> writing) {
        if (!safeWorkDirectory(staging)) {
            return;
        }
        try (Stream<Path> paths = Files.list(staging)) {
            for (Path path : paths.toList()) {
                String name = path.getFileName().toString();
                if (name.endsWith(".tmp") && isUuid(name.substring(0, name.length() - 4)) && !writing.contains(path)
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() < olderThan) {
                    deleteQuietly(path);
                }
            }
        } catch (IOException | SecurityException e) {
            log.warn("Could not collect local temporary files: {}", e.getMessage());
        }
    }

    boolean safeWorkDirectory(Path path) {
        return Files.isDirectory(path.getParent(), LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    Path stagedBlob(String id) {
        if (!isUuid(id)) {
            throw new StorageException("Invalid local blob ID");
        }
        return staging.resolve(id + ".tmp");
    }

    void promoteBlob(Path staged, Path target) throws IOException {
        directory(target.getParent().getParent());
        directory(target.getParent());
        atomicMove(staged, target);
    }

    static void atomicMove(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        forceDirectory(to.getParent());
        if (!from.getParent().equals(to.getParent())) {
            forceDirectory(from.getParent());
        }
    }

    static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (AccessDeniedException e) {
            // Windows does not allow opening directories through FileChannel.
            if (!WINDOWS) {
                throw e;
            }
        }
    }

    void checkFreeSpace(Path directory) throws IOException {
        long usable = Files.getFileStore(root).getUsableSpace();
        if (!hasSpace(usable) || !hasSpace(Files.getFileStore(directory).getUsableSpace())) {
            throw new StorageException("Insufficient free space for local storage write");
        }
    }

    private boolean hasSpace(long usable) {
        return usable > 0 && usable >= minimumFreeSpace;
    }

    StorageHealth health(boolean encryptionEnabled) {
        try {
            FileStore store = Files.getFileStore(root);
            long usable = store.getUsableSpace();
            long total = store.getTotalSpace();
            if (readOnly) {
                boolean ready = readableDirectory(root) && readableDirectory(blobs);
                return new StorageHealth("local", ready, encryptionEnabled,
                        ready ? "OK (read-only)" : "Local storage root or blob directory is not readable",
                        usable, total);
            }
            boolean ready = true;
            for (Path path : new Path[]{root, blobs, staging, multipart, gc}) {
                ready &= Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(path)
                        && Files.isWritable(path) && hasSpace(Files.getFileStore(path).getUsableSpace());
            }
            try {
                LongSummaryStatistics staged = stagingTotals();
                return new StorageHealth("local", ready, encryptionEnabled,
                        ready ? "OK" : "Local storage is not writable or has insufficient free space", usable, total,
                        staged.getCount(), staged.getSum());
            } catch (IOException | SecurityException e) {
                return new StorageHealth("local", false, encryptionEnabled, "Local staging is inaccessible", usable, total);
            }
        } catch (IOException | SecurityException e) {
            return new StorageHealth("local", false, encryptionEnabled, "Local storage is inaccessible", null, null);
        }
    }

    private LongSummaryStatistics stagingTotals() throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !safeWorkDirectory(staging) || !safeWorkDirectory(multipart)) {
            throw new IOException("Local staging directories are unavailable");
        }
        LongSummaryStatistics totals = new LongSummaryStatistics();
        SimpleFileVisitor<Path> visitor = new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) {
                    totals.accept(attributes.size());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                // A concurrent upload completion or cleanup may move or remove a staging entry.
                if (failure instanceof NoSuchFileException && !file.equals(staging) && !file.equals(multipart)) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }
        };
        Files.walkFileTree(staging, visitor);
        Files.walkFileTree(multipart, visitor);
        return totals;
    }

    static String copyExactly(InputStream input, FileChannel output, long size) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[BUFFER_SIZE];
        long remaining = size;
        while (remaining > 0) {
            int n = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (n == 0) {
                int value = input.read();
                if (value < 0) {
                    throw new StorageException("Storage stream is shorter than expected");
                }
                buffer[0] = (byte) value;
                n = 1;
            }
            if (n < 0) {
                throw new StorageException("Storage stream is shorter than expected");
            }
            digest.update(buffer, 0, n);
            if (output != null) {
                ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, n);
                while (bytes.hasRemaining()) {
                    output.write(bytes);
                }
            }
            remaining -= n;
        }
        if (input.read() != -1) {
            throw new StorageException("Storage stream is longer than expected");
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException | SecurityException ignored) {
            // Unreferenced staging files and blobs can be collected separately.
        }
    }

    static void deleteTree(Path directory) throws IOException {
        // Do not follow symbolic links in an incomplete session.
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
        forceDirectory(directory.getParent());
    }
}
