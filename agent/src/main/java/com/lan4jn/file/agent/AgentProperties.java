package com.lan4jn.file.agent;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

public class AgentProperties {

    private String bind = "127.0.0.1";
    private int port = 19091;
    private Ssl ssl = new Ssl();
    private String token;
    private Path tokenFile = Path.of("./data/agent.token");
    private Path controlTokenFile = Path.of("./data/local-control.token");
    private Data data = new Data();

    public void validate() {
        if (bind == null || bind.isBlank() || !bind.equals(bind.strip())) {
            throw new IllegalArgumentException("agent.bind 必须为有效的监听地址");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("agent.port 必须在 0 至 65535 之间");
        }
        if (data.isEnabled()) {
            data.validate();
            Path realRoot;
            try {
                realRoot = canonicalCandidate(data.getRootDir());
            } catch (IOException e) {
                throw new IllegalArgumentException("无法安全校验 Agent 数据根目录", e);
            }
            rejectTokenWithinDataRoot(realRoot, tokenFile);
            rejectTokenWithinDataRoot(realRoot, controlTokenFile);
            rejectTokenWithinDataRoot(realRoot, data.getTokenFile());
        }
    }

    private void rejectTokenWithinDataRoot(Path realRoot, Path file) {
        if (file == null) {
            return;
        }
        Path absolute = file.toAbsolutePath().normalize();
        try {
            if (absolute.startsWith(data.getRootDir()) || canonicalCandidate(absolute).startsWith(realRoot)) {
                throw new IllegalArgumentException("Agent 凭据文件不得位于数据面存储根目录内");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("无法安全校验 Agent 凭据文件路径", e);
        }
    }

    // Resolve directory aliases even when the leaf (e.g. a token to be generated) does not exist yet.
    static Path canonicalCandidate(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        for (Path ancestor = absolute; ancestor != null; ancestor = ancestor.getParent()) {
            try {
                return ancestor.toRealPath().resolve(ancestor.relativize(absolute));
            } catch (NoSuchFileException ignored) {
                // Continue to the closest existing parent.
            }
        }
        throw new IOException("没有可以校验的路径上级目录");
    }

    public InetAddress resolveBindAddress() throws UnknownHostException {
        // Treat localhost as a literal loopback rather than trusting DNS or hosts file entries.
        return InetAddress.getByName("localhost".equals(bind) ? "127.0.0.1" : bind);
    }

    public String getBind() { return bind; }
    public void setBind(String bind) { this.bind = bind; }
    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }
    public Ssl getSsl() { return ssl; }
    public void setSsl(Ssl ssl) { this.ssl = Objects.requireNonNull(ssl); }
    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public Path getTokenFile() { return tokenFile; }
    public void setTokenFile(Path tokenFile) { this.tokenFile = tokenFile; }
    public Path getControlTokenFile() { return controlTokenFile; }
    public void setControlTokenFile(Path controlTokenFile) { this.controlTokenFile = controlTokenFile; }
    public Data getData() { return data; }
    public void setData(Data data) { this.data = Objects.requireNonNull(data); }

    public static class Data {
        private boolean enabled;
        private Path rootDir;
        private boolean readOnly;
        private long minFreeSpaceBytes = 536870912L;
        private int trashRetentionDays = 7;
        private String token;
        private Path tokenFile = Path.of("./data/agent-data.token");
        private List<String> corsAllowedOrigins = List.of();

        private void validate() {
            if (rootDir == null || !rootDir.isAbsolute()) {
                throw new IllegalArgumentException("启用 Agent 数据面时必须指定绝对路径 agent.data.root-dir");
            }
            rootDir = rootDir.normalize();
            if (rootDir.equals(rootDir.getRoot())) {
                throw new IllegalArgumentException("Agent 数据面必须使用独立存储目录，不能使用文件系统根目录");
            }
            if (minFreeSpaceBytes < 0 || trashRetentionDays < 0) {
                throw new IllegalArgumentException("Agent 数据面的磁盘水位和回收站保留天数不能为负数");
            }
            for (String value : corsAllowedOrigins) {
                URI origin = URI.create(value);
                if (!("https".equals(origin.getScheme()) || "http".equals(origin.getScheme()))
                        || origin.getHost() == null || origin.getRawUserInfo() != null
                        || !"".equals(origin.getRawPath()) || origin.getRawQuery() != null
                        || origin.getRawFragment() != null || origin.getPort() > 65535
                        || origin.getPort() == 0 || origin.getRawAuthority().endsWith(":")) {
                    throw new IllegalArgumentException("agent.data.cors-allowed-origins 只接受精确的 HTTP(S) Origin");
                }
            }
        }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public Path getRootDir() { return rootDir; }
        public void setRootDir(Path rootDir) { this.rootDir = rootDir; }
        public boolean isReadOnly() { return readOnly; }
        public void setReadOnly(boolean readOnly) { this.readOnly = readOnly; }
        public long getMinFreeSpaceBytes() { return minFreeSpaceBytes; }
        public void setMinFreeSpaceBytes(long minFreeSpaceBytes) { this.minFreeSpaceBytes = minFreeSpaceBytes; }
        public int getTrashRetentionDays() { return trashRetentionDays; }
        public void setTrashRetentionDays(int trashRetentionDays) { this.trashRetentionDays = trashRetentionDays; }
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
        public Path getTokenFile() { return tokenFile; }
        public void setTokenFile(Path tokenFile) { this.tokenFile = tokenFile; }
        public List<String> getCorsAllowedOrigins() { return corsAllowedOrigins; }
        public void setCorsAllowedOrigins(List<String> corsAllowedOrigins) {
            this.corsAllowedOrigins = List.copyOf(corsAllowedOrigins);
        }
    }

    public static class Ssl {
        private boolean enabled = true;
        private String keyStore = "file:./config/ssl/keystore.p12";
        private String keyStorePassword = "changeit";
        private String keyStoreType = "PKCS12";
        private String keyAlias;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getKeyStore() { return keyStore; }
        public void setKeyStore(String keyStore) { this.keyStore = keyStore; }
        public String getKeyStorePassword() { return keyStorePassword; }
        public void setKeyStorePassword(String keyStorePassword) { this.keyStorePassword = keyStorePassword; }
        public String getKeyStoreType() { return keyStoreType; }
        public void setKeyStoreType(String keyStoreType) { this.keyStoreType = keyStoreType; }
        public String getKeyAlias() { return keyAlias; }
        public void setKeyAlias(String keyAlias) { this.keyAlias = keyAlias; }
    }
}
