package pers.clare.test.controller;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pers.clare.session.SyncSessionRequestContextHolder;
import pers.clare.test.session.TokenSession;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("response")
public class ResponseCommitController {

    @GetMapping("writer")
    public void writer(HttpServletResponse response) throws IOException {
        session();
        response.getWriter().write("x".repeat(100_000));
    }

    @GetMapping("println")
    public void println(HttpServletResponse response) throws IOException {
        session();
        for (int i = 0; i < 20_000; i++) {
            response.getWriter().println();
        }
    }

    @GetMapping("text")
    public String text() {
        session();
        return "text";
    }

    @GetMapping("content-length")
    public void contentLength(HttpServletResponse response) throws IOException {
        session();
        response.setContentLength(2);
        response.getOutputStream().write("ok".getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("content-length-after-write")
    public void contentLengthAfterWrite(HttpServletResponse response) throws IOException {
        session();
        response.getOutputStream().write("ok".getBytes(StandardCharsets.UTF_8));
        response.setHeader("Content-Length", "2");
    }

    @GetMapping("redirect")
    public void redirect(HttpServletResponse response) throws IOException {
        session();
        response.sendRedirect("/session/token", HttpServletResponse.SC_SEE_OTHER);
    }

    @GetMapping("redirect-keep-buffer")
    public void redirectKeepBuffer(HttpServletResponse response) throws IOException {
        session();
        response.sendRedirect("/session/token", false);
    }

    @GetMapping("redirect-status-keep-buffer")
    public void redirectStatusKeepBuffer(HttpServletResponse response) throws IOException {
        session();
        response.sendRedirect("/session/token", HttpServletResponse.SC_SEE_OTHER, false);
    }

    @GetMapping("reset")
    public void reset(HttpServletResponse response) throws IOException {
        session();
        response.getWriter().write("x".repeat(3_000));
        response.reset();
    }

    @GetMapping("create-after-write")
    public void createAfterWrite(HttpServletResponse response) throws IOException {
        SyncSessionRequestContextHolder.get().getSession();
        response.getWriter().write("x".repeat(3_000));
        session();
    }

    @GetMapping("invalidate-after-write")
    public void invalidateAfterWrite(HttpServletResponse response) throws IOException {
        session();
        response.getWriter().write("x".repeat(3_000));
        SyncSessionRequestContextHolder.get().invalidate();
    }

    @GetMapping("change-after-commit")
    public void changeAfterCommit(HttpServletResponse response) throws IOException {
        TokenSession session = session();
        response.getOutputStream().write("ok".getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
        session.setCsrfToken("after");
    }

    private static TokenSession session() {
        TokenSession session = SyncSessionRequestContextHolder.<TokenSession>get().getSession(true);
        session.setCsrfToken("before");
        return session;
    }
}
