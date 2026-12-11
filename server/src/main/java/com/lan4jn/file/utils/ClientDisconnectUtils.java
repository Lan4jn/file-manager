package com.lan4jn.file.utils;

import com.lan4jn.file.storage.StorageException;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.core.io.InputStreamResource;
import org.springframework.util.Assert;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

public final class ClientDisconnectUtils {

    private ClientDisconnectUtils() {
    }

    /** Mark source read failures so a storage-side reset is not mistaken for a response write failure. */
    public static InputStreamResource downloadResource(InputStream source) {
        Assert.notNull(source, "InputStream must not be null");
        return new InputStreamResource(new FilterInputStream(source) {
            @Override
            public int read() throws IOException {
                try {
                    return super.read();
                } catch (IOException error) {
                    throw new DownloadSourceReadException(error);
                }
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                try {
                    return super.read(buffer, offset, length);
                } catch (IOException error) {
                    throw new DownloadSourceReadException(error);
                }
            }
        });
    }

    public static boolean isClientAbort(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof StorageException || cause instanceof DownloadSourceReadException) {
                return false;
            }
            if (cause instanceof ClientAbortException || cause instanceof AsyncRequestNotUsableException) {
                return true;
            }
            if (cause instanceof IOException && cause.getMessage() != null) {
                String message = cause.getMessage().toLowerCase(Locale.ROOT);
                if (message.contains("broken pipe") || message.contains("connection reset")
                        || message.contains("servletoutputstream failed to write")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Only use for ZIP producers whose pipe reader is owned by the HTTP response. */
    public static boolean isResponsePipeClosed(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException
                    && ("Pipe closed".equals(cause.getMessage()) || "Read end dead".equals(cause.getMessage()))) {
                return true;
            }
        }
        return false;
    }

    private static final class DownloadSourceReadException extends IOException {
        private DownloadSourceReadException(IOException cause) {
            super("下载源读取失败", cause);
        }
    }
}
