package pers.clare.test.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pers.clare.session.SyncSessionRequestContextHolder;
import pers.clare.test.session.TokenSession;

import java.io.IOException;
import java.util.concurrent.Callable;

@RestController
@RequestMapping("async")
public class AsyncDispatchController {

    @GetMapping("ping")
    public Callable<String> ping() {
        SyncSessionRequestContextHolder.get().setPing(true);
        return () -> "ok";
    }

    @GetMapping("ping-error")
    public void pingError(HttpServletResponse response) throws IOException {
        SyncSessionRequestContextHolder.get().setPing(true);
        response.sendError(HttpServletResponse.SC_BAD_REQUEST);
    }

    @GetMapping("create")
    public void create(HttpServletRequest request, HttpServletResponse response) {
        session().setCsrfToken("before");
        request.startAsync(request, response).dispatch("/async/created");
    }

    @GetMapping("created")
    public String created() {
        TokenSession session = session();
        String token = session.getCsrfToken();
        session.setCsrfToken("after");
        return token;
    }

    @GetMapping("invalidate")
    public Callable<String> invalidate() {
        SyncSessionRequestContextHolder.get().invalidate();
        return () -> "ok";
    }

    private static TokenSession session() {
        return SyncSessionRequestContextHolder.<TokenSession>get().getSession(true);
    }
}
