package pers.clare.session.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import pers.clare.session.SyncSessionRequestContext;
import pers.clare.session.SyncSessionRequestContextHolder;
import pers.clare.session.configuration.SyncSessionProperties;
import pers.clare.session.event.SyncSessionEventService;
import pers.clare.session.listener.SessionAsyncListener;
import pers.clare.session.store.SyncSessionDataSourceStore;
import pers.clare.test.session.TokenSession;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Several nodes sharing one database. Uses H2 unless SESSION_TEST_JDBC_URL, SESSION_TEST_USERNAME
 * and SESSION_TEST_PASSWORD point to MySQL or PostgreSQL. Each test creates and drops its own table.
 */
class SessionStoreConsistencyTest {

    private static final long MINUTE = Duration.ofMinutes(1).toMillis();
    private static final Duration TIMEOUT = Duration.ofMinutes(30);

    private static final String JDBC_URL = System.getenv("SESSION_TEST_JDBC_URL");

    private final long now = System.currentTimeMillis();
    private final String tableName = "test_session_" + UUID.randomUUID().toString().substring(0, 8);
    private final List<Node> nodes = new ArrayList<>();
    private DataSource dataSource = JDBC_URL == null ? h2("") : external();

    @AfterEach
    void afterEach() throws Exception {
        SyncSessionRequestContextHolder.clear();
        for (Node node : nodes) node.destroy();
        new JdbcTemplate(dataSource).execute("drop table if exists " + tableName);
    }

    @Test
    void flushingAnOlderAccessTimeKeepsTheNewerOne() {
        Node a = node(TIMEOUT);
        Node b = node(TIMEOUT);
        TokenSession onA = stored(a, now - 20 * MINUTE);
        TokenSession onB = b.find(onA.getId());
        onA.setLastAccessTime(now - 19 * MINUTE);
        onB.setLastAccessTime(now);

        b.batchJob(now);
        a.batchJob(now);

        assertEquals(now, read(onA.getId()).getLastAccessTime());
    }

    @Test
    void savingAnOlderAccessTimeKeepsTheNewerOne() {
        Node a = node(TIMEOUT);
        TokenSession onA = stored(a, now - 20 * MINUTE);
        TokenSession onB = node(TIMEOUT).find(onA.getId());
        onB.setLastAccessTime(now);
        onB.setCsrfToken("b");
        nodes.get(1).refresh(onB);

        onA.setCsrfToken("a");
        a.refresh(onA);

        TokenSession saved = read(onA.getId());
        assertEquals("a", saved.getCsrfToken());
        assertEquals(now, saved.getLastAccessTime());
    }

    @Test
    void accessDuringFlushStaysPending() {
        String id = stored(node(TIMEOUT), now - 20 * MINUTE).getId();
        TokenSession accessedMeanwhile = new TokenSession() {
            private int reads;

            @Override
            public long getLastAccessTime() {
                return reads++ == 0 ? now - MINUTE : now;
            }
        };
        accessedMeanwhile.setId(id);

        store().updateLastAccessTime(List.of(accessedMeanwhile));

        assertEquals(now - MINUTE, read(id).getLastAccessTime());
        assertEquals(now - MINUTE, accessedMeanwhile.getLastUpdateAccessTime());
    }

    @Test
    void slowRequestDoesNotMoveAccessTimeBack() {
        Node node = node(TIMEOUT);
        TokenSession session = stored(node, now);
        SyncSessionRequestContext<TokenSession> slow = context(node, session.getId());
        slow.getSession();
        long latest = now + MINUTE;
        session.setLastAccessTime(latest);

        new SessionAsyncListener(slow).onComplete(null);

        assertEquals(latest, session.getLastAccessTime());
    }

    @Test
    void changesByConcurrentRequestsAreAllStored() throws Exception {
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        AtomicInteger updates = new AtomicInteger();
        Node node = node(TIMEOUT, new Store(dataSource) {
            @Override
            public int update(TokenSession session) {
                int count = super.update(session);
                if (updates.incrementAndGet() == 1) {
                    saving.countDown();
                    await(changed);
                }
                return count;
            }
        });
        TokenSession session = stored(node, now);
        session.setCsrfToken("first");
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> node.refresh(session));
        await(saving);

        session.setCsrfToken("second");
        changed.countDown();
        first.get(10, TimeUnit.SECONDS);
        node.refresh(session);

        assertEquals("second", read(session.getId()).getCsrfToken());
    }

    @Test
    void failedSaveIsRetriedByTheNextRequest() {
        AtomicInteger updates = new AtomicInteger();
        Node node = node(TIMEOUT, new Store(dataSource) {
            @Override
            public int update(TokenSession session) {
                if (updates.incrementAndGet() == 1) throw new IllegalStateException("Store unavailable");
                return super.update(session);
            }
        });
        TokenSession session = stored(node, now);
        session.setCsrfToken("token");
        assertThrows(IllegalStateException.class, () -> node.refresh(session));

        node.refresh(session);

        assertEquals("token", read(session.getId()).getCsrfToken());
    }

    @Test
    void invalidatedSessionIsNotReturnedByTheRequest() {
        Node node = node(TIMEOUT);
        SyncSessionRequestContext<TokenSession> context = context(node, stored(node, now).getId());
        assertNotNull(context.getSession());

        context.invalidate();

        assertNull(context.getSessionId());
        assertNull(context.getSession());
        assertTrue(context.getSession(true).isNew());
    }

    @Test
    void connectionIsClosedWhenAutoCommitCannotBeRestored() {
        String id = stored(node(TIMEOUT), now).getId();
        FailingDataSource failing = new FailingDataSource(dataSource);
        Store store = new Store(failing);
        failing.failing = true;

        assertThrows(RuntimeException.class, () -> store.updateLastAccessTime(List.of(read(id))));
        assertThrows(RuntimeException.class, () -> store.delete(id));

        assertEquals(failing.opened.get(), failing.closed.get());
    }

    @Test
    void anotherSpellingOfTheIdIsNotAccepted() {
        if (JDBC_URL == null) {
            dataSource = h2(";IGNORECASE=TRUE");
        } else if (JDBC_URL.startsWith("jdbc:mysql")) {
            // Tables created by earlier versions use the case-insensitive default collation.
            new JdbcTemplate(dataSource).execute("create table " + tableName + """
                    (id varchar(36) character set utf8mb4 collate utf8mb4_general_ci not null primary key,
                    create_time bigint, max_inactive_interval bigint, last_access_time bigint,
                    username varchar(100), attributes text)
                    """);
        }
        Node node = node(TIMEOUT);
        TokenSession session = stored(node, now);

        assertNull(node.find(session.getId().toUpperCase()));
        assertNotNull(node.find(session.getId()));
    }

    @Test
    void invalidatedSessionsAreGoneOnAllNodes() {
        Node a = node(TIMEOUT);
        Node b = node(TIMEOUT);
        TokenSession loggedOut = stored(a, now);
        List<TokenSession> kicked = List.of(stored(a, now), stored(a, now));
        TokenSession kept = stored(a, now);
        for (TokenSession session : List.of(kicked.get(0), kicked.get(1), kept)) {
            session.setUsername("clare");
            a.refresh(session);
            assertEquals("clare", b.find(session.getId()).getUsername());
        }
        assertNotNull(b.find(loggedOut.getId()));

        a.invalidate(loggedOut);
        a.invalidateByUsername("clare", kept.getId());

        for (TokenSession session : List.of(loggedOut, kicked.get(0), kicked.get(1))) {
            assertNull(read(session.getId()));
            assertNull(a.find(session.getId()));
            assertNull(b.find(session.getId()));
        }
        assertNotNull(b.find(kept.getId()));
    }

    @Test
    void batchJobFlushesActiveSessionsAndDeletesExpiredOnes() {
        Node a = node(TIMEOUT);
        List<TokenSession> active = new ArrayList<>();
        // More than one update batch.
        for (int i = 0; i < 101; i++) active.add(stored(a, now - 20 * MINUTE));
        for (TokenSession session : active) session.setLastAccessTime(now);
        TokenSession expired = stored(a, now - 31 * MINUTE);

        a.batchJob(now);

        for (TokenSession session : active) assertEquals(now, read(session.getId()).getLastAccessTime());
        assertNull(read(expired.getId()));
    }

    @Test
    void batchJobRunsSeveralTimesWithinAShortTimeout() {
        // The default delay is one minute.
        Node node = node(Duration.ofMinutes(1));
        ScheduledThreadPoolExecutor executor = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(node, SyncSessionServiceImpl.class, "executor");
        Delayed job = (Delayed) executor.getQueue().element();

        assertTrue(job.getDelay(TimeUnit.SECONDS) <= 15);
    }

    @Test
    void activeSessionSurvivesWithItsOwnShorterInterval() {
        Node a = node(TIMEOUT);
        Node b = node(TIMEOUT);
        TokenSession session = a.create(now - 3 * MINUTE, "test", "127.0.0.1");
        session.setMaxInactiveInterval(5 * MINUTE);
        a.refresh(session);
        session.setLastAccessTime(now);

        a.batchJob(now);
        b.batchJob(now + 3 * MINUTE);

        assertNotNull(read(session.getId()));
    }

    @Test
    void changedIntervalIsStored() {
        Node node = node(TIMEOUT);
        TokenSession session = stored(node, now);
        session.setMaxInactiveInterval(5 * MINUTE);
        node.refresh(session);

        assertEquals(5 * MINUTE, read(session.getId()).getMaxInactiveInterval());
    }

    @Test
    void failedClearEventDoesNotHideTheNextOne() {
        Node a = node(TIMEOUT);
        Node b = node(TIMEOUT);
        TokenSession onA = stored(a, now);
        a.events.failing = true;
        onA.setCsrfToken("a");
        assertThrows(IllegalStateException.class, () -> a.refresh(onA));
        a.events.failing = false;

        TokenSession onB = b.find(onA.getId());
        onB.setCsrfToken("b");
        b.refresh(onB);

        assertEquals("b", a.find(onA.getId()).getCsrfToken());
    }

    @Test
    void unknownIdsAreRememberedUpToALimit() {
        Node node = node(TIMEOUT);
        TokenSession session = stored(node, now);
        for (int i = 0; i < SyncSessionServiceImpl.MAX_MISSING_SESSIONS; i++) {
            node.missingSessionCacheMap.put("unknown-" + i, now);
        }
        int size = node.missingSessionCacheMap.size();

        assertNull(node.find("one-more"));
        assertEquals(size, node.missingSessionCacheMap.size());

        // Invalidated sessions must always be remembered.
        node.invalidate(session.getId());
        assertTrue(node.missingSessionCacheMap.containsKey(session.getId()));
    }

    @Test
    void oversizedUnknownIdIsNotRemembered() {
        Node node = node(TIMEOUT);
        assertNull(node.find("x".repeat(37)));
        assertTrue(node.missingSessionCacheMap.isEmpty());
    }

    @Test
    void clearEventKeepsTheUnflushedAccessTime() {
        Node a = node(TIMEOUT);
        Node b = node(TIMEOUT);
        TokenSession session = stored(a, now - 14 * MINUTE);
        // Too early for the batch job to write it back.
        session.setLastAccessTime(now);

        TokenSession onB = b.find(session.getId());
        onB.setUsername("changed");
        b.refresh(onB);

        a.batchJob(now + 2 * MINUTE);
        assertEquals(now, read(session.getId()).getLastAccessTime());
        assertEquals("changed", a.find(session.getId()).getUsername());
    }

    @Test
    void savingADetachedSessionKeepsTheAccessTimeOfTheCachedOne() {
        Node a = node(TIMEOUT);
        Node b = node(TIMEOUT);
        TokenSession detached = stored(a, now - 14 * MINUTE);
        TokenSession onB = b.find(detached.getId());
        onB.setUsername("changed");
        b.refresh(onB);
        TokenSession cached = a.find(detached.getId());
        assertNotSame(detached, cached);
        cached.setLastAccessTime(now);

        detached.setCsrfToken("changed");
        a.refresh(detached);

        a.batchJob(now + 2 * MINUTE);
        assertEquals(now, read(detached.getId()).getLastAccessTime());
    }

    @Test
    void allSessionsOfAUserAreDeletedWhenEventsCannotBeSent() {
        Node node = node(TIMEOUT);
        List<TokenSession> sessions = List.of(stored(node, now), stored(node, now), stored(node, now));
        for (TokenSession session : sessions) {
            session.setUsername("clare");
            node.refresh(session);
        }
        node.events.failing = true;

        assertThrows(IllegalStateException.class, () -> node.invalidateByUsername("clare"));

        for (TokenSession session : sessions) assertNull(read(session.getId()));
    }

    @Test
    void statementsAreClosedBeforeTheConnectionIsReturned() {
        List<Statement> statements = new ArrayList<>();
        Node node = node(TIMEOUT, new Store(recordStatements(dataSource, statements)));
        TokenSession session = stored(node, now - 20 * MINUTE);
        stored(node, now - 31 * MINUTE);
        session.setUsername("clare");
        node.refresh(session);
        session.setLastAccessTime(now);
        node.batchJob(now);
        new Store(recordStatements(dataSource, statements)).find(session.getId(), now);
        node.invalidateByUsername("clare");

        assertFalse(statements.isEmpty());
        assertAll(statements.stream().map(statement -> () -> assertTrue(statement.isClosed(), statement::toString)));
    }

    @Test
    void sessionWithUnreadableAttributesCountsAsNotLoggedIn() {
        Node node = node(TIMEOUT);
        // Another version of the session class stored a type this one cannot read.
        for (String attributes : new String[]{"{\"csrfToken\":{\"value\":\"token\"}}", "not json", null}) {
            String id = UUID.randomUUID().toString();
            new JdbcTemplate(dataSource).update("insert into " + tableName
                    + "(id,create_time,max_inactive_interval,last_access_time,username,attributes) values(?,?,?,?,?,?)",
                    id, now, 30 * MINUTE, now, "clare", attributes);

            SyncSessionRequestContext<TokenSession> context = context(node, id);
            context.refreshSession();
            assertNull(context.getSession(), attributes);
            assertNotEquals(id, context.getSession(true).getId());
            context.refreshSession();
            assertNotNull(read(context.getSession().getId()));
        }
        // The rows stay, since nodes with the other version can still read them.
        assertEquals(3, store().findAllByUsername("clare").size());
        node.invalidateByUsername("clare");
        assertEquals(0, store().findAllByUsername("clare").size());
    }

    @Test
    void purgeDeletesMoreThanOneBatch() {
        Node node = node(TIMEOUT);
        TokenSession active = stored(node, now);
        List<Object[]> expired = new ArrayList<>();
        for (int i = 0; i < 1_001; i++) {
            expired.add(new Object[]{UUID.randomUUID().toString(), 30 * MINUTE, now - 31 * MINUTE});
        }
        new JdbcTemplate(dataSource).batchUpdate("insert into " + tableName
                + "(id,max_inactive_interval,last_access_time) values(?,?,?)", expired);

        assertEquals(1_001, store().deleteAllInvalidate(now));
        assertEquals(0, store().deleteAllInvalidate(now));
        assertNotNull(read(active.getId()));
    }

    @Test
    void purgeDoesNotWaitForActiveSessions() throws Exception {
        Node node = node(TIMEOUT);
        TokenSession active = stored(node, now);
        TokenSession expired = stored(node, now - 31 * MINUTE);
        Store store = store();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            // Another node is saving this session.
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("update " + tableName + " set username='clare' where id='" + active.getId() + "'");
            }
            CompletableFuture<Integer> purge = CompletableFuture.supplyAsync(() -> store.deleteAllInvalidate(now));
            try {
                assertEquals(1, purge.get(5, TimeUnit.SECONDS));
            } finally {
                connection.rollback();
            }
        }
        assertNull(read(expired.getId()));
        assertNotNull(read(active.getId()));
    }

    @Test
    void purgeKeepsASessionThatWasUsedAfterItWasFound() {
        Node node = node(TIMEOUT);
        TokenSession session = stored(node, now - 31 * MINUTE);
        DataSource target = dataSource;
        AtomicInteger connections = new AtomicInteger();
        Store store = new Store(new AbstractDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                // The first connection finds the expired sessions, the second one deletes them.
                if (connections.incrementAndGet() == 2) {
                    new JdbcTemplate(target).update("update " + tableName + " set last_access_time=? where id=?", now, session.getId());
                }
                return target.getConnection();
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return getConnection();
            }
        });
        connections.set(0);

        assertEquals(0, store.deleteAllInvalidate(now));
        assertEquals(2, connections.get());
        assertNotNull(read(session.getId()));
    }

    @Test
    void cookieIsSecureOnHttps() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login");
        MockHttpServletResponse response = new MockHttpServletResponse();
        transport().write(request, response, "id");
        assertFalse(response.getHeader("Set-Cookie").contains("Secure"));

        request.setScheme("https");
        request.setServerPort(443);
        request.setSecure(true);
        request.addHeader("Origin", "https://localhost");
        response = new MockHttpServletResponse();
        transport().write(request, response, "id");
        assertTrue(response.getHeader("Set-Cookie").contains("Secure"));
        assertFalse(response.getHeader("Set-Cookie").contains("SameSite"));
    }

    private TokenSession stored(Node node, long accessTime) {
        TokenSession session = node.create(accessTime, "test", "127.0.0.1");
        node.refresh(session);
        return session;
    }

    private TokenSession read(String id) {
        return store().find(id, 0L);
    }

    private Store store() {
        return new Store(dataSource);
    }

    private Node node(Duration timeout) {
        return node(timeout, store());
    }

    private Node node(Duration timeout, Store store) {
        Node node = new Node();
        node.setProperties(properties(timeout));
        node.setStore(store);
        node.setSessionEventService(node.events);
        node.afterPropertiesSet();
        nodes.add(node);
        return node;
    }

    private SyncSessionRequestContext<TokenSession> context(Node node, String id) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new jakarta.servlet.http.Cookie("SSESSIONID", id));
        return SyncSessionRequestContextHolder.init(request, new MockHttpServletResponse(), node, transport());
    }

    private DefaultSessionIdTransportService transport() {
        DefaultSessionIdTransportService transport = new DefaultSessionIdTransportService();
        transport.setProperties(properties(TIMEOUT));
        return transport;
    }

    private SyncSessionProperties properties(Duration timeout) {
        SyncSessionProperties properties = new SyncSessionProperties();
        properties.setClazz(TokenSession.class);
        properties.setTimeout(timeout);
        properties.getDs().setTableName(tableName);
        return properties;
    }

    private static DataSource h2(String options) {
        return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MYSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=FALSE" + options, "sa", "");
    }

    private static DataSource external() {
        return new DriverManagerDataSource(JDBC_URL,
                System.getenv("SESSION_TEST_USERNAME"), System.getenv("SESSION_TEST_PASSWORD"));
    }

    /**
     * Keeps connections open like a pool, so only explicitly closed statements are closed.
     */
    private static DataSource recordStatements(DataSource target, List<Statement> statements) {
        return new AbstractDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                Connection connection = target.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("close")) return null;
                    Object result = method.invoke(connection, args);
                    if (method.getName().equals("prepareStatement")) statements.add((Statement) result);
                    return result;
                });
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return getConnection();
            }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private class Node extends SyncSessionServiceImpl<TokenSession> {
        private final Events events = new Events();
    }

    private class Events implements SyncSessionEventService {
        private Consumer<String> listener;
        private boolean failing;

        @Override
        public void send(String body) {
            if (failing) throw new IllegalStateException("Event bus unavailable");
            for (Node node : nodes) node.events.listener.accept(body);
        }

        @Override
        public void addListener(Consumer<String> listener) {
            this.listener = listener;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }

    private class Store extends SyncSessionDataSourceStore<TokenSession> {
        Store(DataSource dataSource) {
            DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
            beanFactory.registerSingleton("dataSource", dataSource);
            setBeanFactory(beanFactory);
            setProperties(properties(TIMEOUT));
            afterPropertiesSet();
        }
    }

    /**
     * Fails every statement and the restoring of auto-commit, like a broken connection.
     */
    private static class FailingDataSource extends AbstractDataSource {
        private final DataSource target;
        private final AtomicInteger opened = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();
        private boolean failing;

        FailingDataSource(DataSource target) {
            this.target = target;
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection connection = target.getConnection();
            opened.incrementAndGet();
            AtomicInteger autoCommitCalls = new AtomicInteger();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class}, (proxy, method, args) -> {
                String name = method.getName();
                if (name.equals("close")) closed.incrementAndGet();
                if (failing && (name.equals("prepareStatement")
                        || name.equals("setAutoCommit") && autoCommitCalls.incrementAndGet() > 1)) {
                    throw new SQLException("Connection is broken");
                }
                try {
                    return method.invoke(connection, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return getConnection();
        }
    }
}
