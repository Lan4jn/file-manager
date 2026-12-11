package com.lan4jn.file.config;

import com.lan4jn.file.storage.MinioStorageProvider;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import com.sun.net.httpserver.HttpServer;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MinioMultipartClientTest {

    @Test
    void mapsMissingUploadFromTheStreamingPutResponse() throws Exception {
        String secret = "presigned-request-signature";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bucket-a/file.txt", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                String requestUri = exchange.getRequestURI().toString();
                byte[] response = ("<Error><Code>NoSuchUpload</Code><Message>Missing upload for " + requestUri
                        + "</Message><Resource>" + requestUri + "</Resource></Error>")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/xml");
                exchange.getResponseHeaders().set("X-Echo-Request", requestUri);
                exchange.sendResponseHeaders(404, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            MinioClient minioClient = mock(MinioClient.class);
            when(minioClient.getPresignedObjectUrl(any()))
                    .thenReturn(endpoint + "/bucket-a/file.txt?X-Amz-Signature=" + secret);
            MinioMultipartClient multipartClient = new MinioMultipartClient(
                    minioClient, endpoint, "test-key", "test-secret", 5000, 5000, 5000);
            MinioStorageProvider provider = new MinioStorageProvider(minioClient, multipartClient);

            StorageMultipartUploadNotFoundException failure = assertThrows(
                    StorageMultipartUploadNotFoundException.class, () -> provider.uploadPart(
                            "bucket-a", "file.txt", "expired-upload", 1, new ByteArrayInputStream(new byte[]{42}), 1));
            assertFalse(failure.getMessage().contains(secret));
            assertFalse(failure.getCause().toString().contains(secret));
        } finally {
            server.stop(0);
        }
    }
}
