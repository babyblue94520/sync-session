package pers.clare.session;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import pers.clare.test2.ApplicationTest2;
import pers.clare.urlrequest.URLRequest;
import pers.clare.urlrequest.URLRequestMethod;

import java.net.CookieManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@DisplayName("LocalSessionTest")
@TestInstance(PER_CLASS)
class LocalSessionTest {

    @TempDir
    Path storeDirectory;

    private CookieManager cookieManager;
    private String port;

    private ConfigurableApplicationContext start(boolean persistence) {
        return start(persistence, null);
    }

    private ConfigurableApplicationContext start(boolean persistence, Duration timeout) {
        List<String> args = new ArrayList<>();
        args.add("--server.port=0");
        args.add("--spring.profiles.active=local");
        args.add("--sync-session.local.persistence=" + persistence);
        args.add("--sync-session.local.path=" + storeDirectory);
        if (timeout != null) {
            args.add("--sync-session.timeout=" + timeout.toMillis() + "ms");
        }
        ConfigurableApplicationContext context = SpringApplication.run(ApplicationTest2.class, args.toArray(String[]::new));
        port = context.getEnvironment().getRequiredProperty("local.server.port");
        return context;
    }

    @BeforeEach
    void beforeEach() {
        cookieManager = new CookieManager();
    }

    @Test
    void sessionIsLostAfterRestartWithoutPersistence() {
        try (var context = start(false)) {
            assertEquals(createSession(), getToken());
        }
        try (var context = start(false)) {
            assertEquals("", getToken());
        }
    }

    @Test
    void persistence() {
        String token;
        try (var context = start(true)) {
            token = createSession();
            assertEquals(token, getToken());
        }
        try (var context = start(true)) {
            assertEquals(token, getToken());
        }
    }

    @Test
    void expiredSessionIsNotPersisted() throws Exception {
        try (var context = start(true, Duration.ofSeconds(1))) {
            assertEquals(createSession(), getToken());
            Thread.sleep(1200);
            String expiredToken = getToken();
            assertTrue(expiredToken == null || expiredToken.isEmpty());
        }
        Assertions.assertFalse(Files.exists(storeDirectory.resolve("sessions")));
    }

    private String result(String path, String method, Map<String, Object> params) {
        return URLRequest
                .build("http://localhost:" + port + "/session" + path)
                .params(params)
                .cookieManager(cookieManager)
                .method(method)
                .go()
                .getBody();
    }

    private String createSession() {
        String token = result("", URLRequestMethod.POST, Map.of("username", "test"));
        assertTrue(token != null && !token.isBlank(), "response must contain a token");
        return token;
    }

    private String getToken() {
        return result("/token", URLRequestMethod.GET, null);
    }
}
