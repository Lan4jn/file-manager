package com.lan4jn.file.storage.remote;

import okhttp3.HttpUrl;

import java.net.URI;

/** The URL rules shared by persisted Remote Agent settings and the data-plane client. */
public final class RemoteAgentUrl {
    private RemoteAgentUrl() {
    }

    public static HttpUrl parse(String value, boolean allowPath) {
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        HttpUrl url = HttpUrl.parse(value);
        if (url == null || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65_535 || uri.getRawAuthority().endsWith(":")
                || (!allowPath && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) {
            throw invalid();
        }
        return url;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("无效的远程 Agent 地址");
    }
}
