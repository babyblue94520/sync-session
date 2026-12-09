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

    private final SyncSessionRequestContext<?> sessionContext;
    private boolean invoked = false;
    private long bytesWritten;

    private PrintWriter writer;
    private ServletOutputStream outputStream;

    public CommitAwareResponseWrapper(HttpServletResponse response,
                                      SyncSessionRequestContext<?> sessionContext) {
        super(response);
        this.sessionContext = sessionContext;
    }

    private void beforeCommit() {
        if (!invoked) {
            invoked = true;
            sessionContext.refreshSession();
        }
    }

    public void refreshSessionIfNecessary() {
        beforeCommit();
    }

    private void beforeWrite(int length) {
        if (invoked || length == 0) {
            return;
        }
        bytesWritten += length;
        // A write can commit the response when it reaches the buffer size or Content-Length.
        if (bytesWritten >= getBufferSize() || bytesWritten >= contentLength()) {
            beforeCommit();
        }
    }

    private long contentLength() {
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

    @Override
    public void resetBuffer() {
        super.resetBuffer();
        bytesWritten = 0;
    }

    @Override
    public void reset() {
        super.reset();
        bytesWritten = 0;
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
    public PrintWriter getWriter() throws IOException {
        if (writer == null) {
            writer = new PrintWriter(super.getWriter()) {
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
