package com.lan4jn.file.storage.crypto;

import com.lan4jn.file.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageSecretProtectorTest {

    private static final String CONFIG_MASTER = "FILE_MANAGER_CONFIG_SECRET";
    private static final String STORAGE_MASTER = "FILE_MANAGER_STORAGE_MASTER_KEY";
    private static final String JWT_MASTER = "示例 JWT 测试值";
    private static final String PREFIX = "enc:v1:";

    @Test
    void encryptsUtf8PlaintextWithFreshNonceAndVerifiableGcmEnvelope() throws Exception {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        String plain = "  凭据-🔐-abc \n";

        String stored = protector.protectForStorage(plain);
        String second = protector.protectForStorage(plain);

        assertTrue(stored.startsWith(PREFIX));
        assertFalse(stored.contains(plain));
        assertEquals(plain.getBytes(StandardCharsets.UTF_8).length + 12 + 16, envelope(stored).length);
        assertNotEquals(stored.substring(PREFIX.length(), PREFIX.length() + 16),
                second.substring(PREFIX.length(), PREFIX.length() + 16));
        assertEquals(plain, decryptWithMaster(stored, JWT_MASTER));
        assertEquals(plain, protector.resolve(stored));
    }

    @Test
    void selectsFirstNonblankMasterInConfiguredOrder() throws Exception {
        assertEquals("payload", decryptWithMaster(protector("jwt-fallback",
                Map.of(CONFIG_MASTER, " 配置优先 ", STORAGE_MASTER, "storage-fallback"))
                .protectForStorage("payload"), " 配置优先 "));
        assertEquals("payload", decryptWithMaster(protector("jwt-fallback",
                Map.of(CONFIG_MASTER, " \t", STORAGE_MASTER, "storage-fallback"))
                .protectForStorage("payload"), "storage-fallback"));
        assertEquals("payload", decryptWithMaster(protector("jwt-fallback",
                Map.of(STORAGE_MASTER, " \t"))
                .protectForStorage("payload"), "jwt-fallback"));
    }

    @Test
    void rejectsEncryptionAndDecryptionWithoutMaster() {
        StorageSecretProtector noMaster = protector(" \t", Map.of());
        String stored = protector(JWT_MASTER, Map.of()).protectForStorage("payload");

        assertTrue(assertThrows(StorageException.class, () -> noMaster.protectForStorage("payload"))
                .getMessage().contains("主密钥"));
        assertTrue(assertThrows(StorageException.class, () -> noMaster.resolve(stored))
                .getMessage().contains("主密钥"));
    }

    @Test
    void preservesEnvironmentReferenceAndReadsCurrentValueOnlyOnResolve() {
        Map<String, String> env = new HashMap<>();
        StorageSecretProtector protector = protector(null, env);
        String reference = "env:STORAGE_TEST_TOKEN";

        assertEquals(reference, protector.protectForStorage(reference));
        env.put("STORAGE_TEST_TOKEN", "  first-secret  ");
        assertEquals("  first-secret  ", protector.resolve(reference));
        env.put("STORAGE_TEST_TOKEN", "second-secret");
        assertEquals("second-secret", protector.resolve(reference));
    }

    @Test
    void missingAndBlankEnvironmentValuesFailClearly() {
        StorageSecretProtector protector = protector(null, Map.of("BLANK", " \t"));

        assertTrue(assertThrows(StorageException.class, () -> protector.resolve("env:MISSING"))
                .getMessage().contains("环境变量"));
        assertTrue(assertThrows(StorageException.class, () -> protector.resolve("env:BLANK"))
                .getMessage().contains("环境变量"));
    }

    @Test
    void preservesFileReferenceAndResolvesTrimmedFirstUtf8Line(@TempDir Path directory) throws Exception {
        StorageSecretProtector protector = protector(null, Map.of());
        Path file = directory.resolve("token 例.txt");
        String reference = "file:" + file;

        assertEquals(reference, protector.protectForStorage(reference));
        Files.writeString(file, " \t首行凭据 \t\r\nignored-second-line", StandardCharsets.UTF_8);
        assertEquals("首行凭据", protector.resolve(reference));
    }

    @Test
    void missingFileDoesNotExposePath(@TempDir Path directory) {
        StorageSecretProtector protector = protector(null, Map.of());
        String reference = "file:" + directory.resolve("sensitive-path.txt");

        StorageException failure = assertThrows(StorageException.class, () -> protector.resolve(reference));

        assertTrue(failure.getMessage().contains("文件"));
        assertFalse(failure.getMessage().contains("sensitive-path"));
        assertNull(failure.getCause());
    }

    @Test
    void rejectsEmptyFirstLineInsteadOfLookingAtLaterLines(@TempDir Path directory) throws Exception {
        StorageSecretProtector protector = protector(null, Map.of());
        Path file = Files.writeString(directory.resolve("first-line.txt"), "  \nsecret-on-next-line");

        StorageException failure = assertThrows(StorageException.class, () -> protector.resolve("file:" + file));

        assertTrue(failure.getMessage().contains("首行"));
        assertFalse(failure.getMessage().contains("secret-on-next-line"));
        assertNull(failure.getCause());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r", "\r\n"})
    void ignoresInvalidUtf8AfterFirstLine(String separator, @TempDir Path directory) throws Exception {
        StorageSecretProtector protector = protector(null, Map.of());
        byte[] firstLine = (" \t有效首行 \t" + separator).getBytes(StandardCharsets.UTF_8);
        byte[] content = Arrays.copyOf(firstLine, firstLine.length + 1);
        content[firstLine.length] = (byte) 0xff;
        Path file = Files.write(directory.resolve("invalid-later.txt"), content);

        assertEquals("有效首行", protector.resolve("file:" + file));
    }

    @Test
    void rejectsUnreadableUtf8WithoutLeakingDecoderException(@TempDir Path directory) throws Exception {
        StorageSecretProtector protector = protector(null, Map.of());
        Path file = Files.write(directory.resolve("bad-utf8.txt"), new byte[]{(byte) 0xff});

        StorageException failure = assertThrows(StorageException.class, () -> protector.resolve("file:" + file));

        assertTrue(failure.getMessage().contains("文件"));
        assertNull(failure.getCause());
    }

    @ParameterizedTest
    @ValueSource(ints = {0xd800, 0xdc00})
    void rejectsUnpairedSurrogatesInPlaintextWithoutSilentlyReplacingThem(int codeUnit) {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        String plain = "sensitive-plaintext-" + (char) codeUnit;

        StorageException failure = assertThrows(StorageException.class, () -> protector.protectForStorage(plain));

        assertFalse(failure.getMessage().contains("sensitive-plaintext"));
        assertNull(failure.getCause());
    }

    @Test
    void rejectsUnpairedSurrogateInSelectedMasterRatherThanReplacingOrFallingBack() {
        String master = "sensitive-master-" + (char) 0xd800;

        StorageException failure = assertThrows(StorageException.class,
                () -> protector(JWT_MASTER, Map.of(CONFIG_MASTER, master)));

        assertFalse(failure.getMessage().contains("sensitive-master"));
        assertNull(failure.getCause());
    }

    @Test
    void rejectsAuthenticatedCiphertextContainingInvalidUtf8() throws Exception {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        byte[] nonce = new byte[12];
        byte[] key = MessageDigest.getInstance("SHA-256").digest(JWT_MASTER.getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] ciphertext = cipher.doFinal(new byte[]{(byte) 0xff});
        byte[] envelope = Arrays.copyOf(nonce, nonce.length + ciphertext.length);
        System.arraycopy(ciphertext, 0, envelope, nonce.length, ciphertext.length);
        String stored = PREFIX + Base64.getEncoder().encodeToString(envelope);

        StorageException failure = assertThrows(StorageException.class, () -> protector.resolve(stored));

        assertFalse(failure.getMessage().contains(stored));
        assertNull(failure.getCause());
        assertThrows(StorageException.class, () -> protector.protectForStorage(stored));
    }

    @Test
    void protectingAnAuthenticatedEnvelopeAgainKeepsItUnchanged() {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        String stored = protector.protectForStorage("payload");

        assertEquals(stored, protector.protectForStorage(stored));
    }

    @Test
    void detectsModifiedNonceCiphertextAndTagOnReadAndRepeatedProtection() {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        String stored = protector.protectForStorage("sensitive original payload");
        int lastByte = envelope(stored).length - 1;
        for (int index : new int[]{0, 12, lastByte}) {
            byte[] bytes = envelope(stored);
            bytes[index] ^= 1;
            String changed = PREFIX + Base64.getEncoder().encodeToString(bytes);

            StorageException failure = assertThrows(StorageException.class, () -> protector.resolve(changed));
            assertTrue(failure.getMessage().contains("认证"));
            assertFalse(failure.getMessage().contains(changed));
            assertFalse(failure.getMessage().contains("sensitive original payload"));
            assertNull(failure.getCause());
            assertThrows(StorageException.class, () -> protector.protectForStorage(changed));
        }
    }

    @Test
    void rejectsNonCanonicalBase64InsteadOfAcceptingAnAlteredEnvelope() {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        String unpadded = protector.protectForStorage("x").replace("=", "");

        assertThrows(StorageException.class, () -> protector.resolve(unpadded));
        assertThrows(StorageException.class, () -> protector.protectForStorage(unpadded));
    }

    @Test
    void wrongMasterFailsWithoutFallingBackToJwtOrExposingInputs() {
        String stored = protector(JWT_MASTER, Map.of()).protectForStorage("payload");
        StorageSecretProtector wrong = protector(JWT_MASTER, Map.of(CONFIG_MASTER, "sensitive other master"));

        StorageException failure = assertThrows(StorageException.class, () -> wrong.resolve(stored));

        assertFalse(failure.getMessage().contains(stored));
        assertFalse(failure.getMessage().contains("sensitive other master"));
        assertNull(failure.getCause());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t", "env:", "env:BAD NAME", "file:", "file:  ", "file:bad\0path",
            "enc:", "enc:v2:some-opaque-value", "enc:v1:sensitive!malformed", "enc:v1:YQ=="})
    void rejectsEmptyOrMalformedValuesForStorageAndResolution(String input) {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());

        assertThrows(StorageException.class, () -> protector.protectForStorage(input));
        StorageException failure = assertThrows(StorageException.class, () -> protector.resolve(input));
        assertFalse(failure.getMessage().contains("sensitive!malformed"));
        assertNull(failure.getCause());
    }

    @Test
    void refusesUnprotectedPlaintextOnRead() {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        String raw = "raw legacy secret";

        StorageException failure = assertThrows(StorageException.class, () -> protector.resolve(raw));

        assertFalse(failure.getMessage().contains(raw));
    }

    @Test
    void masksPlaintextCiphertextAndInvalidReferencesWithoutDereferencing() {
        StorageSecretProtector protector = protector(JWT_MASTER, Map.of());
        String mask = StorageSecretProtector.maskForDisplay("plain-sensitive-value");

        assertFalse(mask.isBlank());
        assertNotEquals("plain-sensitive-value", mask);
        assertEquals(mask, StorageSecretProtector.maskForDisplay(protector.protectForStorage("another secret")));
        assertEquals(mask, StorageSecretProtector.maskForDisplay("env:bad sensitive value"));
        assertEquals(mask, StorageSecretProtector.maskForDisplay("enc:v1:opaque!"));
        assertEquals(mask, StorageSecretProtector.maskForDisplay(null));
        assertEquals("env:NOT_DEFINED", StorageSecretProtector.maskForDisplay("env:NOT_DEFINED"));
        assertEquals("file:missing file", StorageSecretProtector.maskForDisplay("file:missing file"));
    }

    private static StorageSecretProtector protector(String jwtSecret, Map<String, String> env) {
        return new StorageSecretProtector(jwtSecret, env::get);
    }

    private static byte[] envelope(String stored) {
        return Base64.getDecoder().decode(stored.substring(PREFIX.length()));
    }

    private static String decryptWithMaster(String stored, String master) throws Exception {
        byte[] bytes = envelope(stored);
        byte[] key = MessageDigest.getInstance("SHA-256").digest(master.getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, bytes, 0, 12));
        return new String(cipher.doFinal(bytes, 12, bytes.length - 12), StandardCharsets.UTF_8);
    }
}
