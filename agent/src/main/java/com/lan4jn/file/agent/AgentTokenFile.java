package com.lan4jn.file.agent;

import com.lan4jn.file.utils.PrivateFileSupport;

import java.io.IOException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Pattern;

final class AgentTokenFile {
    private static final int MAX_LENGTH = 4096;
    private static final Pattern TOKEN = Pattern.compile("[!-~]{32," + MAX_LENGTH + "}");

    private AgentTokenFile() {
    }

    static String resolve(AgentProperties properties) throws IOException {
        if (properties.getToken() != null && !properties.getToken().isEmpty()) {
            return validate(properties.getToken());
        }
        if (properties.getTokenFile() == null || properties.getControlTokenFile() == null) {
            throw new IllegalArgumentException("必须配置 Agent 令牌文件和本机控制面发现文件的路径");
        }
        var target = PrivateFileSupport.prepareTarget(properties.getTokenFile());
        requireDifferentFiles(target, properties.getControlTokenFile());
        return resolveFile(target, "Admin");
    }

    static String resolveData(AgentProperties properties) throws IOException {
        AgentProperties.Data data = properties.getData();
        if (!data.isEnabled()) {
            return null;
        }
        if (data.getToken() != null && !data.getToken().isEmpty()) {
            return validate(data.getToken());
        }
        if (data.getTokenFile() == null) {
            throw new IllegalArgumentException("必须配置 Agent 数据面令牌或令牌文件路径");
        }
        Path target = PrivateFileSupport.prepareTarget(data.getTokenFile());
        requireDifferentFiles(target, properties.getTokenFile());
        requireDifferentFiles(target, properties.getControlTokenFile());
        return resolveFile(target, "Data");
    }

    private static void requireDifferentFiles(Path target, Path other) throws IOException {
        if (other == null) {
            return;
        }
        Path canonical = AgentProperties.canonicalCandidate(other);
        if (target.equals(canonical) || (Files.exists(target) && Files.exists(canonical)
                && Files.isSameFile(target, canonical))) {
            throw new IOException("Agent Admin、Data 与本机控制面的令牌文件必须分离");
        }
    }

    private static String resolveFile(Path target, String kind) throws IOException {
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            return read(target, kind);
        }
        // Only publish while holding the same lock as other Agent processes using this token file.
        try (var anchor = PrivateFileSupport.openLockAnchor(target); var lock = anchor.lock()) {
            if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                return read(target, kind);
            }
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String token = HexFormat.of().formatHex(random);
            PrivateFileSupport.writeAtomically(target, token.getBytes(StandardCharsets.US_ASCII));
            System.out.printf("[StorageAgent] 已生成 %s 令牌，请从受限文件读取：%s%n", kind, target);
            return token;
        } catch (OverlappingFileLockException e) {
            throw new IOException("另一个 Agent 正在初始化令牌文件", e);
        }
    }

    private static String read(Path target, String kind) throws IOException {
        PrivateFileSupport.requirePrivateFile(target);
        byte[] raw = PrivateFileSupport.read(target, MAX_LENGTH + 3);
        if (raw.length > MAX_LENGTH + 2) {
            throw new IOException("Agent 令牌文件超过允许长度");
        }
        String token = new String(raw, StandardCharsets.US_ASCII);
        if (token.endsWith("\r\n")) {
            token = token.substring(0, token.length() - 2);
        } else if (token.endsWith("\n")) {
            token = token.substring(0, token.length() - 1);
        }
        String valid = validate(token);
        System.out.printf("[StorageAgent] 已载入 %s 令牌，运维人员可从受限文件读取：%s%n", kind, target);
        return valid;
    }

    static String validate(String token) {
        if (!TOKEN.matcher(token).matches()) {
            throw new IllegalArgumentException("Agent Token 必须包含 32 至 4096 个不含空白的可见 ASCII 字符");
        }
        return token;
    }
}
