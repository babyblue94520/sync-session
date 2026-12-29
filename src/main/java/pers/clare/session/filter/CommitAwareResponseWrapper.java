package pers.clare.session.filter;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.http.HttpHeaders;
import pers.clare.session.SyncSessionRequestContext;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.util.Objects;

public class CommitAwareResponseWrapper extends HttpServletResponseWrapper {

    // Upper bound, so the session is always saved before the characters can commit the response.
    private static final int MAX_BYTES_PER_CHAR = 4;

    private final SyncSessionRequestContext<?> sessionContext;
    private long bytesWritten;
    private long contentLength = -1;

    private PrintWriter writer;
    private ServletOutputStream outputStream;

    public CommitAwareResponseWrapper(HttpServletResponse response,
                                      SyncSessionRequestContext<?> sessionContext) {
        super(response);
        this.sessionContext = sessionContext;
    }

    private void beforeCommit() {
        sessionContext.saveSession();
    }

    public void refreshSessionIfNecessary() {
        beforeCommit();
    }

    private void beforeWrite(long length) {
        if (length <= 0) {
            return;
        }
        bytesWritten += length;
        // A write can commit the response when it reaches the buffer size or Content-Length.
        if (bytesWritten >= getBufferSize() || bytesWritten >= contentLength()) {
            beforeCommit();
        }
    }

    private long contentLength() {
        if (contentLength >= 0) {
            return contentLength;
        }
        String header = getHeader(HttpHeaders.CONTENT_LENGTH);
        if (header != null) {
            try {
                long length = Long.parseLong(header);
                if (length >= 0) {
                    return length;
                }
            } catch (NumberFormatException ignored) {
                // An invalid length does not provide a commit boundary.
            }
        }
        return Long.MAX_VALUE;
    }

    /**
     * Older Tomcat 10.1 versions do not return the length from {@link #getHeader(String)}.
     */
    private void beforeContentLength(long length) {
        contentLength = length;
        // The response also counts as committed when the length matches what was already written.
        if (length > 0 && bytesWritten >= length) {
            beforeCommit();
        }
    }

    private void beforeHeader(String name, String value) {
        if (HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)) {
            try {
                beforeContentLength(Long.parseLong(value));
            } catch (NumberFormatException ignored) {
                // An invalid length does not provide a commit boundary.
            }
        }
    }

    @Override
    public void setContentLength(int length) {
        beforeContentLength(length);
        super.setContentLength(length);
    }

    @Override
    public void setContentLengthLong(long length) {
        beforeContentLength(length);
        super.setContentLengthLong(length);
    }

    @Override
    public void setHeader(String name, String value) {
        beforeHeader(name, value);
        super.setHeader(name, value);
    }

    @Override
    public void addHeader(String name, String value) {
        beforeHeader(name, value);
        super.addHeader(name, value);
    }

    @Override
    public void setIntHeader(String name, int value) {
        beforeHeader(name, String.valueOf(value));
        super.setIntHeader(name, value);
    }

    @Override
    public void addIntHeader(String name, int value) {
        beforeHeader(name, String.valueOf(value));
        super.addIntHeader(name, value);
    }

    @Override
    public void resetBuffer() {
        super.resetBuffer();
        bytesWritten = 0;
    }

    @Override
    public void reset() {
        super.reset();
        bytesWritten = 0;
        contentLength = -1;
        sessionContext.restoreSessionId();
    }

    @Override
    public void flushBuffer() throws IOException {
        beforeCommit();
        super.flushBuffer();
    }

    @Override
    public void sendError(int sc) throws IOException {
        beforeCommit();
        super.sendError(sc);
    }

    @Override
    public void sendError(int sc, String msg) throws IOException {
        beforeCommit();
        super.sendError(sc, msg);
    }

    @Override
    public void sendRedirect(String location) throws IOException {
        beforeCommit();
        super.sendRedirect(location);
    }

    @Override
    public void sendRedirect(String location, int sc) throws IOException {
        beforeCommit();
        super.sendRedirect(location, sc);
    }

    @Override
    public void sendRedirect(String location, boolean clearBuffer) throws IOException {
        beforeCommit();
        super.sendRedirect(location, clearBuffer);
    }

    @Override
    public void sendRedirect(String location, int sc, boolean clearBuffer) throws IOException {
        beforeCommit();
        super.sendRedirect(location, sc, clearBuffer);
    }

    @Override
    public PrintWriter getWriter() throws IOException {
        if (writer == null) {
            writer = new PrintWriter(super.getWriter()) {
                @Override
                public void write(int c) {
                    beforeWrite(MAX_BYTES_PER_CHAR);
                    super.write(c);
                }

                @Override
                public void write(char[] chars, int offset, int length) {
                    beforeWrite((long) length * MAX_BYTES_PER_CHAR);
                    super.write(chars, offset, length);
                }

                @Override
                public void write(String text, int offset, int length) {
                    beforeWrite((long) length * MAX_BYTES_PER_CHAR);
                    super.write(text, offset, length);
                }

                @Override
                public void println() {
                    beforeWrite((long) System.lineSeparator().length() * MAX_BYTES_PER_CHAR);
                    super.println();
                }

                @Override
                public void flush() {
                    beforeCommit();
                    super.flush();
                }

                @Override
                public void close() {
                    beforeCommit();
                    super.close();
                }
            };
        }
        return writer;
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
        if (outputStream == null) {
            ServletOutputStream delegate = super.getOutputStream();

            outputStream = new ServletOutputStream() {

                @Override
                public void write(int b) throws IOException {
                    beforeWrite(1);
                    delegate.write(b);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    Objects.checkFromIndexSize(offset, length, bytes.length);
                    beforeWrite(length);
                    delegate.write(bytes, offset, length);
                }

                @Override
                public void write(ByteBuffer bytes) throws IOException {
                    beforeWrite(bytes.remaining());
                    delegate.write(bytes);
                }

                @Override
                public void flush() throws IOException {
                    beforeCommit();
                    delegate.flush();
                }

                @Override
                public void close() throws IOException {
                    beforeCommit();
                    delegate.close();
                }

                @Override
                public boolean isReady() {
                    return delegate.isReady();
                }

                @Override
                public void setWriteListener(WriteListener listener) {
                    delegate.setWriteListener(listener);
                }
            };
        }
        return outputStream;
    }
}
