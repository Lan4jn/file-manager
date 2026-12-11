package com.lan4jn.file.storage.local;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageMultipartPart;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import com.lan4jn.file.storage.crypto.MasterKeyRing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** Durable upload sessions, with immutable accepted parts and nonce reservations. */
final class LocalMultipartUploads {
    private static final Logger log = LoggerFactory.getLogger(LocalMultipartUploads.class);
    private static final Pattern PART_METADATA_NAME = Pattern.compile("part-([0-9]{6,10})\\.json");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Object[] UPLOAD_LOCKS = IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    private final LocalEncryptedStorageProvider provider;
    private final LocalStorageFiles files;
    private final ObjectMapper json;
    private final MasterKeyRing keyRing;
    private final ChunkedAesGcmCipher cipher;
    private final boolean encryptionEnabled;
    private final int chunkSize;

    LocalMultipartUploads(LocalEncryptedStorageProvider provider, LocalStorageFiles files, ObjectMapper json,
                          MasterKeyRing keyRing, ChunkedAesGcmCipher cipher, boolean encryptionEnabled, int chunkSize) {
        this.provider = provider;
        this.files = files;
        this.json = json;
        this.keyRing = keyRing;
        this.cipher = cipher;
        this.encryptionEnabled = encryptionEnabled;
        this.chunkSize = chunkSize;
    }

    String create(String bucket, String key, String contentType, long totalSize, long partSize) {
        provider.requireExistingTarget(bucket, key);
        if (key.endsWith("/") || totalSize <= 0 || partSize <= 0 || partCount(totalSize, partSize) > Integer.MAX_VALUE) {
            throw new StorageException("Invalid local multipart upload target or size");
        }
        String uploadId = LocalStorageFiles.newId();
        String blobId = LocalStorageFiles.newId();
        Path temporary = files.multipart.resolve(".create-" + uploadId);
        Path directory = files.multipart.resolve(uploadId);
        try {
            files.checkFreeSpace(files.multipart);
            Files.createDirectory(temporary);
            MasterKeyRing.WrappedDek wrapped = encryptionEnabled
                    ? keyRing.wrapDek(LocalEncryptedStorageProvider.randomBytes(32)) : null;
            writeJson(temporary.resolve("meta.json"), new Meta(wrapped == null ? null : wrapped.encryptedDek(),
                    wrapped == null ? null : wrapped.kekId(),
                    encryptionEnabled ? LocalEncryptedStorageProvider.randomBytes(8) : null,
                    blobId, chunkSize, partSize, totalSize, contentType, encryptionEnabled));
            writeJson(temporary.resolve("target.json"), new Target(bucket, key));
            try (FileChannel log = FileChannel.open(temporary.resolve("reservations"), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                log.force(true);
            }
            LocalStorageFiles.forceDirectory(temporary);
            LocalStorageFiles.atomicMove(temporary, directory);
            return uploadId;
        } catch (IOException e) {
            throw new StorageException("Cannot create local multipart upload", e);
        } finally {
            deleteTreeQuietly(temporary);
        }
    }

    String uploadPart(String bucket, String key, String uploadId, int number, InputStream input, long length) {
        return withUpload(bucket, key, uploadId, upload -> {
            Meta meta = upload.meta();
            if (input == null || length != expectedPartSize(meta, number)) {
                throw new StorageException("Invalid local multipart part stream or size");
            }
            Part existing = savedPart(upload, number);
            if (existing != null) {
                return verifyRetry(existing, input, length);
            }
            Path directory = upload.directory();
            files.checkFreeSpace(directory);
            if (!reserve(upload, number)) {
                Part completedConcurrently = savedPart(upload, number);
                if (completedConcurrently != null) {
                    return verifyRetry(completedConcurrently, input, length);
                }
                throw new StorageException("This multipart part is reserved but not saved; abort and start a new upload");
            }
            // The flushed journal, not this per-part indicator, prevents nonce reuse across restarts.
            Files.createFile(partPath(directory, number, ".writing"));
            Path temporaryData = partPath(directory, number, ".data.tmp");
            Path temporaryMetadata = partPath(directory, number, ".json.tmp");
            try {
                Part saved;
                try (FileChannel out = FileChannel.open(temporaryData, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    saved = writePart(upload, input, out, number, length);
                    out.force(true);
                }
                LocalStorageFiles.atomicMove(temporaryData, partPath(directory, number, ".tmp"));
                writeJson(temporaryMetadata, saved);
                LocalStorageFiles.atomicMove(temporaryMetadata, partPath(directory, number, ".json"));
                return saved.etag();
            } finally {
                LocalStorageFiles.deleteQuietly(temporaryData);
                LocalStorageFiles.deleteQuietly(temporaryMetadata);
            }
        });
    }

    private Part writePart(Upload upload, InputStream input, FileChannel out, int number, long length) throws IOException {
        Meta meta = upload.meta();
        if (!meta.encryptionEnabled()) {
            String etag = LocalStorageFiles.copyExactly(input, out, length);
            return new Part(number, length, length, etag, null, null);
        }
        if (independentlyEncrypted(meta)) {
            LocalEncryptedStorageProvider.Blob part = provider.writeBlob(input, out, partAad(meta, number), length,
                    true, meta.chunkSize());
            return new Part(number, part.plainSize(), part.storedSize(), part.sha256(),
                    part.wrapped().kekId(), part.wrapped().encryptedDek());
        }
        byte[] dek = keyRing.unwrapDek(meta.kekId(), meta.encryptedDek());
        long startChunk = ((number - 1L) * meta.partSize()) / meta.chunkSize();
        boolean finalPart = number == partCount(meta.totalSize(), meta.partSize());
        ChunkedAesGcmCipher.WriteResult result = cipher.encryptPartStream(input, out, meta.blobId(), dek,
                length, meta.chunkSize(), meta.baseNonce(), startChunk, finalPart);
        return new Part(number, result.plainSize(), out.size(), result.sha256(), null, null);
    }

    private static String verifyRetry(Part existing, InputStream input, long length) throws IOException {
        if (!existing.etag().equals(LocalStorageFiles.copyExactly(input, null, length))) {
            throw new StorageException("A saved local multipart part cannot be replaced");
        }
        return existing.etag();
    }

    List<StorageMultipartPart> listParts(String bucket, String key, String uploadId) {
        return withUpload(bucket, key, uploadId, upload -> savedParts(upload).stream().map(Part::asStoragePart).toList());
    }

    String complete(String bucket, String key, String uploadId, List<StorageMultipartPart> requested) {
        return withUpload(bucket, key, uploadId, upload -> {
            Meta meta = upload.meta();
            List<Part> parts = savedParts(upload);
            verifyManifest(meta, parts, requested);
            provider.requireExistingTarget(bucket, key);
            files.checkFreeSpace(files.staging);
            if (!reserve(upload, 0)) {
                throw new StorageException("Local multipart completion was already attempted; abort and start a new upload");
            }
            boolean independentlyEncrypted = independentlyEncrypted(meta);
            // The fallback writes a fresh authenticated extent, rather than reusing the part keys.
            String blobId = independentlyEncrypted ? LocalStorageFiles.newId() : meta.blobId();
            String etag = provider.saveBlob(bucket, key, meta.contentType(), blobId, (out, path, id) -> {
                if (independentlyEncrypted) {
                    try (InputStream input = openIndependentParts(upload, parts)) {
                        return provider.writeBlob(input, out, id, meta.totalSize(), true, meta.chunkSize());
                    }
                }
                List<Path> data = parts.stream().map(p -> partPath(upload.directory(), p.partNumber(), ".tmp")).toList();
                if (meta.encryptionEnabled()) {
                    cipher.mergeEncryptedParts(data, out, meta.chunkSize(), meta.baseNonce());
                    byte[] dek = keyRing.unwrapDek(meta.kekId(), meta.encryptedDek());
                    try (InputStream input = cipher.openDecryptStream(path, id, dek, meta.totalSize(), null, null)) {
                        String digest = LocalStorageFiles.copyExactly(input, null, meta.totalSize());
                        return new LocalEncryptedStorageProvider.Blob(id, meta.totalSize(), out.size(), digest,
                                new MasterKeyRing.WrappedDek(meta.kekId(), meta.encryptedDek()));
                    }
                }
                mergePlainParts(upload, parts, out);
                try (InputStream input = Files.newInputStream(path)) {
                    String digest = LocalStorageFiles.copyExactly(input, null, meta.totalSize());
                    return new LocalEncryptedStorageProvider.Blob(id, meta.totalSize(), out.size(), digest, null);
                }
            });
            try {
                retire(upload.directory());
            } catch (IOException ignored) {
                // The object is committed. Upload cleanup must not turn success into failure.
            }
            return etag;
        });
    }

    void abort(String bucket, String key, String uploadId) {
        withUpload(bucket, key, uploadId, upload -> {
            retire(upload.directory());
            return null;
        });
    }

    private void retire(Path directory) throws IOException {
        // Unpublish the entire session before deleting reservations. Even a stale request in
        // another process cannot recreate a marker under the old upload ID during cleanup.
        Path retired = files.multipart.resolve(".retired-" + LocalStorageFiles.newId());
        LocalStorageFiles.atomicMove(directory, retired);
        deleteTreeQuietly(retired);
    }

    private static void verifyManifest(Meta meta, List<Part> saved, List<StorageMultipartPart> requested) {
        if (requested == null || requested.size() != partCount(meta.totalSize(), meta.partSize())
                || saved.size() != requested.size() || requested.stream().anyMatch(Objects::isNull)) {
            throw new StorageException("Local multipart upload is incomplete");
        }
        List<StorageMultipartPart> manifest = requested.stream().sorted(Comparator.comparingInt(StorageMultipartPart::partNumber)).toList();
        for (int i = 0; i < saved.size(); i++) {
            Part part = saved.get(i);
            if (part.partNumber() != i + 1 || !part.asStoragePart().equals(manifest.get(i))) {
                throw new StorageException("Local multipart completion manifest does not match its saved parts");
            }
        }
    }

    private List<Part> savedParts(Upload upload) throws IOException {
        List<Part> parts = new ArrayList<>();
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(upload.directory(), "part-*.json")) {
            for (Path path : paths) {
                Matcher matcher = PART_METADATA_NAME.matcher(path.getFileName().toString());
                if (matcher.matches()) {
                    try {
                        parts.add(readPart(upload, Integer.parseInt(matcher.group(1))));
                    } catch (NumberFormatException e) {
                        throw new StorageException("Invalid local multipart part number", e);
                    }
                }
            }
        }
        parts.sort(Comparator.comparingInt(Part::partNumber));
        return parts;
    }

    private Part savedPart(Upload upload, int number) throws IOException {
        return Files.exists(partPath(upload.directory(), number, ".json"), LinkOption.NOFOLLOW_LINKS)
                ? readPart(upload, number) : null;
    }

    private Part readPart(Upload upload, int number) throws IOException {
        Part part = readJson(partPath(upload.directory(), number, ".json"), Part.class);
        Path data = partPath(upload.directory(), number, ".tmp");
        if (part == null || part.partNumber() != number || part.plainSize() != expectedPartSize(upload.meta(), number)
                || part.etag() == null || !SHA256.matcher(part.etag()).matches() || part.storedSize() < 0
                || !Files.isRegularFile(data, LinkOption.NOFOLLOW_LINKS) || Files.size(data) != part.storedSize()
                || (independentlyEncrypted(upload.meta()) && (part.kekId() == null || part.encryptedDek() == null))) {
            throw new StorageException("Invalid saved local multipart part");
        }
        return part;
    }

    private InputStream openIndependentParts(Upload upload, List<Part> parts) {
        return new InputStream() {
            private int next;
            private InputStream current;
            private boolean closed;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, bytes.length);
                if (closed) {
                    throw new IOException("Local part stream is closed");
                }
                if (length == 0) {
                    return 0;
                }
                while (true) {
                    if (current == null) {
                        if (next == parts.size()) {
                            return -1;
                        }
                        Part part = parts.get(next++);
                        byte[] dek = keyRing.unwrapDek(part.kekId(), part.encryptedDek());
                        current = cipher.openDecryptStream(partPath(upload.directory(), part.partNumber(), ".tmp"),
                                partAad(upload.meta(), part.partNumber()), dek, part.plainSize(), null, null);
                    }
                    int read = current.read(bytes, offset, length);
                    if (read >= 0) {
                        return read;
                    }
                    closeCurrent();
                }
            }

            @Override
            public void close() throws IOException {
                closed = true;
                closeCurrent();
            }

            private void closeCurrent() throws IOException {
                if (current != null) {
                    InputStream old = current;
                    current = null;
                    old.close();
                }
            }
        };
    }

    private static void mergePlainParts(Upload upload, List<Part> parts, FileChannel out) throws IOException {
        for (Part part : parts) {
            Path path = partPath(upload.directory(), part.partNumber(), ".tmp");
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!part.etag().equals(LocalStorageFiles.copyExactly(input, out, part.plainSize()))) {
                    throw new StorageException("Saved plaintext multipart part no longer matches its ETag");
                }
            }
        }
    }

    private static boolean reserve(Upload upload, int number) throws IOException {
        Path path = upload.directory().resolve("reservations");
        long partCount = partCount(upload.meta().totalSize(), upload.meta().partSize());
        try (FileChannel log = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS); FileLock ignored = log.lock()) {
            long remaining = log.size();
            if (remaining % Integer.BYTES != 0 || remaining / Integer.BYTES > partCount + 1) {
                throw new StorageException("Invalid local multipart reservation journal");
            }
            HashSet<Integer> reserved = new HashSet<>();
            ByteBuffer entries = ByteBuffer.allocate(4096);
            while (remaining > 0) {
                int count = (int) Math.min(entries.capacity(), remaining);
                entries.clear().limit(count);
                while (entries.hasRemaining()) {
                    if (log.read(entries) < 0) {
                        throw new IOException("Truncated local multipart reservation journal");
                    }
                }
                entries.flip();
                while (entries.hasRemaining()) {
                    int entry = entries.getInt();
                    if (entry < 0 || entry > partCount || reserved.contains(0) || !reserved.add(entry)) {
                        throw new StorageException("Invalid local multipart reservation journal");
                    }
                }
                remaining -= count;
            }
            // Completion is terminal: after its reservation, never publish this upload again,
            // even if the process crashes between SQL commit and removing the session.
            if (reserved.contains(0) || reserved.contains(number)) {
                return false;
            }
            if (number == 0 && reserved.size() != partCount) {
                throw new StorageException("Incomplete local multipart reservation journal");
            }
            entries.clear().putInt(number).flip();
            while (entries.hasRemaining()) {
                log.write(entries);
            }
            log.force(true);
            return true;
        }
    }

    void collectOrphans(long olderThan, Predicate<String> ownedUpload) {
        if (!files.safeWorkDirectory(files.multipart)) {
            return;
        }
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(files.multipart)) {
            for (Path directory : directories) {
                String name = directory.getFileName().toString();
                boolean liveName = LocalStorageFiles.isUuid(name);
                boolean privateName = (name.startsWith(".create-") || name.startsWith(".retired-"))
                        && LocalStorageFiles.isUuid(name.substring(name.indexOf('-') + 1));
                if (!liveName && !privateName) {
                    continue;
                }
                synchronized (uploadLock(directory)) {
                    try {
                        if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                                && inactiveSince(directory, olderThan) && (!liveName || !ownedUpload.test(name))) {
                            if (liveName) {
                                retire(directory);
                            } else {
                                LocalStorageFiles.deleteTree(directory);
                            }
                        }
                    } catch (IOException e) {
                        log.warn("Could not collect local multipart staging {}: {}", name, e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Could not list local multipart staging: {}", e.getMessage());
        }
    }

    private static boolean inactiveSince(Path directory, long olderThan) throws IOException {
        if (Files.getLastModifiedTime(directory, LinkOption.NOFOLLOW_LINKS).toMillis() >= olderThan) {
            return false;
        }
        try (DirectoryStream<Path> members = Files.newDirectoryStream(directory)) {
            for (Path member : members) {
                if (Files.getLastModifiedTime(member, LinkOption.NOFOLLOW_LINKS).toMillis() >= olderThan) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Object uploadLock(Path directory) {
        return UPLOAD_LOCKS[Math.floorMod(directory.hashCode(), UPLOAD_LOCKS.length)];
    }

    private <T> T withUpload(String bucket, String key, String uploadId, UploadAction<T> action) {
        LocalEncryptedStorageProvider.validateTarget(bucket, key);
        if (!LocalStorageFiles.isUuid(uploadId)) {
            throw new StorageException("Invalid local multipart upload ID");
        }
        Path directory = files.multipart.resolve(uploadId);
        synchronized (UPLOAD_LOCKS[Math.floorMod(directory.hashCode(), UPLOAD_LOCKS.length)]) {
            try {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    throw missing(uploadId);
                }
                Target target = readJson(directory.resolve("target.json"), Target.class);
                if (target == null || !bucket.equals(target.bucket()) || !key.equals(target.objectName())) {
                    throw missing(uploadId);
                }
                Meta meta = readJson(directory.resolve("meta.json"), Meta.class);
                validateMeta(meta);
                return action.run(new Upload(directory, meta));
            } catch (NoSuchFileException e) {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(directory.resolve("target.json"), LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(directory.resolve("meta.json"), LinkOption.NOFOLLOW_LINKS)) {
                    throw missing(uploadId);
                }
                throw new StorageException("Local multipart data is missing", e);
            } catch (IOException e) {
                throw new StorageException("Local multipart operation failed", e);
            }
        }
    }

    private static void validateMeta(Meta meta) {
        if (meta == null || !LocalStorageFiles.isUuid(meta.blobId()) || meta.chunkSize() <= 0
                || meta.totalSize() <= 0 || meta.partSize() <= 0 || partCount(meta.totalSize(), meta.partSize()) > Integer.MAX_VALUE
                || (meta.encryptionEnabled() && (meta.kekId() == null || meta.encryptedDek() == null
                || meta.baseNonce() == null || meta.baseNonce().length != 8))) {
            throw new StorageException("Invalid local multipart metadata");
        }
    }

    private static long expectedPartSize(Meta meta, int number) {
        if (number <= 0 || number > partCount(meta.totalSize(), meta.partSize())) {
            throw new StorageException("Invalid local multipart part number");
        }
        return Math.min(meta.partSize(), meta.totalSize() - (number - 1L) * meta.partSize());
    }

    private static long partCount(long totalSize, long partSize) {
        return 1 + (totalSize - 1) / partSize;
    }

    private static boolean independentlyEncrypted(Meta meta) {
        return meta.encryptionEnabled() && meta.partSize() % meta.chunkSize() != 0
                && partCount(meta.totalSize(), meta.partSize()) > 1;
    }

    private static String partAad(Meta meta, int number) {
        // Bind independently encrypted parts to this upload extent and position, not to a sidecar value.
        return meta.blobId() + ':' + number;
    }

    private static Path partPath(Path directory, int number, String extension) {
        return directory.resolve(String.format(Locale.ROOT, "part-%06d%s", number, extension));
    }

    private <T> T readJson(Path path, Class<T> type) throws IOException {
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return json.readValue(input, type);
        }
    }

    private void writeJson(Path path, Object value) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(json.writeValueAsBytes(value));
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
    }

    private static void deleteTreeQuietly(Path path) {
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                LocalStorageFiles.deleteTree(path);
            }
        } catch (IOException | SecurityException ignored) {
            // Not visible as a live session. Stale private directories can be collected separately.
        }
    }

    private static StorageMultipartUploadNotFoundException missing(String id) {
        return new StorageMultipartUploadNotFoundException("Local multipart upload does not exist: " + id);
    }

    private record Target(String bucket, String objectName) {
    }

    private record Meta(String encryptedDek, String kekId, byte[] baseNonce, String blobId, int chunkSize,
                        long partSize, long totalSize, String contentType, boolean encryptionEnabled) {
    }

    private record Part(int partNumber, long plainSize, long storedSize, String etag, String kekId, String encryptedDek) {
        StorageMultipartPart asStoragePart() {
            return new StorageMultipartPart(partNumber, etag, plainSize);
        }
    }

    private record Upload(Path directory, Meta meta) {
    }

    @FunctionalInterface
    private interface UploadAction<T> {
        T run(Upload upload) throws IOException;
    }
}
