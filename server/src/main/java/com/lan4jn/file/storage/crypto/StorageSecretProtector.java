package com.lan4jn.file.storage.crypto;

import com.lan4jn.file.storage.StorageException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 存储连接凭据的持久化保护及运行时解析。 */
@Component
public final class StorageSecretProtector {

    private static final String ENV_PREFIX = "env:";
    private static final String FILE_PREFIX = "file:";
    private static final String ENCRYPTED_PREFIX = "enc:";
    private static final String V1_PREFIX = "enc:v1:";
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final String MASK = "******";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MIN_ENVELOPE_BYTES = NONCE_BYTES + TAG_BITS / Byte.SIZE + 1;

    private final Function<String, String> environment;
    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public StorageSecretProtector(@Value("${jwt.secret:}") String jwtSecret) {
        this(jwtSecret, System::getenv);
    }

    public StorageSecretProtector(String jwtSecret, Function<String, String> environment) {
        this.environment = Objects.requireNonNull(environment, "environment");
        String master = readEnvironment("FILE_MANAGER_CONFIG_SECRET");
        if (isBlank(master)) {
            master = readEnvironment("FILE_MANAGER_STORAGE_MASTER_KEY");
        }
        if (isBlank(master)) {
            master = jwtSecret;
        }
        key = isBlank(master) ? null : deriveKey(master);
    }

    /**
     * 拒绝空白和畸形值；引用原样存储，已有密文通过认证后原样返回。
     * {@code env:}、{@code file:} 和 {@code enc:} 是保留前缀，不作为普通明文处理。
     */
    public String protectForStorage(String value) {
        requireValue(value);
        if (value.startsWith(ENV_PREFIX)) {
            envName(value);
            return value;
        }
        if (value.startsWith(FILE_PREFIX)) {
            filePath(value);
            return value;
        }
        if (value.startsWith(ENCRYPTED_PREFIX)) {
            decrypt(value);
            return value;
        }
        return encrypt(value);
    }

    /** 仅解析引用或认证过的密文，不接受未保护的明文。 */
    public String resolve(String stored) {
        requireValue(stored);
        if (stored.startsWith(ENV_PREFIX)) {
            String value = readEnvironment(envName(stored));
            if (isBlank(value)) {
                throw new StorageException("存储凭据引用的环境变量不存在或为空");
            }
            return value;
        }
        if (stored.startsWith(FILE_PREFIX)) {
            return readFile(filePath(stored));
        }
        if (stored.startsWith(ENCRYPTED_PREFIX)) {
            return decrypt(stored).toString();
        }
        throw new StorageException("存储凭据既不是引用也不是受保护的密文");
    }

    /** 只接收持久化值，不接收未经保护的表单值。合法引用原样展示而不解析，其余值统一掩码。 */
    public static String maskForDisplay(String stored) {
        if (stored == null) {
            return MASK;
        }
        try {
            if (stored.startsWith(ENV_PREFIX)) {
                envName(stored);
                return stored;
            }
            if (stored.startsWith(FILE_PREFIX)) {
                filePath(stored);
                return stored;
            }
        } catch (StorageException ignored) {
            // 畸形引用可能包含明文，不能展示。
        }
        return MASK;
    }

    private String encrypt(String value) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] plaintext = encodeUtf8(value, "存储凭据无法编码为 UTF-8");
        try {
            byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(plaintext);
            byte[] envelope = Arrays.copyOf(nonce, NONCE_BYTES + ciphertext.length);
            System.arraycopy(ciphertext, 0, envelope, NONCE_BYTES, ciphertext.length);
            return V1_PREFIX + Base64.getEncoder().encodeToString(envelope);
        } catch (GeneralSecurityException e) {
            throw new StorageException("无法加密存储凭据");
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private CharBuffer decrypt(String stored) {
        if (!stored.startsWith(V1_PREFIX)) {
            throw new StorageException("存储凭据密文版本不受支持或格式不正确");
        }
        String payload = stored.substring(V1_PREFIX.length());
        byte[] envelope;
        try {
            envelope = Base64.getDecoder().decode(payload);
        } catch (IllegalArgumentException e) {
            throw new StorageException("存储凭据密文 Base64 格式不正确");
        }
        if (envelope.length < MIN_ENVELOPE_BYTES || !Base64.getEncoder().encodeToString(envelope).equals(payload)) {
            throw new StorageException("存储凭据密文格式不正确");
        }
        byte[] plaintext;
        try {
            plaintext = cipher(Cipher.DECRYPT_MODE, envelope).doFinal(envelope, NONCE_BYTES, envelope.length - NONCE_BYTES);
        } catch (GeneralSecurityException e) {
            throw new StorageException("存储凭据密文认证失败");
        }
        try {
            return decodeUtf8(plaintext);
        } catch (CharacterCodingException e) {
            throw new StorageException("存储凭据密文内容不是有效的 UTF-8");
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private Cipher cipher(int mode, byte[] noncePrefix) throws GeneralSecurityException {
        if (key == null) {
            throw new StorageException("未配置存储凭据主密钥，请设置 FILE_MANAGER_CONFIG_SECRET、"
                    + "FILE_MANAGER_STORAGE_MASTER_KEY 或 jwt.secret");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, noncePrefix, 0, NONCE_BYTES));
        return cipher;
    }

    private static SecretKey deriveKey(String master) {
        byte[] source = encodeUtf8(master, "存储凭据主密钥无法编码为 UTF-8");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(source);
            try {
                return new SecretKeySpec(digest, "AES");
            } finally {
                Arrays.fill(digest, (byte) 0);
            }
        } catch (GeneralSecurityException e) {
            throw new StorageException("无法派生存储凭据密钥");
        } finally {
            Arrays.fill(source, (byte) 0);
        }
    }

    private String readEnvironment(String name) {
        try {
            return environment.apply(name);
        } catch (RuntimeException e) {
            throw new StorageException("无法读取存储凭据环境变量");
        }
    }

    private static String envName(String reference) {
        String name = reference.substring(ENV_PREFIX.length());
        if (!ENV_NAME.matcher(name).matches()) {
            throw new StorageException("存储凭据的环境变量引用格式不正确");
        }
        return name;
    }

    private static Path filePath(String reference) {
        String path = reference.substring(FILE_PREFIX.length());
        if (path.isBlank()) {
            throw new StorageException("存储凭据的文件引用路径不能为空");
        }
        try {
            return Path.of(path);
        } catch (InvalidPathException e) {
            throw new StorageException("存储凭据的文件引用路径格式不正确");
        }
    }

    private static String readFile(Path path) {
        String value;
        try (BufferedInputStream input = new BufferedInputStream(Files.newInputStream(path))) {
            ByteArrayOutputStream firstLine = new ByteArrayOutputStream();
            int next;
            while ((next = input.read()) != -1 && next != '\r' && next != '\n') {
                firstLine.write(next);
            }
            value = decodeUtf8(firstLine.toByteArray()).toString().trim();
        } catch (NoSuchFileException e) {
            throw new StorageException("存储凭据引用的文件不存在");
        } catch (IOException | SecurityException e) {
            throw new StorageException("无法读取存储凭据文件");
        }
        if (value.isBlank()) {
            throw new StorageException("存储凭据文件首行为空");
        }
        return value;
    }

    private static byte[] encodeUtf8(String value, String errorMessage) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            if (encoded.hasArray()) {
                Arrays.fill(encoded.array(), (byte) 0);
            }
            return bytes;
        } catch (CharacterCodingException e) {
            throw new StorageException(errorMessage);
        }
    }

    private static CharBuffer decodeUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
    }

    private static void requireValue(String value) {
        if (isBlank(value)) {
            throw new StorageException("存储凭据不能为空");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
