package com.lan4jn.file.storage.crypto;

import com.lan4jn.file.storage.StorageException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

import static java.nio.file.StandardOpenOption.READ;

/** FMENC1 v1: a fixed header followed by independently authenticated, seekable AES-256-GCM chunks. */
public final class ChunkedAesGcmCipher {

    private static final byte[] MAGIC = "FMENC1".getBytes(StandardCharsets.US_ASCII);
    private static final byte VERSION = 1;
    private static final int HEADER_SIZE = 32;
    private static final int BASE_NONCE_SIZE = 8;
    private static final int TAG_SIZE = 16;
    private static final int MIN_CHUNK_SIZE = 65_536;
    private static final int MAX_CHUNK_SIZE = 4_194_304;
    private static final long MAX_CHUNKS = 1L << 32;
    private static final int COPY_BUFFER_SIZE = 64 * 1024;

    public ChunkedAesGcmCipher() {
    }

    public record WriteResult(long plainSize, long storedSize, String sha256) {
    }

    /**
     * Writes a complete blob (including its header) at the position of a caller-owned output channel.
     * The input must contain exactly {@code plainSize} bytes. The caller must reserve a fresh key/nonce
     * combination for this write, including retries, and discard any partial output on failure.
     */
    public WriteResult encryptStream(InputStream in, FileChannel out, String blobId, byte[] dek, long plainSize,
                                     int chunkSize, byte[] baseNonce) {
        return encrypt(in, out, blobId, dek, plainSize, chunkSize, baseNonce, 0, true, true);
    }

    /**
     * Writes a headerless part using the blob's global chunk indices. Non-final parts must be nonempty and
     * chunk-aligned. Each key/nonce/index combination must be reserved exclusively by the caller, even
     * across failed and retried writes.
     */
    public WriteResult encryptPartStream(InputStream in, FileChannel out, String blobId, byte[] dek,
                                         long partPlainSize, int chunkSize, byte[] baseNonce, long startChunkIndex,
                                         boolean isFinalPart) {
        return encrypt(in, out, blobId, dek, partPlainSize, chunkSize, baseNonce, startChunkIndex, isFinalPart,
                false);
    }

    private static WriteResult encrypt(InputStream in, FileChannel out, String blobId, byte[] dek, long plainSize,
                                       int chunkSize, byte[] baseNonce, long startChunkIndex, boolean isFinalPart,
                                       boolean withHeader) {
        validateChunkSize(chunkSize);
        byte[] nonce = copyBaseNonce(baseNonce);
        long chunks = chunkCount(plainSize, chunkSize);
        if (startChunkIndex < 0 || startChunkIndex >= MAX_CHUNKS
                || chunks > MAX_CHUNKS - startChunkIndex - (isFinalPart ? 0 : 1)) {
            throw new StorageException("FMENC1 chunk index out of range");
        }
        if (plainSize == 0 ? !isFinalPart || startChunkIndex != 0
                : !isFinalPart && plainSize % chunkSize != 0) {
            throw new StorageException("Invalid FMENC1 part alignment");
        }
        long storedSize = storedSize(plainSize, chunks, withHeader);
        byte[] plain = new byte[(int) Math.min(plainSize, chunkSize)];
        try {
            ChunkCipher cipher = new ChunkCipher(blobId, dek, nonce);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (withHeader) {
                writeFully(out, header(chunkSize, nonce));
            }
            long remaining = plainSize;
            for (long i = 0; i < chunks; i++) {
                int length = (int) Math.min(remaining, chunkSize);
                boolean partEnd = i == chunks - 1;
                readPlaintext(in, plain, length);
                if (partEnd && in.read() != -1) {
                    throw new StorageException("FMENC1 plaintext exceeds declared length");
                }
                digest.update(plain, 0, length);
                byte[] encrypted = cipher.apply(Cipher.ENCRYPT_MODE, startChunkIndex + i, isFinalPart && partEnd,
                        plain, length);
                writeFully(out, ByteBuffer.wrap(encrypted));
                remaining -= length;
            }
            out.force(true);
            return new WriteResult(plainSize, storedSize, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            throw storageFailure("Could not write FMENC1 ciphertext", e);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    /** Writes one header and copies aligned part ciphertexts in order without decrypting or re-encrypting. */
    public void mergeEncryptedParts(List<Path> encryptedParts, FileChannel out, int chunkSize, byte[] baseNonce) {
        validateChunkSize(chunkSize);
        byte[] nonce = copyBaseNonce(baseNonce);
        if (encryptedParts == null || encryptedParts.isEmpty()) {
            throw new StorageException("No FMENC1 parts to merge");
        }
        int stride = chunkSize + TAG_SIZE;
        try {
            List<Path> parts = List.copyOf(encryptedParts);
            writeFully(out, header(chunkSize, nonce));
            long chunks = 0;
            for (int i = 0; i < parts.size(); i++) {
                boolean last = i == parts.size() - 1;
                try (FileChannel part = FileChannel.open(parts.get(i), READ)) {
                    long size = part.size();
                    long tail = size % stride;
                    if (size < TAG_SIZE || (!last && tail != 0)
                            || (tail > 0 && tail <= TAG_SIZE && !(parts.size() == 1 && size == TAG_SIZE))) {
                        throw new StorageException("Invalid FMENC1 encrypted part length");
                    }
                    long partChunks = size / stride + (tail > 0 ? 1 : 0);
                    if (partChunks > MAX_CHUNKS - chunks - (last ? 0 : 1)) {
                        throw new StorageException("Too many FMENC1 chunks");
                    }
                    chunks += partChunks;
                    copyPart(part, out, size);
                    if (part.size() != size) {
                        throw new StorageException("FMENC1 encrypted part length changed during merge");
                    }
                }
            }
            out.force(true);
        } catch (IOException | RuntimeException e) {
            throw storageFailure("Could not merge FMENC1 parts", e);
        }
    }

    /**
     * Opens a lazy plaintext stream. Null offset means zero and null length means through EOF.
     * Only chunks intersecting the range are authenticated, except that an empty blob's tag is always verified.
     */
    public InputStream openDecryptStream(Path file, String blobId, byte[] dek, long plainSize, Long offset,
                                         Long length) {
        long start = offset == null ? 0 : offset;
        if (start < 0 || start > plainSize) {
            throw new StorageException("Invalid FMENC1 plaintext offset or size");
        }
        long available = plainSize - start;
        long count = length == null ? available : length;
        if (count < 0 || count > available) {
            throw new StorageException("Invalid FMENC1 plaintext range length");
        }

        FileChannel channel = null;
        try {
            channel = FileChannel.open(file, READ);
            ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
            readFully(channel, header, 0);
            header.flip();
            for (byte expected : MAGIC) {
                if (header.get() != expected) {
                    throw new StorageException("Invalid FMENC1 magic");
                }
            }
            if (header.get() != VERSION || header.get() != 0) {
                throw new StorageException("Unsupported FMENC1 version or flags");
            }
            int chunkSize = header.getInt();
            validateChunkSize(chunkSize);
            byte[] nonce = new byte[BASE_NONCE_SIZE];
            header.get(nonce);
            while (header.hasRemaining()) {
                if (header.get() != 0) {
                    throw new StorageException("Invalid FMENC1 reserved bytes");
                }
            }
            long chunks = chunkCount(plainSize, chunkSize);
            if (channel.size() != storedSize(plainSize, chunks, true)) {
                throw new StorageException("FMENC1 ciphertext length does not match plaintext size");
            }
            ChunkCipher cipher = new ChunkCipher(blobId, dek, nonce);
            if (plainSize == 0) {
                decryptChunk(channel, cipher, 0, true, HEADER_SIZE, 0);
            }
            return new DecryptStream(channel, cipher, plainSize, chunkSize, chunks - 1, start, start + count);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            StorageException failure = storageFailure("Could not open FMENC1 blob", e);
            closeAfterFailure(channel, failure);
            throw failure;
        } catch (Error e) {
            closeAfterFailure(channel, e);
            throw e;
        }
    }

    private static void validateChunkSize(int chunkSize) {
        if (chunkSize < MIN_CHUNK_SIZE || chunkSize > MAX_CHUNK_SIZE) {
            throw new StorageException("Invalid FMENC1 chunk size");
        }
    }

    private static byte[] copyBaseNonce(byte[] nonce) {
        if (nonce == null || nonce.length != BASE_NONCE_SIZE) {
            throw new StorageException("FMENC1 base nonce must be 8 bytes");
        }
        return nonce.clone();
    }

    private static long chunkCount(long plainSize, int chunkSize) {
        if (plainSize < 0) {
            throw new StorageException("Invalid FMENC1 plaintext size");
        }
        long chunks = plainSize == 0 ? 1 : 1 + (plainSize - 1) / chunkSize;
        if (chunks > MAX_CHUNKS) {
            throw new StorageException("Too many FMENC1 chunks");
        }
        return chunks;
    }

    // The chunk size and count caps imply a maximum plaintext size of 2^54, so these sums fit in a long.
    private static long storedSize(long plainSize, long chunks, boolean withHeader) {
        return plainSize + chunks * TAG_SIZE + (withHeader ? HEADER_SIZE : 0);
    }

    private static ByteBuffer header(int chunkSize, byte[] nonce) {
        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
        header.put(MAGIC).put(VERSION).put((byte) 0).putInt(chunkSize).put(nonce);
        header.rewind(); // Write the entire header, including the zero-filled reserved bytes.
        return header;
    }

    private static void readPlaintext(InputStream in, byte[] plain, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int read = in.read(plain, offset, length - offset);
            if (read <= 0) {
                if (read < 0 || (read = in.read()) < 0) {
                    throw new StorageException("FMENC1 plaintext ended before declared length");
                }
                plain[offset++] = (byte) read;
            } else {
                offset += read;
            }
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            if (channel.write(data) <= 0) {
                throw new IOException("FMENC1 write made no progress");
            }
        }
    }

    private static void readFully(FileChannel channel, ByteBuffer data, long position) throws IOException {
        while (data.hasRemaining()) {
            int read = channel.read(data, position);
            if (read <= 0) {
                throw new IOException("FMENC1 read made no progress or reached unexpected EOF");
            }
            position += read;
        }
    }

    private static void copyPart(FileChannel part, FileChannel out, long size) throws IOException {
        long position = 0;
        int stalls = 0;
        while (position < size && stalls < 2) {
            long transferred = part.transferTo(position, size - position, out);
            if (transferred > 0) {
                position += transferred;
                stalls = 0;
            } else {
                stalls++;
            }
        }
        if (position == size) {
            return;
        }
        ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(COPY_BUFFER_SIZE, size - position));
        while (position < size) {
            buffer.clear();
            int length = (int) Math.min(buffer.capacity(), size - position);
            buffer.limit(length);
            readFully(part, buffer, position);
            buffer.flip();
            writeFully(out, buffer);
            position += length;
        }
    }

    private static StorageException storageFailure(String message, Exception cause) {
        return cause instanceof StorageException failure ? failure : new StorageException(message, cause);
    }

    private static void closeAfterFailure(FileChannel channel, Throwable failure) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
        }
    }

    private static byte[] decryptChunk(FileChannel channel, ChunkCipher cipher, long index, boolean last,
                                       long position, int plainLength) throws IOException, GeneralSecurityException {
        byte[] encrypted = new byte[plainLength + TAG_SIZE];
        readFully(channel, ByteBuffer.wrap(encrypted), position);
        // Never return Cipher.update output: only doFinal has verified the tag.
        return cipher.apply(Cipher.DECRYPT_MODE, index, last, encrypted, encrypted.length);
    }

    private static final class ChunkCipher {
        private final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        private final SecretKeySpec key;
        private final byte[] blobId;
        private final ByteBuffer iv = ByteBuffer.allocate(BASE_NONCE_SIZE + Integer.BYTES);
        private final ByteBuffer aadSuffix = ByteBuffer.allocate(Integer.BYTES + 1);

        private ChunkCipher(String blobId, byte[] dek, byte[] nonce) throws GeneralSecurityException {
            if (dek == null || dek.length != 32) {
                throw new StorageException("FMENC1 requires a 32-byte AES-256 key");
            }
            if (blobId == null) {
                throw new StorageException("Missing FMENC1 blob ID");
            }
            try {
                // Reject malformed UTF-16 rather than allowing the encoder to alias different IDs to the same AAD.
                ByteBuffer utf8 = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(blobId));
                this.blobId = new byte[utf8.remaining()];
                utf8.get(this.blobId);
            } catch (CharacterCodingException e) {
                throw new StorageException("Invalid FMENC1 blob ID", e);
            }
            this.key = new SecretKeySpec(dek, "AES");
            this.iv.put(nonce);
        }

        private byte[] apply(int mode, long index, boolean last, byte[] data, int length)
                throws GeneralSecurityException {
            iv.putInt(BASE_NONCE_SIZE, (int) index);
            aadSuffix.putInt(0, (int) index).put(Integer.BYTES, (byte) (last ? 1 : 0));
            cipher.init(mode, key, new GCMParameterSpec(TAG_SIZE * Byte.SIZE, iv.array()));
            cipher.updateAAD(blobId);
            cipher.updateAAD(aadSuffix.array());
            return cipher.doFinal(data, 0, length);
        }
    }

    private static final class DecryptStream extends InputStream {
        private final FileChannel channel;
        private final long plainSize;
        private final int chunkSize;
        private final long lastChunk;
        private final long end;
        private long position;
        private ChunkCipher cipher;
        private byte[] chunk;

        private DecryptStream(FileChannel channel, ChunkCipher cipher, long plainSize, int chunkSize,
                              long lastChunk, long start, long end) {
            this.channel = channel;
            this.cipher = cipher;
            this.plainSize = plainSize;
            this.chunkSize = chunkSize;
            this.lastChunk = lastChunk;
            this.position = start;
            this.end = end;
        }

        @Override
        public int read() {
            if (!prepareChunk()) {
                return -1;
            }
            int value = Byte.toUnsignedInt(chunk[(int) (position % chunkSize)]);
            consumed(1);
            return value;
        }

        @Override
        public int read(byte[] out, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, out.length);
            if (length == 0) {
                return 0;
            }
            if (!prepareChunk()) {
                return -1;
            }
            int chunkOffset = (int) (position % chunkSize);
            int count = (int) Math.min(Math.min(length, chunk.length - chunkOffset), end - position);
            System.arraycopy(chunk, chunkOffset, out, offset, count);
            consumed(count);
            return count;
        }

        @Override
        public void close() {
            clearChunk();
            cipher = null;
            try {
                channel.close();
            } catch (IOException e) {
                throw new StorageException("Could not close FMENC1 blob", e);
            }
        }

        private boolean prepareChunk() {
            if (position == end) {
                close();
                return false;
            }
            if (cipher == null) {
                throw new StorageException("FMENC1 decrypt stream is closed");
            }
            if (chunk == null) {
                long index = position / chunkSize;
                long fileOffset = HEADER_SIZE + index * (chunkSize + TAG_SIZE);
                int plainLength = (int) Math.min(chunkSize, plainSize - index * chunkSize);
                try {
                    chunk = decryptChunk(channel, cipher, index, index == lastChunk, fileOffset, plainLength);
                } catch (IOException | GeneralSecurityException | RuntimeException e) {
                    StorageException failure = storageFailure("Could not read or authenticate FMENC1 chunk", e);
                    fail(failure);
                    throw failure;
                } catch (Error e) {
                    fail(e);
                    throw e;
                }
            }
            return true;
        }

        private void consumed(int count) {
            position += count;
            if (position == end || position % chunkSize == 0) {
                clearChunk();
            }
        }

        private void clearChunk() {
            if (chunk != null) {
                Arrays.fill(chunk, (byte) 0);
                chunk = null;
            }
        }

        private void fail(Throwable failure) {
            clearChunk();
            cipher = null;
            closeAfterFailure(channel, failure);
        }
    }
}
