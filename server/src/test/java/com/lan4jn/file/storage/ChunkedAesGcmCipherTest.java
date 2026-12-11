package com.lan4jn.file.storage;

import com.lan4jn.file.storage.crypto.ChunkedAesGcmCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkedAesGcmCipherTest {

    private static final int CHUNK = 65_536;
    private static final int HEADER = 32;
    private static final int TAG = 16;
    private static final int STRIDE = CHUNK + TAG;
    private static final String BLOB = "blob-文件";
    private static final byte[] KEY = bytes(32, 7);
    private static final byte[] NONCE = HexFormat.of().parseHex("01020304a0b0c0d0");

    @TempDir
    Path temp;

    private final ChunkedAesGcmCipher cipher = new ChunkedAesGcmCipher();

    @ParameterizedTest
    @ValueSource(ints = {0, 1, CHUNK - 1, CHUNK, CHUNK + 1, 2 * CHUNK, 3 * CHUNK + 19})
    void roundTripsLengthsAndReportsPlaintextDigest(int size) throws Exception {
        byte[] plain = bytes(size, 11);
        Path file = temp.resolve("blob");
        var result = encrypt(file, plain, KEY, NONCE, CHUNK);
        long expectedStored = HEADER + size + (long) TAG * Math.max(1, (size + CHUNK - 1) / CHUNK);

        assertEquals(size, result.plainSize());
        assertEquals(expectedStored, result.storedSize());
        assertEquals(expectedStored, Files.size(file));
        assertEquals(sha256(plain), result.sha256());
        assertArrayEquals(plain, read(file, size, null, null));
    }

    @Test
    void usesSpecifiedWireFormatAndLastFlag() throws Exception {
        byte[] plain = bytes(CHUNK + 3, 29);
        Path file = temp.resolve("format");
        encrypt(file, plain, KEY, NONCE, CHUNK);
        byte[] wire = Files.readAllBytes(file);

        assertArrayEquals(HexFormat.of().parseHex("464d454e433101000001000001020304a0b0c0d0000000000000000000000000"),
                Arrays.copyOf(wire, HEADER));
        assertArrayEquals(referenceChunk(Arrays.copyOf(plain, CHUNK), 0, false),
                Arrays.copyOfRange(wire, HEADER, HEADER + STRIDE));
        assertArrayEquals(referenceChunk(Arrays.copyOfRange(plain, CHUNK, plain.length), 1, true),
                Arrays.copyOfRange(wire, HEADER + STRIDE, wire.length));
    }

    @Test
    void acceptsMaximumChunkSize() throws Exception {
        byte[] plain = bytes(4_194_305, 31);
        Path file = temp.resolve("max-chunk");
        var result = encrypt(file, plain, KEY, NONCE, 4_194_304);
        assertEquals(HEADER + plain.length + 2L * TAG, result.storedSize());
        assertArrayEquals(plain, read(file, plain.length, null, null));
    }

    @Test
    void readsExactRangesWithinAndAcrossChunks() throws Exception {
        byte[] plain = bytes(2 * CHUNK + 53, 41);
        Path file = temp.resolve("ranges");
        encrypt(file, plain, KEY, NONCE, CHUNK);

        assertArrayEquals(Arrays.copyOfRange(plain, 11, 34), read(file, plain.length, 11L, 23L));
        assertArrayEquals(Arrays.copyOfRange(plain, CHUNK - 9, CHUNK + 22),
                read(file, plain.length, CHUNK - 9L, 31L));
        assertArrayEquals(Arrays.copyOf(plain, CHUNK), read(file, plain.length, null, (long) CHUNK));
        assertArrayEquals(Arrays.copyOfRange(plain, 2 * CHUNK, plain.length),
                read(file, plain.length, 2L * CHUNK, null));
        assertArrayEquals(new byte[0], read(file, plain.length, 42L, 0L));
        assertArrayEquals(new byte[0], read(file, plain.length, (long) plain.length, null));
        try (InputStream in = cipher.openDecryptStream(file, BLOB, KEY, plain.length, CHUNK - 1L, 2L)) {
            assertEquals(0, in.read(new byte[0]));
            assertEquals(Byte.toUnsignedInt(plain[CHUNK - 1]), in.read());
            assertEquals(Byte.toUnsignedInt(plain[CHUNK]), in.read());
            assertEquals(-1, in.read());
            assertEquals(-1, in.read());
        }
    }

    @Test
    void neverNeedsOtherChunksForRange() throws Exception {
        byte[] plain = bytes(3 * CHUNK + 40, 43);
        Path file = temp.resolve("sparse-read");
        encrypt(file, plain, KEY, NONCE, CHUNK);
        flipByte(file, HEADER + 9);
        flipByte(file, HEADER + 2 * STRIDE + 6);
        flipByte(file, HEADER + 3 * STRIDE + 39);

        assertArrayEquals(Arrays.copyOfRange(plain, CHUNK + 11, CHUNK + 47),
                read(file, plain.length, CHUNK + 11L, 36L));
        assertThrows(StorageException.class, () -> read(file, plain.length, CHUNK - 1L, 36L));
        assertThrows(StorageException.class, () -> read(file, plain.length, 2L * CHUNK - 1, 36L));
    }

    @Test
    void rejectsRangeOutsidePlaintextWithoutOverflow() throws Exception {
        Path file = temp.resolve("invalid-range");
        encrypt(file, bytes(100, 47), KEY, NONCE, CHUNK);

        assertThrows(StorageException.class, () -> read(file, 100, -1L, null));
        assertThrows(StorageException.class, () -> read(file, 100, null, -1L));
        assertThrows(StorageException.class, () -> read(file, 100, 101L, 0L));
        assertThrows(StorageException.class, () -> read(file, 100, 98L, 3L));
        assertThrows(StorageException.class, () -> read(file, 100, 98L, Long.MAX_VALUE));
        assertThrows(StorageException.class, () -> read(file, Long.MAX_VALUE, null, null));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 6, 7, 8, 20, 31})
    void rejectsMalformedHeaderFields(int fieldOffset) throws Exception {
        Path file = temp.resolve("bad-header");
        encrypt(file, bytes(21, 53), KEY, NONCE, CHUNK);
        flipByte(file, fieldOffset);
        assertThrows(StorageException.class, () -> read(file, 21, null, null));
    }

    @Test
    void rejectsAlteredBaseNonceOrKey() throws Exception {
        Path file = temp.resolve("nonce");
        encrypt(file, bytes(21, 59), KEY, NONCE, CHUNK);
        assertThrows(StorageException.class, () -> {
            try (InputStream in = cipher.openDecryptStream(file, BLOB, bytes(32, 17), 21, null, null)) {
                in.readAllBytes();
            }
        });
        flipByte(file, 12);
        assertThrows(StorageException.class, () -> read(file, 21, null, null));
    }

    @Test
    void authenticatesEmptyFileEvenThoughNoBytesAreReturned() throws Exception {
        Path file = temp.resolve("empty");
        encrypt(file, new byte[0], KEY, NONCE, CHUNK);
        assertArrayEquals(referenceChunk(new byte[0], 0, true),
                Arrays.copyOfRange(Files.readAllBytes(file), HEADER, HEADER + TAG));
        flipByte(file, HEADER + TAG - 1);
        assertThrows(StorageException.class, () -> read(file, 0, null, null));
    }

    @Test
    void doesNotExposePlaintextFromAChunkThatFailsAuthentication() throws Exception {
        byte[] plain = bytes(CHUNK + 31, 61);
        Path file = temp.resolve("bad-tag");
        encrypt(file, plain, KEY, NONCE, CHUNK);
        flipByte(file, HEADER + STRIDE + 31 + TAG - 1);

        byte[] destination = new byte[2 * CHUNK];
        Arrays.fill(destination, (byte) 77);
        try (InputStream in = cipher.openDecryptStream(file, BLOB, KEY, plain.length, null, null)) {
            assertEquals(CHUNK, in.read(destination));
            assertArrayEquals(Arrays.copyOf(plain, CHUNK), Arrays.copyOf(destination, CHUNK));
            assertThrows(StorageException.class, () -> in.read(destination, CHUNK, CHUNK));
            byte[] untouched = new byte[CHUNK];
            Arrays.fill(untouched, (byte) 77);
            assertArrayEquals(untouched, Arrays.copyOfRange(destination, CHUNK, destination.length));
            assertThrows(StorageException.class, () -> in.read(destination, CHUNK, CHUNK));
        }
    }

    @Test
    void rejectsCrossBlobSubstitution() throws Exception {
        byte[] plain = bytes(CHUNK + 7, 67);
        Path file = temp.resolve("cross-blob");
        encrypt(file, plain, KEY, NONCE, CHUNK);
        assertThrows(StorageException.class, () -> {
            try (InputStream in = cipher.openDecryptStream(file, "another-blob", KEY, plain.length, null, null)) {
                in.readAllBytes();
            }
        });
    }

    @Test
    void rejectsCopyOfChunkFromDifferentFile() throws Exception {
        int size = 2 * CHUNK;
        Path file = temp.resolve("splice-target");
        Path source = temp.resolve("splice-source");
        encrypt(file, bytes(size, 71), KEY, NONCE, CHUNK);
        encrypt(source, bytes(size, 73), KEY, bytes(8, 19), CHUNK);
        byte[] wire = Files.readAllBytes(file);
        System.arraycopy(Files.readAllBytes(source), HEADER, wire, HEADER, STRIDE);
        Files.write(file, wire);
        assertThrows(StorageException.class, () -> read(file, size, null, null));
    }

    @Test
    void rejectsReorderedNonFinalChunks() throws Exception {
        byte[] plain = bytes(3 * CHUNK, 79);
        Path file = temp.resolve("swapped");
        encrypt(file, plain, KEY, NONCE, CHUNK);
        byte[] wire = Files.readAllBytes(file);
        byte[] first = Arrays.copyOfRange(wire, HEADER, HEADER + STRIDE);
        System.arraycopy(wire, HEADER + STRIDE, wire, HEADER, STRIDE);
        System.arraycopy(first, 0, wire, HEADER + STRIDE, STRIDE);
        Files.write(file, wire);
        assertThrows(StorageException.class, () -> read(file, plain.length, null, null));
    }

    @Test
    void rejectsTruncationAndTrailingBytesBeforeAnyRangeIsRead() throws Exception {
        byte[] plain = bytes(CHUNK + 31, 83);
        Path file = temp.resolve("bad-length");
        encrypt(file, plain, KEY, NONCE, CHUNK);
        byte[] wire = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(wire, HEADER - 1));
        assertThrows(StorageException.class, () -> cipher.openDecryptStream(file, BLOB, KEY, plain.length, 0L, 1L));
        Files.write(file, Arrays.copyOf(wire, wire.length - 1));
        assertThrows(StorageException.class, () -> cipher.openDecryptStream(file, BLOB, KEY, plain.length, 0L, 1L));
        Files.write(file, Arrays.copyOf(wire, wire.length + 1));
        assertThrows(StorageException.class, () -> cipher.openDecryptStream(file, BLOB, KEY, plain.length, 0L, 1L));
    }

    @Test
    void lastFlagRejectsTruncationEvenWithForgedPlainSize() throws Exception {
        Path file = temp.resolve("full-chunk-truncation");
        encrypt(file, bytes(CHUNK + 13, 89), KEY, NONCE, CHUNK);
        try (FileChannel channel = FileChannel.open(file, WRITE)) {
            channel.truncate(HEADER + STRIDE);
        }
        assertThrows(StorageException.class, () -> read(file, CHUNK, null, null));
    }

    @Test
    void handlesTruncationAfterOpenAndRejectsReadsAfterClose() throws Exception {
        Path file = temp.resolve("close");
        int size = CHUNK + 31;
        encrypt(file, bytes(size, 91), KEY, NONCE, CHUNK);
        try (InputStream in = cipher.openDecryptStream(file, BLOB, KEY, size, null, null);
             FileChannel out = FileChannel.open(file, WRITE)) {
            out.truncate(HEADER);
            assertThrows(StorageException.class, in::read);
            in.close();
            assertThrows(StorageException.class, in::read);
        }
        Path another = temp.resolve("explicit-close");
        encrypt(another, bytes(size, 93), KEY, bytes(8, 23), CHUNK);
        InputStream closed = cipher.openDecryptStream(another, BLOB, KEY, size, null, null);
        closed.close();
        assertDoesNotThrow(closed::close);
        assertThrows(StorageException.class, closed::read);
    }

    @ParameterizedTest
    @ValueSource(ints = {CHUNK - 1, CHUNK, CHUNK + 21})
    void mergesAlignedPartsWithoutChangingCiphertext(int lastPartSize) throws Exception {
        byte[] first = bytes(CHUNK, 97);
        byte[] last = bytes(lastPartSize, 101);
        Path p1 = temp.resolve("part1");
        Path p2 = temp.resolve("part2");
        var r1 = encryptPart(p1, first, 0, false);
        var r2 = encryptPart(p2, last, 1, true);
        assertEquals(first.length, r1.plainSize());
        assertEquals(STRIDE, r1.storedSize());
        assertEquals(sha256(first), r1.sha256());
        assertEquals(last.length, r2.plainSize());
        assertEquals(last.length + (last.length <= CHUNK ? TAG : 2L * TAG), r2.storedSize());
        assertEquals(sha256(last), r2.sha256());

        Path merged = temp.resolve("merged");
        try (FileChannel out = FileChannel.open(merged, CREATE_NEW, WRITE)) {
            cipher.mergeEncryptedParts(List.of(p1, p2), out, CHUNK, NONCE);
            assertTrue(out.isOpen());
        }
        byte[] combinedCiphertext = concat(Files.readAllBytes(p1), Files.readAllBytes(p2));
        assertArrayEquals(combinedCiphertext, Arrays.copyOfRange(Files.readAllBytes(merged), HEADER,
                HEADER + combinedCiphertext.length));
        byte[] combinedPlain = concat(first, last);
        assertArrayEquals(combinedPlain, read(merged, combinedPlain.length, null, null));
        assertArrayEquals(Arrays.copyOfRange(combinedPlain, CHUNK - 3, CHUNK + 4),
                read(merged, combinedPlain.length, CHUNK - 3L, 7L));
    }

    @Test
    void acceptsOnlySingleEmptyFinalPart() throws Exception {
        Path empty = temp.resolve("part-empty");
        assertEquals(TAG, encryptPart(empty, new byte[0], 0, true).storedSize());
        Path file = temp.resolve("merged-empty");
        try (FileChannel out = FileChannel.open(file, CREATE_NEW, WRITE)) {
            cipher.mergeEncryptedParts(List.of(empty), out, CHUNK, NONCE);
        }
        assertArrayEquals(new byte[0], read(file, 0, null, null));
        assertThrows(StorageException.class,
                () -> encryptPart(temp.resolve("extra-tail"), new byte[0], 1, true));
        assertThrows(StorageException.class,
                () -> encryptPart(temp.resolve("non-final-empty"), new byte[0], 0, false));
    }

    @Test
    void rejectsInvalidPartGeometryWithoutTryingToReencrypt() throws Exception {
        Path unaligned = temp.resolve("non-final-unaligned");
        assertThrows(StorageException.class, () -> encryptPart(unaligned, new byte[17], 0, false));
        Path invalid = Files.write(temp.resolve("too-short"), new byte[TAG - 1]);
        Path valid = temp.resolve("valid-first");
        encryptPart(valid, bytes(CHUNK, 101), 0, false);
        Path tailTag = Files.write(temp.resolve("extra-tag"), new byte[TAG]);
        assertMergeRejected(List.of(), "missing-parts");
        assertMergeRejected(List.of(invalid, valid), "misaligned-merge");
        assertMergeRejected(List.of(valid, invalid), "truncated-tail");
        assertMergeRejected(List.of(valid, tailTag), "empty-tail");
    }

    @Test
    void independentFilesCanBeDecryptedAndConcatenatedForUnalignedStaging() throws Exception {
        byte[] first = bytes(CHUNK + 31, 103);
        byte[] second = bytes(23, 107);
        Path firstFile = temp.resolve("staged-1");
        Path secondFile = temp.resolve("staged-2");
        byte[] secondNonce = bytes(8, 29);
        encrypt(firstFile, first, KEY, NONCE, CHUNK);
        encrypt(secondFile, second, KEY, secondNonce, CHUNK);
        try (InputStream one = cipher.openDecryptStream(firstFile, BLOB, KEY, first.length, null, null);
             InputStream two = cipher.openDecryptStream(secondFile, BLOB, KEY, second.length, null, null);
             InputStream joined = new java.io.SequenceInputStream(one, two)) {
            assertArrayEquals(concat(first, second), joined.readAllBytes());
        }
    }

    @Test
    void supportsUnsignedChunkIndexWithoutRollover() throws Exception {
        Path lastPart = temp.resolve("max-index");
        byte[] plain = bytes(13, 109);
        encryptPart(lastPart, plain, 0xffff_ffffL, true);
        assertArrayEquals(referenceChunk(plain, -1, true), Files.readAllBytes(lastPart));

        assertThrows(StorageException.class,
                () -> encryptPart(temp.resolve("negative-index"), plain, -1, true));
        assertThrows(StorageException.class,
                () -> encryptPart(temp.resolve("index-too-high"), plain, 0x1_0000_0000L, true));
        assertThrows(StorageException.class,
                () -> encryptPart(temp.resolve("index-rollover"), new byte[CHUNK + 1], 0xffff_ffffL, true));
        assertThrows(StorageException.class,
                () -> encryptPart(temp.resolve("no-slot-for-final"), new byte[CHUNK], 0xffff_ffffL, false));
    }

    @Test
    void validatesInputLengthAndLeavesCallerResourcesOpen() throws Exception {
        for (int actualSize : new int[]{2, 3, 4}) {
            byte[] nonce = bytes(8, actualSize);
            TrackingInput in = new TrackingInput(bytes(actualSize, 113));
            try (FileChannel out = FileChannel.open(temp.resolve("size-" + actualSize), CREATE_NEW, WRITE)) {
                if (actualSize == 3) {
                    assertEquals(3, cipher.encryptStream(in, out, BLOB, KEY, 3, CHUNK, nonce).plainSize());
                } else {
                    assertThrows(StorageException.class, () -> cipher.encryptStream(in, out, BLOB, KEY, 3, CHUNK, nonce));
                }
                assertTrue(out.isOpen());
                assertFalse(in.closed);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {16, 24})
    void rejectsNon256BitKeysForWholeBlobWrites(int keyLength) throws Exception {
        try (FileChannel out = FileChannel.open(temp.resolve("weak-full"), CREATE_NEW, WRITE)) {
            assertThrows(StorageException.class, () -> cipher.encryptStream(new ByteArrayInputStream(new byte[]{1}),
                    out, BLOB, bytes(keyLength, 123), 1, CHUNK, NONCE));
            assertEquals(0, out.size());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {16, 24})
    void rejectsNon256BitKeysForPartWrites(int keyLength) throws Exception {
        try (FileChannel out = FileChannel.open(temp.resolve("weak-part"), CREATE_NEW, WRITE)) {
            assertThrows(StorageException.class, () -> cipher.encryptPartStream(new ByteArrayInputStream(new byte[]{1}),
                    out, BLOB, bytes(keyLength, 125), 1, CHUNK, NONCE, 0, true));
            assertEquals(0, out.size());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {16, 24})
    void refusesAuthenticCiphertextThatUsesANon256BitKey(int keyLength) throws Exception {
        byte[] weakKey = bytes(keyLength, 127);
        byte[] ciphertext = referenceChunk(new byte[]{1}, 0, true, weakKey);
        byte[] header = HexFormat.of().parseHex("464d454e433101000001000001020304a0b0c0d0000000000000000000000000");
        Path file = Files.write(temp.resolve("weak-ciphertext"), concat(header, ciphertext));
        assertThrows(StorageException.class, () -> {
            try (InputStream in = cipher.openDecryptStream(file, BLOB, weakKey, 1, null, null)) {
                in.readAllBytes();
            }
        });
    }

    @Test
    void validatesEncryptionParametersBeforeWritingHeader() throws Exception {
        Path file = temp.resolve("invalid-params");
        try (FileChannel out = FileChannel.open(file, CREATE_NEW, WRITE)) {
            InputStream in = new ByteArrayInputStream(new byte[0]);
            assertThrows(StorageException.class, () -> cipher.encryptStream(in, out, BLOB, KEY, -1, CHUNK, NONCE));
            assertThrows(StorageException.class, () -> cipher.encryptStream(in, out, BLOB, KEY, 0, CHUNK - 1, NONCE));
            assertThrows(StorageException.class, () -> cipher.encryptStream(in, out, BLOB, KEY, 0, 4_194_305, NONCE));
            assertThrows(StorageException.class, () -> cipher.encryptStream(in, out, BLOB, KEY, 0, CHUNK, new byte[7]));
            assertThrows(StorageException.class,
                    () -> cipher.encryptStream(in, out, BLOB, new byte[15], 0, CHUNK, NONCE));
            assertThrows(StorageException.class,
                    () -> cipher.encryptStream(in, out, BLOB, KEY, (1L << 32) * CHUNK + 1, CHUNK, NONCE));
            assertThrows(StorageException.class,
                    () -> cipher.encryptStream(in, out, "\ud800", KEY, 0, CHUNK, NONCE));
            assertEquals(0, out.size());
        }
    }

    private void assertMergeRejected(List<Path> parts, String output) throws IOException {
        try (FileChannel out = FileChannel.open(temp.resolve(output), CREATE_NEW, WRITE)) {
            assertThrows(StorageException.class, () -> cipher.mergeEncryptedParts(parts, out, CHUNK, NONCE));
            assertTrue(out.isOpen());
        }
    }

    private ChunkedAesGcmCipher.WriteResult encrypt(Path file, byte[] plain, byte[] key, byte[] nonce, int chunk)
            throws IOException {
        try (FileChannel out = FileChannel.open(file, CREATE_NEW, WRITE)) {
            return cipher.encryptStream(new ByteArrayInputStream(plain), out, BLOB, key, plain.length, chunk, nonce);
        }
    }

    private ChunkedAesGcmCipher.WriteResult encryptPart(Path file, byte[] plain, long index, boolean last)
            throws IOException {
        try (FileChannel out = FileChannel.open(file, CREATE_NEW, WRITE)) {
            return cipher.encryptPartStream(new ByteArrayInputStream(plain), out, BLOB, KEY, plain.length, CHUNK,
                    NONCE, index, last);
        }
    }

    private byte[] read(Path file, long size, Long offset, Long length) throws IOException {
        try (InputStream in = cipher.openDecryptStream(file, BLOB, KEY, size, offset, length)) {
            return in.readAllBytes();
        }
    }

    private static byte[] referenceChunk(byte[] plain, int index, boolean last) throws Exception {
        return referenceChunk(plain, index, last, KEY);
    }

    private static byte[] referenceChunk(byte[] plain, int index, boolean last, byte[] key) throws Exception {
        byte[] iv = ByteBuffer.allocate(12).put(NONCE).putInt(index).array();
        byte[] id = BLOB.getBytes(StandardCharsets.UTF_8);
        byte[] aad = ByteBuffer.allocate(id.length + 5).put(id).putInt(index).put((byte) (last ? 1 : 0)).array();
        Cipher reference = Cipher.getInstance("AES/GCM/NoPadding");
        reference.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        reference.updateAAD(aad);
        return reference.doFinal(plain);
    }

    private static void flipByte(Path file, int at) throws IOException {
        byte[] wire = Files.readAllBytes(file);
        wire[at] ^= 1;
        Files.write(file, wire);
    }

    private static String sha256(byte[] input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] result = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, result, left.length, right.length);
        return result;
    }

    private static byte[] bytes(int size, int seed) {
        byte[] value = new byte[size];
        new Random(seed).nextBytes(value);
        return value;
    }

    private static final class TrackingInput extends ByteArrayInputStream {
        private boolean closed;

        private TrackingInput(byte[] bytes) {
            super(bytes);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
