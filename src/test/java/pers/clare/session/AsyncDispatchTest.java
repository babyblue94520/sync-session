package pers.clare.session;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import pers.clare.session.service.SyncSessionService;
import pers.clare.test.ApplicationTest;
import pers.clare.test.session.TokenSession;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

/**
 * One request can pass the filter several times, once for each dispatch.
 */
@TestInstance(PER_CLASS)
class AsyncDispatchTest {

    private static final String COOKIE = "SSESSIONID=";

    private final HttpClient client = HttpClient.newHttpClient();
    private ConfigurableApplicationContext h2Context;
    private ConfigurableApplicationContext appContext;

    @BeforeAll
    void beforeAll() {
        int h2Port = TestPorts.freePort();
        h2Context = TestH2Support.start(h2Port, "MYSQL", "asyncdispatch");
        appContext = SpringApplication.run(ApplicationTest.class,
                "--server.port=0",
                "--spring.profiles.active=h2",
                "--h2.port=" + h2Port,
                "--h2.dbName=asyncdispatch");
    }

    @AfterAll
    void afterAll() {
        if (appContext != null) appContext.close();
        if (h2Context != null) h2Context.close();
    }

    @ParameterizedTest
    @CsvSource({"ping,200", "ping-error,400"})
    void pingDoesNotExtendTheSession(String path, int status) throws Exception {
        TokenSession session = storedSession();
        long accessTime = session.getLastAccessTime();

        assertEquals(status, get(path, session.getId()).statusCode());

        assertEquals(accessTime, service().find(session.getId()).getLastAccessTime());
    }

    @Test
    void sessionCreatedBeforeAnAsyncDispatchIsKept() throws Exception {
        HttpResponse<String> response = get("create", null);

        assertEquals("before", response.body());
        List<String> cookies = response.headers().allValues("Set-Cookie");
        assertEquals(1, cookies.size(), cookies.toString());
        String id = cookies.get(0).substring(COOKIE.length(), cookies.get(0).indexOf(';'));
        assertEquals("after", service().find(id).getCsrfToken());
    }

    @Test
    void invalidatedSessionIsClearedOnce() throws Exception {
        TokenSession session = storedSession();

        List<String> cookies = get("invalidate", session.getId()).headers().allValues("Set-Cookie");

        assertEquals(1, cookies.size(), cookies.toString());
        assertTrue(cookies.get(0).startsWith(COOKIE + ";"), cookies.toString());
        assertNull(service().find(session.getId()));
    }

    private TokenSession storedSession() {
        TokenSession session = service().create(System.currentTimeMillis() - 10_000, "test", "127.0.0.1");
        service().refresh(session);
        return session;
    }

    @SuppressWarnings("unchecked")
    private SyncSessionService<TokenSession> service() {
        return appContext.getBean(SyncSessionService.class);
    }

    private HttpResponse<String> get(String path, String sessionId) throws Exception {
        String port = appContext.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/async/" + path));
        if (sessionId != null) request.header("Cookie", COOKIE + sessionId);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
