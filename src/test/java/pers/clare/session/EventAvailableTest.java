package pers.clare.session;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import pers.clare.session.service.SyncSessionService;
import pers.clare.test.ApplicationTest;
import pers.clare.test.session.SyncSessionEventServiceImpl;
import pers.clare.test.session.TokenSession;
import pers.clare.util.PerformanceUtil;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@DisplayName("AvailableTest")
@TestInstance(PER_CLASS)
@SpringBootTest(classes = ApplicationTest.class, args = {"--sync-session.timeout=30m","--logging.level.pers.clare.session=debug"})
class EventAvailableTest {

    private static final int H2_PORT = TestPorts.freePort();
    private static final String H2_DATABASE = "event_available";
    private static final ConfigurableApplicationContext H2_SERVER = TestH2Support.start(H2_PORT, "MYSQL", H2_DATABASE);

    @Autowired
    private SyncSessionEventServiceImpl eventService;

    @Autowired
    private SyncSessionService<TokenSession> sessionService;

    @DynamicPropertySource
    static void h2Connection(DynamicPropertyRegistry registry) {
        registry.add("h2.port", () -> H2_PORT);
        registry.add("h2.dbName", () -> H2_DATABASE);
    }

    @AfterAll
    void after() {
        H2_SERVER.close();
        SyncSessionEventServiceImpl.shutdown();
    }

    @Test
    void available() {
        var cacheAvailability = sessionService.getMetricsProvider().getCacheAvailability();
        eventService.setAvailable(true);
        assertTrue(cacheAvailability.getAsBoolean());
        TokenSession session = sessionService.create(System.currentTimeMillis(), "test", "127.0.0.1");
        sessionService.refresh(session);
        assertSame(session, sessionService.find(session.getId()));

        eventService.setAvailable(false);
        assertFalse(cacheAvailability.getAsBoolean());
        assertNotSame(session, sessionService.find(session.getId()));

        eventService.setAvailable(true);
        assertTrue(cacheAvailability.getAsBoolean());
        session = sessionService.find(session.getId());
        assertSame(session, sessionService.find(session.getId()));
    }

    @Test
    void performance() throws Exception {
        SyncSessionEventServiceImpl.reset();
        eventService.setAvailable(true);
        run();
        eventService.setAvailable(false);
        run();
        eventService.setAvailable(true);
        run();
        eventService.setAvailable(false);
        run();
        eventService.setAvailable(true);
    }

    void run() throws Exception {
        TokenSession session = sessionService.create(System.currentTimeMillis(), "test", "127.0.0.1");
        sessionService.refresh(session);
        PerformanceUtil.byCount("", 50, 1000000, (index) -> {
            assertNotNull(sessionService.find(session.getId()));
        });
    }
}
