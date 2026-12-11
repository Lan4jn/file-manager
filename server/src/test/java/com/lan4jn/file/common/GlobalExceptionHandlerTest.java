package com.lan4jn.file.common;

import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.utils.ClientDisconnectUtils;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ResourceHttpMessageConverter;
import org.springframework.mock.http.MockHttpOutputMessage;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.SocketException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void shouldTreatBrokenPipeAsClientAbort() {
        assertTrue(handler.isClientAbort(new IOException("Broken pipe")));
        assertTrue(handler.isClientAbort(new AsyncRequestNotUsableException(
                "ServletOutputStream failed to write: java.io.IOException: Broken pipe")));
    }

    @Test
    void shouldNotTreatGenericExceptionAsClientAbort() {
        assertFalse(handler.isClientAbort(new IOException("disk read failed")));
    }

    @Test
    void shouldIgnoreClientAbortWithoutReturningErrorBody() {
        Result<Void> result = handler.handleException(new AsyncRequestNotUsableException(
                "ServletOutputStream failed to write: java.io.IOException: Broken pipe"), response);

        assertNull(result);
    }

    @Test
    void shouldIgnoreTomcatAbortEvenWithoutAnErrorMessage() {
        assertNull(handler.handleException(new ClientAbortException(), response));
    }

    @Test
    void shouldNotWriteAnErrorBodyForAnAbortFromTheController() throws Exception {
        MockMvcBuilders.standaloneSetup(new DisconnectedDownloadController())
                .setControllerAdvice(handler).build()
                .perform(get("/disconnected"))
                .andExpect(status().isOk())
                .andExpect(content().string(""));
    }

    @RestController
    static class DisconnectedDownloadController {
        @GetMapping("/disconnected")
        void download() throws ClientAbortException {
            throw new ClientAbortException();
        }
    }

    @Test
    void shouldIgnoreConnectionResetInAWrappedIOException() {
        assertNull(handler.handleIllegalStateException(new IllegalStateException(new IOException("Connection reset")), response));
        assertNull(handler.handleRuntimeException(new RuntimeException(new IOException("Connection reset")), response));
    }

    @Test
    void shouldRecognizeAClosedArchiveResponsePipe() throws IOException {
        try (PipedInputStream reader = new PipedInputStream();
             PipedOutputStream writer = new PipedOutputStream(reader)) {
            reader.close();
            IOException failure = assertThrows(IOException.class, () -> writer.write(1));
            assertTrue(ClientDisconnectUtils.isResponsePipeClosed(failure));
            assertFalse(ClientDisconnectUtils.isResponsePipeClosed(new IOException("disk read failed")));
        }
    }

    @Test
    void shouldKeepReportingNonIoErrorsWithSimilarMessages() {
        assertFalse(handler.isClientAbort(new IllegalArgumentException("invalid label: broken pipe")));
    }

    @Test
    void shouldNotTreatAStorageFailureAsAClientAbort() {
        StorageException failedRead = new StorageException("Cannot read storage", new IOException("Connection reset"));
        assertFalse(handler.isClientAbort(failedRead));
    }

    @Test
    void shouldKeepReportingConnectionResetWhileReadingTheDownloadSource() throws IOException {
        InputStream source = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new SocketException("Connection reset");
            }
        };
        MockHttpOutputMessage output = new MockHttpOutputMessage();
        IOException upstreamError = assertThrows(IOException.class, () -> new ResourceHttpMessageConverter()
                .write(ClientDisconnectUtils.downloadResource(source), MediaType.APPLICATION_OCTET_STREAM, output));

        assertFalse(handler.isClientAbort(upstreamError));
    }

    @Test
    void shouldCloseDownloadStreamEvenWhenClientDisconnectsDuringWrite() {
        class DownloadStream extends ByteArrayInputStream {
            private boolean closed;

            DownloadStream() {
                super(new byte[] {1, 2, 3});
            }

            @Override
            public void close() {
                closed = true;
            }
        }
        DownloadStream stream = new DownloadStream();
        MockHttpOutputMessage response = new MockHttpOutputMessage() {
            @Override
            public OutputStream getBody() {
                return new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw new ClientAbortException();
                    }
                };
            }
        };

        IOException abort = assertThrows(IOException.class, () -> new ResourceHttpMessageConverter()
                .write(ClientDisconnectUtils.downloadResource(stream), MediaType.APPLICATION_OCTET_STREAM, response));

        assertTrue(stream.closed);
        assertNull(handler.handleException(abort, this.response));
    }

    @Test
    void shouldStillReturnSystemErrorForGenericException() {
        Result<Void> body = handler.handleException(new Exception("boom"), response);
        assertEquals(500, body.getCode());
        assertEquals("系统异常", body.getMessage());
    }
}
