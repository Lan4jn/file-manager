package com.lan4jn.file.storage.crypto;

import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MasterKeyRingTest {

    @TempDir
    Path tempDir;

    @Test
    void wrapsA256BitDekUsingAFreshIv() {
        StorageProperties.Local.Encryption settings = new StorageProperties.Local.Encryption();
        settings.setMasterKey(encodedKey((byte) 1));
        MasterKeyRing ring = new MasterKeyRing(settings, null);
        byte[] dek = key((byte) 2);

        MasterKeyRing.WrappedDek wrapped = ring.wrapDek(dek);

        assertEquals("v1", wrapped.kekId());
        assertEquals(12 + 32 + 16, Base64.getDecoder().decode(wrapped.encryptedDek()).length);
        assertNotEquals(wrapped.encryptedDek(), ring.wrapDek(dek).encryptedDek());
        assertArrayEquals(dek, ring.unwrapDek(wrapped.kekId(), wrapped.encryptedDek()));
    }

    @Test
    void rotatesActiveKeyWhileReadingPreviousEnvelopes() {
        String oldKey = encodedKey((byte) 1);
        StorageProperties.Local.Encryption settings = new StorageProperties.Local.Encryption();
        settings.setKeyRing(Map.of("v1", oldKey));
        MasterKeyRing oldRing = new MasterKeyRing(settings, null);
        byte[] dek = key((byte) 9);
        MasterKeyRing.WrappedDek oldEnvelope = oldRing.wrapDek(dek);

        settings.setActiveKeyId("v2");
        settings.setKeyRing(Map.of("v1", oldKey, "v2", encodedKey((byte) 2)));
        MasterKeyRing rotated = new MasterKeyRing(settings, null);

        assertEquals("v2", rotated.wrapDek(dek).kekId());
        assertArrayEquals(dek, rotated.unwrapDek(oldEnvelope.kekId(), oldEnvelope.encryptedDek()));
        assertThrows(StorageException.class, () -> rotated.unwrapDek("v2", oldEnvelope.encryptedDek()));
        assertThrows(StorageException.class, () -> rotated.unwrapDek("missing", oldEnvelope.encryptedDek()));
    }

    @Test
    void loadsTrimmedFileAndFallsBackToEnvironment() throws Exception {
        Path file = Files.writeString(tempDir.resolve("master.key"), "  " + encodedKey((byte) 7) + "\n");
        StorageProperties.Local.Encryption settings = new StorageProperties.Local.Encryption();
        settings.setMasterKeyFile(file.toString());
        byte[] dek = key((byte) 8);

        MasterKeyRing fileRing = new MasterKeyRing(settings, encodedKey((byte) 1));
        MasterKeyRing.WrappedDek envelope = fileRing.wrapDek(dek);
        settings.setMasterKeyFile(null);
        MasterKeyRing environmentRing = new MasterKeyRing(settings, encodedKey((byte) 7));

        assertArrayEquals(dek, environmentRing.unwrapDek(envelope.kekId(), envelope.encryptedDek()));
    }

    @Test
    void rejectsMissingMalformedWrongLengthOrConflictingKek() {
        StorageProperties.Local.Encryption settings = new StorageProperties.Local.Encryption();
        assertThrows(IllegalStateException.class, () -> new MasterKeyRing(settings, null));
        settings.setMasterKey("not base64!");
        assertThrows(IllegalStateException.class, () -> new MasterKeyRing(settings, null));
        settings.setMasterKey(Base64.getEncoder().encodeToString(new byte[16]));
        assertThrows(IllegalStateException.class, () -> new MasterKeyRing(settings, null));
        settings.setMasterKey(encodedKey((byte) 1));
        settings.setKeyRing(Map.of("v1", encodedKey((byte) 2)));
        assertThrows(IllegalStateException.class, () -> new MasterKeyRing(settings, null));
    }

    @Test
    void disabledEncryptionDoesNotRequireAnActiveKek() {
        StorageProperties.Local.Encryption settings = new StorageProperties.Local.Encryption();
        settings.setEnabled(false);
        MasterKeyRing ring = new MasterKeyRing(settings, null);

        assertThrows(StorageException.class, () -> ring.wrapDek(key((byte) 2)));
    }

    @Test
    void rejectsTamperedOrInvalidEnvelopesWithoutEchoingInput() {
        StorageProperties.Local.Encryption settings = new StorageProperties.Local.Encryption();
        settings.setMasterKey(encodedKey((byte) 1));
        MasterKeyRing ring = new MasterKeyRing(settings, null);
        byte[] envelope = Base64.getDecoder().decode(ring.wrapDek(key((byte) 2)).encryptedDek());
        envelope[envelope.length - 1] ^= 1;
        String modified = Base64.getEncoder().encodeToString(envelope);

        StorageException failure = assertThrows(StorageException.class, () -> ring.unwrapDek("v1", modified));

        assertFalse(failure.getMessage().contains(modified));
        assertThrows(StorageException.class, () -> ring.unwrapDek("v1", "bad!"));
        assertThrows(StorageException.class, () -> ring.wrapDek(new byte[16]));
    }

    private static String encodedKey(byte fill) {
        return Base64.getEncoder().encodeToString(key(fill));
    }

    private static byte[] key(byte fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, fill);
        return bytes;
    }
}
