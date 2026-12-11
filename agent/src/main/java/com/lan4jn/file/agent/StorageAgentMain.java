package com.lan4jn.file.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Properties;

public final class StorageAgentMain {
    private StorageAgentMain() {
    }

    public static void main(String[] args) {
        try {
            start(args);
        } catch (IOException | GeneralSecurityException failure) {
            throw new IllegalStateException("无法启动独立存储 Agent", failure);
        }
    }

    private static void start(String[] args) throws IOException, GeneralSecurityException {
        AgentProperties properties = AgentConfig.load(Path.of("."), System.getenv(), args);
        AgentTls tls = AgentTls.load(properties);
        String token = AgentTokenFile.resolve(properties);
        var json = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        // JDK HttpServer reads these once, before the first listener is created in the Agent JVM.
        configureHttpServer(System.getProperties(), properties.getData().isEnabled());
        var gateway = new AgentStorageGateway(properties, json);
        StorageAgentServer server = null;
        try {
            var listener = new StorageAgentServer(properties, token, tls, gateway, json);
            server = listener;
            listener.start();
            Runtime.getRuntime().addShutdownHook(new Thread(listener::close, "storage-agent-shutdown"));
            System.out.printf("[StorageAgent] %s 监听 %s，端口 %d%n", tls != null ? "HTTPS" : "HTTP",
                    properties.getBind(), listener.getPort());
            if (tls != null) {
                System.out.println("[StorageAgent] TLS 证书 SHA-256 指纹：" + tls.certSha256());
            }
        } catch (Exception | Error failure) {
            try {
                if (server == null) {
                    gateway.close();
                } else {
                    server.close();
                }
            } catch (Exception | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    static void configureHttpServer(Properties systemProperties, boolean dataEnabled) {
        systemProperties.putIfAbsent("sun.net.httpserver.maxReqTime", dataEnabled ? "3600" : "20");
        // Leave room for the discovery probe, a five-minute maintenance call and its response.
        systemProperties.putIfAbsent("sun.net.httpserver.maxRspTime", dataEnabled ? "3600" : "330");
        systemProperties.putIfAbsent("jdk.httpserver.maxConnections", "128");
    }
}
