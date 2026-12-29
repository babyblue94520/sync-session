package pers.clare.session;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import pers.clare.test.ApplicationTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
class ResponseCommitTest {

    private static final String COOKIE = "SSESSIONID=";

    private final HttpClient client = HttpClient.newHttpClient();
    private ConfigurableApplicationContext h2Context;
    private ConfigurableApplicationContext appContext;

    @BeforeAll
    void beforeAll() {
        int h2Port = TestPorts.freePort();
        h2Context = TestH2Support.start(h2Port, "MYSQL", "responsecommit");
        appContext = SpringApplication.run(ApplicationTest.class,
                "--server.port=0",
                "--spring.profiles.active=h2",
                "--h2.port=" + h2Port,
                "--h2.dbName=responsecommit");
    }

    @AfterAll
    void afterAll() {
        if (appContext != null) appContext.close();
        if (h2Context != null) h2Context.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"writer", "println", "text", "content-length", "content-length-after-write", "redirect", "redirect-keep-buffer", "redirect-status-keep-buffer", "reset", "create-after-write"})
    void newSessionIdIsSentAndStored(String path) throws Exception {
        List<String> cookies = get(path);
        assertEquals(1, cookies.size(), path);
        assertEquals("before", storedToken(sessionId(cookies.get(0))));
    }

    @Test
    void sessionInvalidatedAfterItWasSavedIsCleared() throws Exception {
        List<String> cookies = get("invalidate-after-write");
        assertTrue(cookies.get(cookies.size() - 1).startsWith(COOKIE + ";"), cookies.toString());
    }

    @Test
    void changeMadeAfterCommitIsStored() throws Exception {
        String id = sessionId(get("change-after-commit").get(0));
        // The client may get the committed response before the request has ended.
        assertTrue(TestWait.until(Duration.ofSeconds(5), Duration.ofMillis(20), () -> "after".equals(storedToken(id))));
    }

    private List<String> get(String path) throws Exception {
        String port = appContext.getEnvironment().getProperty("local.server.port");
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/response/" + path)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString()).headers().allValues("Set-Cookie");
    }

    private static String sessionId(String cookie) {
        return cookie.substring(COOKIE.length(), cookie.indexOf(';'));
    }

    private String storedToken(String id) {
        String attributes = appContext.getBean(JdbcTemplate.class)
                .queryForObject("select attributes from test_session where id=?", String.class, id);
        return attributes.replaceAll(".*\"csrfToken\":\"([^\"]*)\".*", "$1");
    }
}
