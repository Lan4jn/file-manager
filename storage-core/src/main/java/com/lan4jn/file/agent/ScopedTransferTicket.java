package com.lan4jn.file.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lan4jn.file.storage.fs.RawFsPaths;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Pattern;

/** Signed, short-lived browser capability for one file and one HTTP method. */
public final class ScopedTransferTicket {
    public static final int MAX_EXPIRY_SECONDS = 900;
    private static final int MAX_TICKET_LENGTH = 12 * 1024;
    private static final int SHA256_BYTES = 32;
    private static final int NONCE_BYTES = 16;
    private static final String ALGORITHM = "HmacSHA256";
    private static final byte[] KEY_CONTEXT = "lan4jn-agent-direct-ticket-v1".getBytes(StandardCharsets.US_ASCII);
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final Pattern BASE64_URL = Pattern.compile("[A-Za-z0-9_-]+");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private ScopedTransferTicket() {
    }

    public static String issue(String dataToken, String action, String zone, String key, int expirySeconds,
                               String fileName, Long maxSize) {
        return issue(dataToken, action, zone, key, expirySeconds, fileName, maxSize, Clock.systemUTC());
    }

    static String issue(String dataToken, String action, String zone, String key, int expirySeconds,
                        String fileName, Long maxSize, Clock clock) {
        if (expirySeconds < 1 || expirySeconds > MAX_EXPIRY_SECONDS) {
            throw invalid();
        }
        long now = clock.instant().getEpochSecond();
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        Payload payload = new Payload(action, zone, key, now + expirySeconds, fileName, maxSize,
                ENCODER.encodeToString(nonce));
        validate(payload, action, now);
        try {
            byte[] body = JSON.writeValueAsBytes(payload);
            String ticket = ENCODER.encodeToString(body) + "." + ENCODER.encodeToString(sign(dataToken, body));
            if (ticket.length() > MAX_TICKET_LENGTH) {
                throw invalid();
            }
            return ticket;
        } catch (IOException e) {
            throw new IllegalStateException("传输票据无法签发", e);
        }
    }

    public static Payload verify(String dataToken, String ticket, String action) {
        return verify(dataToken, ticket, action, Clock.systemUTC());
    }

    static Payload verify(String dataToken, String ticket, String action, Clock clock) {
        if (ticket == null || ticket.length() > MAX_TICKET_LENGTH) {
            throw invalid();
        }
        int separator = ticket.indexOf('.');
        if (separator < 1 || separator != ticket.lastIndexOf('.')) {
            throw invalid();
        }
        byte[] body = decode(ticket.substring(0, separator));
        byte[] signature = decode(ticket.substring(separator + 1));
        if (signature.length != SHA256_BYTES || !MessageDigest.isEqual(sign(dataToken, body), signature)) {
            throw invalid();
        }
        try {
            Payload payload = JSON.readValue(body, Payload.class);
            validate(payload, action, clock.instant().getEpochSecond());
            return payload;
        } catch (IOException e) {
            throw invalid();
        }
    }

    private static void validate(Payload payload, String action, long now) {
        if (payload == null || !("GET".equals(action) || "PUT".equals(action))
                || !Objects.equals(payload.action(), action) || payload.exp() <= now
                || payload.exp() > now + MAX_EXPIRY_SECONDS || !RawFsPaths.validZone(payload.zone())
                || !RawFsPaths.validFileKey(payload.key()) || payload.nonce() == null
                || decode(payload.nonce()).length != NONCE_BYTES) {
            throw invalid();
        }
        if ("GET".equals(action)) {
            String name = payload.fileName();
            if (payload.maxSize() != null || (name != null && (name.length() > 1024 || name.isBlank()
                    || name.chars().anyMatch(c -> Character.isISOControl(c) || c == '/' || c == '\\')))) {
                throw invalid();
            }
        } else if (payload.fileName() != null || (payload.maxSize() != null && payload.maxSize() < 0)) {
            throw invalid();
        }
    }

    private static byte[] decode(String part) {
        if (!BASE64_URL.matcher(part).matches()) {
            throw invalid();
        }
        byte[] value = DECODER.decode(part);
        if (!ENCODER.encodeToString(value).equals(part)) {
            throw invalid();
        }
        return value;
    }

    private static byte[] sign(String dataToken, byte[] body) {
        if (dataToken == null || dataToken.isEmpty()) {
            throw invalid();
        }
        byte[] key = mac(dataToken.getBytes(StandardCharsets.UTF_8), KEY_CONTEXT);
        return mac(key, body);
    }

    private static byte[] mac(byte[] key, byte[] body) {
        try {
            Mac hmac = Mac.getInstance(ALGORITHM);
            hmac.init(new SecretKeySpec(key, ALGORITHM));
            return hmac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Java 运行时不支持 HMAC-SHA256", e);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("无效或过期的传输票据");
    }

    public record Payload(String action, String zone, String key, long exp, String fileName, Long maxSize,
                          String nonce) {
    }
}
