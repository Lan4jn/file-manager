package com.lan4jn.file.storage.crypto;

import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageProperties;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Resolves versioned AES KEKs and stores DEKs as authenticated envelopes. */
public final class MasterKeyRing {

    private static final String MASTER_KEY_ENV = "FILE_MANAGER_STORAGE_MASTER_KEY";
    private static final int AES_KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int ENVELOPE_BYTES = IV_BYTES + AES_KEY_BYTES + TAG_BYTES;

    private final SecureRandom random = new SecureRandom();
    private final String activeKeyId;
    private final Map<String, SecretKey> keys;

    public MasterKeyRing(StorageProperties.Local.Encryption settings) {
        this(settings, System.getenv(MASTER_KEY_ENV));
    }

    MasterKeyRing(StorageProperties.Local.Encryption settings, String environmentMasterKey) {
        activeKeyId = validateId(settings.getActiveKeyId());
        Map<String, SecretKey> configured = new LinkedHashMap<>();
        settings.getKeyRing().forEach((id, key) -> configured.put(validateId(id), decodeKey(id, key)));

        String explicit = nonBlank(settings.getMasterKey());
        String keyFile = nonBlank(settings.getMasterKeyFile());
        if (explicit == null && keyFile != null) {
            explicit = readKeyFile(keyFile);
        }
        if (explicit != null) {
            SecretKey key = decodeKey(activeKeyId, explicit);
            SecretKey previous = configured.putIfAbsent(activeKeyId, key);
            if (previous != null && !previous.equals(key)) {
                throw new IllegalStateException("为同一个活动 KEK ID 配置了不同的密钥: " + activeKeyId);
            }
        } else if (!configured.containsKey(activeKeyId) && nonBlank(environmentMasterKey) != null) {
            configured.put(activeKeyId, decodeKey(activeKeyId, environmentMasterKey));
        }
        if (settings.isEnabled() && !configured.containsKey(activeKeyId)) {
            throw new IllegalStateException("未配置本地存储活动 KEK: " + activeKeyId);
        }
        keys = Map.copyOf(configured);
    }

    public WrappedDek wrapDek(byte[] plainDek) {
        if (plainDek == null || plainDek.length != AES_KEY_BYTES) {
            throw new StorageException("存储 DEK 必须为 256 位");
        }
        SecretKey kek = requireKey(activeKeyId);
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, kek, iv).doFinal(plainDek);
            byte[] envelope = ByteBuffer.allocate(ENVELOPE_BYTES).put(iv).put(encrypted).array();
            return new WrappedDek(activeKeyId, Base64.getEncoder().encodeToString(envelope));
        } catch (GeneralSecurityException e) {
            throw new StorageException("无法封装存储 DEK", e);
        }
    }

    public byte[] unwrapDek(String kekId, String wrappedDek) {
        SecretKey kek = requireKey(kekId);
        byte[] envelope;
        try {
            envelope = wrappedDek == null ? new byte[0] : Base64.getDecoder().decode(wrappedDek);
        } catch (IllegalArgumentException e) {
            throw new StorageException("存储 DEK 信封不是有效的 Base64");
        }
        if (envelope.length != ENVELOPE_BYTES) {
            throw new StorageException("存储 DEK 信封长度无效");
        }
        byte[] iv = Arrays.copyOf(envelope, IV_BYTES);
        try {
            return cipher(Cipher.DECRYPT_MODE, kek, iv).doFinal(envelope, IV_BYTES, envelope.length - IV_BYTES);
        } catch (GeneralSecurityException e) {
            throw new StorageException("存储 DEK 信封认证失败", e);
        }
    }

    private SecretKey requireKey(String id) {
        SecretKey key = id == null ? null : keys.get(id);
        if (key == null) {
            throw new StorageException("未找到存储 KEK: " + id);
        }
        return key;
    }

    private static Cipher cipher(int mode, SecretKey key, byte[] iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * Byte.SIZE, iv));
        return cipher;
    }

    private static String readKeyFile(String file) {
        try {
            return Files.readString(Path.of(file)).trim();
        } catch (IOException | InvalidPathException e) {
            throw new IllegalStateException("无法读取本地存储 KEK 文件", e);
        }
    }

    private static SecretKey decodeKey(String id, String encoded) {
        byte[] decoded;
        try {
            decoded = encoded == null ? new byte[0] : Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("存储 KEK 不是有效的 Base64: " + id);
        }
        try {
            if (decoded.length != AES_KEY_BYTES) {
                throw new IllegalStateException("存储 KEK 必须为 256 位: " + id);
            }
            return new SecretKeySpec(decoded, "AES");
        } finally {
            Arrays.fill(decoded, (byte) 0);
        }
    }

    private static String validateId(String id) {
        if (id == null || id.isBlank() || id.length() > 64 || !id.equals(id.trim())) {
            throw new IllegalStateException("存储 KEK ID 必须非空且最多 64 字符");
        }
        return id;
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public record WrappedDek(String kekId, String encryptedDek) {
    }
}
