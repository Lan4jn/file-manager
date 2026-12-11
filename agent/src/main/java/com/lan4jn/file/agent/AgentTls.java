package com.lan4jn.file.agent;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HexFormat;

public record AgentTls(SSLContext context, String certSha256) {
    public static AgentTls load(AgentProperties properties) throws GeneralSecurityException, IOException {
        return load(properties.getSsl());
    }

    public static AgentTls load(AgentProperties.Ssl ssl) throws GeneralSecurityException, IOException {
        if (!ssl.isEnabled()) {
            return null;
        }
        char[] password = ssl.getKeyStorePassword() == null ? new char[0] : ssl.getKeyStorePassword().toCharArray();
        try {
            KeyStore source = KeyStore.getInstance(ssl.getKeyStoreType());
            try (var input = openKeyStore(ssl.getKeyStore())) {
                source.load(input, password);
            }
            String alias = selectAlias(source, ssl.getKeyAlias());
            var entry = source.getEntry(alias, new KeyStore.PasswordProtection(password));
            if (!(entry instanceof KeyStore.PrivateKeyEntry key)
                    || !(key.getCertificate() instanceof X509Certificate certificate)) {
                throw new GeneralSecurityException("Agent 密钥库必须包含带有 X.509 证书的私钥");
            }
            // Supply a single private key to JSSE so its leaf certificate always matches our fingerprint.
            KeyStore serving = KeyStore.getInstance("PKCS12");
            serving.load(null, password);
            serving.setKeyEntry("agent", key.getPrivateKey(), password, key.getCertificateChain());
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(serving, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            String fingerprint = HexFormat.ofDelimiter(":").withUpperCase()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
            return new AgentTls(context, fingerprint);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    static String resolveLocation(String location, Path directory) {
        if (location == null || location.isBlank() || location.startsWith("classpath:")) {
            return location;
        }
        Path file;
        if (location.startsWith("file:/")) {
            file = Path.of(URI.create(location));
        } else {
            file = Path.of(location.startsWith("file:") ? location.substring("file:".length()) : location);
        }
        return directory.resolve(file).toAbsolutePath().normalize().toUri().toString();
    }

    private static InputStream openKeyStore(String location) throws IOException {
        if (location == null || location.isBlank()) {
            throw new IllegalArgumentException("启用 TLS 时必须配置 agent.ssl.key-store");
        }
        if (location.startsWith("classpath:")) {
            String resource = location.substring("classpath:".length());
            if (!resource.startsWith("/")) {
                resource = "/" + resource;
            }
            InputStream input = AgentTls.class.getResourceAsStream(resource);
            if (input == null) {
                throw new IOException("Agent 密钥库资源不存在");
            }
            return input;
        }
        return Files.newInputStream(Path.of(URI.create(resolveLocation(location, Path.of(".")))));
    }

    private static String selectAlias(KeyStore source, String configured) throws GeneralSecurityException {
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        String selected = null;
        for (Enumeration<String> aliases = source.aliases(); aliases.hasMoreElements(); ) {
            String alias = aliases.nextElement();
            if (source.entryInstanceOf(alias, KeyStore.PrivateKeyEntry.class)) {
                if (selected != null) {
                    throw new GeneralSecurityException("Agent 密钥库有多个私钥，请显式配置 agent.ssl.key-alias");
                }
                selected = alias;
            }
        }
        if (selected == null) {
            throw new GeneralSecurityException("Agent 密钥库不包含私钥");
        }
        return selected;
    }
}
