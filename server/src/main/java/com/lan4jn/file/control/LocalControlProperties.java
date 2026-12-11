package com.lan4jn.file.control;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Objects;

@Component
@ConfigurationProperties(prefix = "storage.control")
public class LocalControlProperties {
    static final String LOOPBACK = "127.0.0.1";

    private boolean enabled = true;
    private String host = LOOPBACK;
    private int port = 19081;
    private Path tokenFile = Path.of("./data/local-control.token");

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        if (!LOOPBACK.equals(host)) {
            throw new IllegalArgumentException("storage.control.host 只允许 127.0.0.1");
        }
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("storage.control.port 必须在 0 到 65535 之间");
        }
        this.port = port;
    }

    public Path getTokenFile() {
        return tokenFile;
    }

    public void setTokenFile(Path tokenFile) {
        this.tokenFile = Objects.requireNonNull(tokenFile);
    }
}
