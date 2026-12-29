package pers.clare.session.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import pers.clare.session.SyncSessionRequestContextHolder;
import pers.clare.session.configuration.SyncSessionProperties;
import pers.clare.session.constant.EventType;
import pers.clare.session.constant.SessionMode;
import pers.clare.session.event.SyncSessionEventService;
import pers.clare.session.exception.SyncSessionException;
import pers.clare.session.filter.SyncSessionFilter;
import pers.clare.session.metrics.SessionMaintenanceObserver.Task;
import pers.clare.session.metrics.SessionMetricsProvider;
import pers.clare.session.metrics.SessionStats;
import pers.clare.session.store.SyncSessionStore;
import pers.clare.test.session.TokenSession;

import java.lang.reflect.InvocationTargetException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class SyncSessionServiceImplRegressionTest {

    @Test
    void metricsClassifyLocalHitsAndStoreFallbacks() throws Exception {
        ManualStore store = new ManualStore() {
            @Override
            public TokenSession find(String id, Long time) {
                if ("store-error".equals(id)) throw new IllegalStateException("Store unavailable");
                return super.find(id, time);
            }
        };
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            SessionMetricsProvider metrics = service.getMetricsProvider();
            var cacheAvailability = metrics.getCacheAvailability();
            assertTrue(cacheAvailability.getAsBoolean());
            SessionStats initial = metrics.getStats();
            assertNull(service.find(null));
            assertNull(service.find("missing"));
            assertNull(service.find("missing"));
            assertThrows(IllegalStateException.class, () -> service.find("store-error"));

            TokenSession session = service.create(System.currentTimeMillis(), "test", "127.0.0.1");
            service.refresh(session);
            assertSame(session, service.find(session.getId()));
            events.available = false;
            assertFalse(cacheAvailability.getAsBoolean());
            TokenSession fromStore = service.find(session.getId());
            assertNotNull(fromStore);
            assertNotSame(session, fromStore);
            events.available = true;
            assertTrue(cacheAvailability.getAsBoolean());

            SessionStats stats = metrics.getStats();
            assertEquals(1, stats.getHitCount());
            assertEquals(4, stats.getMissCount());
            assertEquals(1, stats.getPutCount());
            assertEquals(1, stats.getCreateCount());
            assertEquals(5, stats.getRequestCount());
            assertEquals(0.2, stats.getHitRate());
            assertEquals(0.8, stats.getMissRate());
            assertEquals(0, initial.getRequestCount());
            assertEquals(0, initial.getCreateCount());
            assertEquals(0, initial.getRefreshCount());
            assertEquals(0, initial.getInvalidateCount());
            assertEquals(0.0, initial.getHitRate());
            assertEquals(0.0, initial.getMissRate());
        } finally {
            service.destroy();
        }
    }

    @Test
    void metricsDistinguishInvalidationsClearsAndExpiration() throws Exception {
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(new ManualStore(), Duration.ofMinutes(30), events);
        try {
            TokenSession session = service.create(System.currentTimeMillis(), "test", "127.0.0.1");
            String id = session.getId();
            service.refresh(session);

            session.setCsrfToken("changed");
            service.refresh(session);
            service.refresh(session);
            assertEquals(0, service.getMetricsProvider().getStats().getClearCount());
            assertEquals(2, service.getMetricsProvider().getStats().getRefreshCount());

            events.send(EventType.CLEAR + "\n" + id);
            events.send(EventType.CLEAR + "\n" + "uncached-id");
            TokenSession reloaded = service.find(id);
            assertNotNull(reloaded);
            assertNotSame(session, reloaded);
            service.invalidate(id);
            service.invalidate(id);

            TokenSession remote = service.create(System.currentTimeMillis(), "test", "127.0.0.1");
            events.send(EventType.INVALIDATE + "\n" + remote.getId());
            assertFalse(remote.isValid());

            TokenSession expired = service.create(0, "test", "127.0.0.1");
            assertNull(service.find(expired.getId()));
            TokenSession expiredInStore = service.create(0, "test", "127.0.0.1");
            service.refresh(expiredInStore);
            assertEquals(1, service.runBatchInvalidate(System.currentTimeMillis()));

            SessionStats stats = service.getMetricsProvider().getStats();
            assertEquals(2, stats.getClearCount());
            assertEquals(2, stats.getEvictCount());
            assertEquals(4, stats.getPutCount());
            assertEquals(4, stats.getCreateCount());
            assertEquals(3, stats.getRefreshCount());
            assertEquals(1, stats.getInvalidateCount());
        } finally {
            service.destroy();
        }
    }

    @Test
    void insertRetryCountsOneCreationAndOneRefresh() throws Exception {
        ManualStore store = new ManualStore() {
            private boolean retry = true;

            @Override
            public void insert(TokenSession session) {
                if (retry) {
                    retry = false;
                    throw new SyncSessionException(new SQLIntegrityConstraintViolationException("Duplicate key", "23505"));
                }
                super.insert(session);
            }
        };
        TestSessionService service = newService(store, Duration.ofMinutes(30));
        try {
            assertTrue(service.getMetricsProvider().getCacheAvailability().getAsBoolean());
            TokenSession session = service.create(System.currentTimeMillis(), "test", "127.0.0.1");
            String firstId = session.getId();
            service.refresh(session);

            assertNotEquals(firstId, session.getId());
            assertTrue(store.contains(session.getId()));
            SessionStats stats = service.getMetricsProvider().getStats();
            assertEquals(1, stats.getCreateCount());
            assertEquals(1, stats.getRefreshCount());
        } finally {
            service.destroy();
        }
    }

    @Test
    void batchJobUpdatesTouchedSessionsBeforeDeletingExpiredStoreRows() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionService service = newService(store, Duration.ofMillis(1_000));
        try {
            TokenSession session = service.create(0, "test", "127.0.0.1");
            service.refresh(session);

            session.setLastAccessTime(900);

            service.runBatch(1_100);

            assertTrue(store.contains(session.getId()));
            assertEquals(900, store.lastAccessTime(session.getId()));
            assertTrue(service.sessions.containsKey(session.getId()));
        } finally {
            service.destroy();
        }
    }

    @Test
    void maintenanceMetricsReportSuccessfulWorkAndExposeSkippedCleanupAfterFailure() throws Exception {
        AtomicBoolean failFlush = new AtomicBoolean();
        ManualStore store = new ManualStore() {
            @Override
            public int[] updateLastAccessTime(List<TokenSession> list) {
                if (failFlush.get()) throw new IllegalStateException("Flush failed");
                return super.updateLastAccessTime(list);
            }
        };
        TestSessionService service = newService(store, Duration.ofMinutes(1));
        try {
            SessionMetricsProvider metrics = service.getMetricsProvider();
            List<String> completions = new ArrayList<>();
            service.setMaintenanceObserver((task, success, durationNanos) -> {
                assertEquals(task != Task.JOB, metrics.getMaintenanceStats().running());
                assertTrue(durationNanos >= 0);
                completions.add(task + ":" + success);
            });

            long now = System.currentTimeMillis();
            TokenSession touched = service.create(now - 40_000, "test", "127.0.0.1");
            service.refresh(touched);
            touched.setLastAccessTime(now);
            TokenSession expired = service.create(now - 70_000, "test", "127.0.0.1");
            service.refresh(expired);

            assertEquals(0, metrics.getMaintenanceStats().lastStartedTime());
            service.runScheduledBatch();
            var success = metrics.getMaintenanceStats();
            assertFalse(success.running());
            assertTrue(success.lastStartedTime() >= now);
            assertEquals(success.lastCompletedTime(), success.lastSuccessTime());
            assertTrue(success.flushAccessTimeLastSuccessTime() >= now);
            assertTrue(success.purgeExpiredLastSuccessTime() >= now);
            assertEquals(1, success.flushedSessions());
            assertEquals(1, success.expiredSessionsDeleted());
            assertEquals(List.of("FLUSH_ACCESS_TIME:true", "PURGE_EXPIRED:true", "JOB:true"), completions);

            completions.clear();
            failFlush.set(true);
            service.runScheduledBatch();
            var error = metrics.getMaintenanceStats();
            assertFalse(error.running());
            assertTrue(error.lastCompletedTime() >= success.lastCompletedTime());
            assertEquals(success.lastSuccessTime(), error.lastSuccessTime());
            assertEquals(success.flushAccessTimeLastSuccessTime(), error.flushAccessTimeLastSuccessTime());
            assertEquals(success.purgeExpiredLastSuccessTime(), error.purgeExpiredLastSuccessTime());
            assertEquals(success.flushedSessions(), error.flushedSessions());
            assertEquals(success.expiredSessionsDeleted(), error.expiredSessionsDeleted());
            assertEquals(List.of("FLUSH_ACCESS_TIME:false", "JOB:false"), completions);

            completions.clear();
            failFlush.set(false);
            service.runScheduledBatch();
            var idle = metrics.getMaintenanceStats();
            assertEquals(idle.lastCompletedTime(), idle.lastSuccessTime());
            assertEquals(success.flushedSessions(), idle.flushedSessions());
            assertEquals(success.expiredSessionsDeleted(), idle.expiredSessionsDeleted());
            assertEquals(List.of("FLUSH_ACCESS_TIME:true", "PURGE_EXPIRED:true", "JOB:true"), completions);
        } finally {
            service.destroy();
        }
    }

    @Test
    void batchUpdateUsesPersistedAccessAgeNotLatestAccessRecency() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionService service = newService(store, Duration.ofMillis(1_000));
        try {
            TokenSession session = service.create(0, "test", "127.0.0.1");
            service.refresh(session);

            session.setLastAccessTime(100);

            assertEquals(1, service.runBatchUpdate(800));
            assertEquals(100, store.lastAccessTime(session.getId()));
            assertEquals(100, session.getLastUpdateAccessTime());
            assertEquals(1, service.getMetricsProvider().getStats().getRefreshCount());
        } finally {
            service.destroy();
        }
    }

    @Test
    void expiredMissingSessionCacheEntriesAreRemovedFromTheRightMap() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionService service = newService(store, Duration.ofMillis(1_000));
        try {
            service.missingSessionCacheMap.put("missing-session", 0L);

            service.runBatchInvalidate(1_001);

            assertFalse(service.missingSessionCacheMap.containsKey("missing-session"));
        } finally {
            service.destroy();
        }
    }

    @Test
    void changedSessionIsInvalidatedWhenStoreUpdateMisses() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionService service = newService(store, Duration.ofMillis(1_000));
        try {
            TokenSession session = service.create(0, "test", "127.0.0.1");
            service.refresh(session);
            store.delete(session.getId());

            session.setCsrfToken("changed");
            service.refresh(session);

            assertFalse(session.isValid());
            assertFalse(service.sessions.containsKey(session.getId()));
            assertTrue(service.missingSessionCacheMap.containsKey(session.getId()));
            SessionStats stats = service.getMetricsProvider().getStats();
            assertEquals(1, stats.getRefreshCount());
            assertEquals(0, stats.getInvalidateCount());
        } finally {
            service.destroy();
        }
    }

    @Test
    void syncRequestRefreshesSessionEvenWhenResponseIsNotFlushed() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionService service = newService(store, Duration.ofMinutes(30));
        try {
            SyncSessionProperties properties = properties(Duration.ofMinutes(30));
            DefaultSessionIdTransportService transportService = new DefaultSessionIdTransportService();
            transportService.setProperties(properties);

            SyncSessionFilter filter = new SyncSessionFilter();
            filter.setSyncSessionService(service);
            filter.setSessionIdTransportService(transportService);

            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/session");
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                TokenSession session = SyncSessionRequestContextHolder.<TokenSession>get().getSession(true);
                session.setUsername("clare");
            });

            assertEquals(1, store.size());
            assertNotNull(response.getHeader(HttpHeaders.SET_COOKIE));
            SessionStats stats = service.getMetricsProvider().getStats();
            assertEquals(1, stats.getCreateCount());
            assertEquals(1, stats.getRefreshCount());
        } finally {
            service.destroy();
        }
    }

    @Test
    void emptyTransportValueIsIgnored() {
        SyncSessionProperties properties = properties(Duration.ofMinutes(30));
        properties.setMode(SessionMode.Header);
        DefaultSessionIdTransportService transportService = new DefaultSessionIdTransportService();
        transportService.setProperties(properties);

        MockHttpServletRequest emptyHeaderRequest = new MockHttpServletRequest("GET", "/session");
        emptyHeaderRequest.addHeader(properties.getName(), "");

        assertNull(transportService.find(emptyHeaderRequest));
    }

    @Test
    void clearEventDuringStoreLoadDoesNotLeaveStaleSessionCached() throws Exception {
        CountDownLatch staleRead = new CountDownLatch(1);
        CountDownLatch resumeLoad = new CountDownLatch(1);
        AtomicBoolean pauseLoad = new AtomicBoolean(true);
        ManualStore store = new ManualStore() {
            @Override
            public TokenSession find(String id, Long time) {
                TokenSession session = super.find(id, time);
                if (pauseLoad.compareAndSet(true, false)) {
                    staleRead.countDown();
                    try {
                        assertTrue(resumeLoad.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return session;
            }
        };
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            String id = storedSession(store, "v1");

            // 1. Request A reads v1 from the store and has not cached it yet.
            AtomicReference<TokenSession> loaded = new AtomicReference<>();
            Thread requestA = new Thread(() -> loaded.set(service.find(id)));
            requestA.start();
            assertTrue(staleRead.await(10, TimeUnit.SECONDS));

            // 2-3. Another node stores v2 and its CLEAR event reaches this node.
            updateFromAnotherNode(store, id, "v2");
            Thread clearEvent = new Thread(() -> events.send(EventType.CLEAR + "\n" + id));
            clearEvent.start();
            // The clear either finishes now or waits for the load; request A must not resume before that.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (clearEvent.isAlive() && clearEvent.getState() != Thread.State.BLOCKED) {
                assertTrue(System.nanoTime() < deadline, "Clear event neither finished nor blocked");
                Thread.sleep(1);
            }

            // 4. Request A finishes with v1.
            resumeLoad.countDown();
            requestA.join(10_000);
            clearEvent.join(10_000);
            assertFalse(requestA.isAlive());
            assertFalse(clearEvent.isAlive());

            assertEquals("v1", loaded.get().getUsername());
            assertEquals("v2", service.find(id).getUsername());
        } finally {
            resumeLoad.countDown();
            service.destroy();
        }
    }

    @Test
    void refreshingDetachedSessionDropsOlderCachedCopy() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            String id = storedSession(store, "v1");
            TokenSession detached = service.find(id);
            events.send(EventType.CLEAR + "\n" + id);
            assertNotSame(detached, service.find(id));

            detached.setUsername("v2");
            service.refresh(detached);
            TokenSession reloaded = service.find(id);
            assertEquals("v2", reloaded.getUsername());

            // Refreshing the cached instance itself keeps it cached.
            reloaded.setUsername("v3");
            service.refresh(reloaded);
            assertSame(reloaded, service.find(id));
        } finally {
            service.destroy();
        }
    }

    @Test
    void sessionsCachedBeforeAnObservedOutageAreReloaded() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            String updated = storedSession(store, "v1");
            String invalidated = storedSession(store, "v1");
            service.find(updated);
            service.find(invalidated);

            events.available = false;
            assertFalse(service.getMetricsProvider().getCacheAvailability().getAsBoolean());
            TokenSession createdOffline = service.create(System.currentTimeMillis(), "test", "127.0.0.1");
            service.refresh(createdOffline);
            updateFromAnotherNode(store, updated, "v2");
            updateFromAnotherNode(store, createdOffline.getId(), "v2");
            store.delete(invalidated);
            events.available = true;

            TokenSession reloaded = service.find(updated);
            assertEquals("v2", reloaded.getUsername());
            assertSame(reloaded, service.find(updated));
            assertEquals("v2", service.find(createdOffline.getId()).getUsername());
            assertNull(service.find(invalidated));
            assertFalse(service.sessions.containsKey(invalidated));
        } finally {
            service.destroy();
        }
    }

    @Test
    void invalidationVersionReloadsSessionsAndKeepsTheirLatestAccessTime() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            String id = storedSession(store, "v1");
            TokenSession cached = service.find(id);
            long accessTime = cached.getLastAccessTime() + 1_000;
            cached.setLastAccessTime(accessTime);

            // The outage starts and ends without this node looking at isAvailable().
            updateFromAnotherNode(store, id, "v2");
            events.invalidationVersion++;

            TokenSession reloaded = service.find(id);
            assertEquals("v2", reloaded.getUsername());
            assertEquals(accessTime, reloaded.getLastAccessTime());
            assertEquals(accessTime - 1_000, reloaded.getLastUpdateAccessTime());
            assertSame(reloaded, service.find(id));
        } finally {
            service.destroy();
        }
    }

    @Test
    void outageDuringStoreLoadDoesNotLeaveStaleSessionCached() throws Exception {
        TestSessionEvents events = new TestSessionEvents();
        AtomicBoolean interruptLoad = new AtomicBoolean(true);
        ManualStore store = new ManualStore() {
            @Override
            public TokenSession find(String id, Long time) {
                TokenSession session = super.find(id, time);
                if (interruptLoad.compareAndSet(true, false)) {
                    updateFromAnotherNode(this, id, "v2");
                    events.invalidationVersion++;
                }
                return session;
            }
        };
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            String id = storedSession(store, "v1");
            assertEquals("v1", service.find(id).getUsername());
            assertEquals("v2", service.find(id).getUsername());
        } finally {
            service.destroy();
        }
    }

    @Test
    void echoLostInAnOutageDoesNotHideTheNextClearEvent() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            String id = storedSession(store, "v1");
            TokenSession session = service.find(id);
            events.available = false;
            session.setUsername("v2");
            service.refresh(session);
            events.available = true;
            assertEquals("v2", service.find(id).getUsername());

            updateFromAnotherNode(store, id, "v3");
            events.send(EventType.CLEAR + "\n" + id);

            assertEquals("v3", service.find(id).getUsername());
        } finally {
            service.destroy();
        }
    }

    @Test
    void accessTimeIsFlushedWhileEventsAreUnavailable() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            long now = System.currentTimeMillis();
            String id = storedSession(store, "v1");
            store.sessions.get(id).lastAccessTime = now - Duration.ofMinutes(20).toMillis();

            events.available = false;
            service.find(id).setLastAccessTime(now);
            // A later lookup that does not touch the session must not lose the access time.
            assertEquals(now, service.find(id).getLastAccessTime());

            assertEquals(1, service.runBatchUpdate(now));
            assertEquals(now, store.lastAccessTime(id));
        } finally {
            service.destroy();
        }
    }

    @Test
    void lookupsWhileEventsAreUnavailableAlwaysReadTheStore() throws Exception {
        ManualStore store = new ManualStore();
        TestSessionEvents events = new TestSessionEvents();
        TestSessionService service = newService(store, Duration.ofMinutes(30), events);
        try {
            String id = storedSession(store, "v1");
            events.available = false;
            assertEquals("v1", service.find(id).getUsername());
            updateFromAnotherNode(store, id, "v2");
            assertEquals("v2", service.find(id).getUsername());

            // Updated again after the last lookup of the outage.
            updateFromAnotherNode(store, id, "v3");
            events.available = true;
            assertEquals("v3", service.find(id).getUsername());

            events.available = false;
            service.find(id);
            store.delete(id);
            assertNull(service.find(id));
            assertFalse(service.sessions.containsKey(id));
        } finally {
            service.destroy();
        }
    }

    @Test
    void lookupDuringInvalidationDoesNotBringTheSessionBack() throws Exception {
        AtomicReference<Thread> lookup = new AtomicReference<>();
        CountDownLatch lookupStarted = new CountDownLatch(1);
        CountDownLatch resumeLookup = new CountDownLatch(1);
        TestSessionEvents events = new TestSessionEvents() {
            @Override
            public boolean isAvailable() {
                if (Thread.currentThread() == lookup.get()) {
                    lookupStarted.countDown();
                    await(resumeLookup);
                }
                return super.isAvailable();
            }
        };
        ManualStore store = new ManualStore() {
            @Override
            public int delete(String id) {
                // The local copy is gone, but the lookup can still read the row.
                resumeLookup.countDown();
                join(lookup.get());
                return super.delete(id);
            }
        };
        // Sessions keep their own 30-minute interval, which is longer than the default of this node.
        TestSessionService service = newService(store, Duration.ofMinutes(1), events);
        try {
            String id = storedSession(store, "v1");
            AtomicReference<TokenSession> found = new AtomicReference<>();
            lookup.set(new Thread(() -> found.set(service.find(id))));
            lookup.get().start();
            await(lookupStarted);

            service.invalidate(id);

            assertFalse(store.contains(id));
            service.runBatchInvalidate(System.currentTimeMillis() + Duration.ofMinutes(2).toMillis());
            assertNull(service.find(id), "The deleted session is still accepted");
            assertNull(found.get());
        } finally {
            resumeLookup.countDown();
            service.destroy();
        }
    }

    @Test
    void accessTimesAreFlushedInIdOrder() throws Exception {
        List<String> flushed = new ArrayList<>();
        ManualStore store = new ManualStore() {
            @Override
            public int[] updateLastAccessTime(List<TokenSession> list) {
                for (TokenSession session : list) flushed.add(session.getId());
                return super.updateLastAccessTime(list);
            }
        };
        TestSessionService service = newService(store, Duration.ofMillis(1_000));
        try {
            for (int i = 0; i < 50; i++) {
                TokenSession session = service.create(0, "test", "127.0.0.1");
                service.refresh(session);
                session.setLastAccessTime(100);
            }

            assertEquals(50, service.runBatchUpdate(800));
            assertEquals(flushed.stream().sorted().toList(), flushed);
        } finally {
            service.destroy();
        }
    }

    @Test
    void errorInTheBatchJobDoesNotStopTheSchedule() throws Exception {
        ManualStore store = new ManualStore() {
            @Override
            public int deleteAllInvalidate(Long time) {
                throw new StackOverflowError();
            }
        };
        TestSessionService service = newService(store, Duration.ofMinutes(30));
        try {
            // Anything thrown by the scheduled task would cancel all later runs.
            assertDoesNotThrow(service::runScheduledBatch);
            assertEquals(0, service.getMetricsProvider().getMaintenanceStats().lastSuccessTime());
            assertFalse(service.getMetricsProvider().getMaintenanceStats().running());
        } finally {
            service.destroy();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String storedSession(ManualStore store, String username) {
        TokenSession session = new TokenSession();
        session.setId(UUID.randomUUID().toString());
        session.setMaxInactiveInterval(Duration.ofMinutes(30).toMillis());
        session.setLastAccessTime(System.currentTimeMillis());
        session.setUsername(username);
        store.insert(session);
        return session.getId();
    }

    private static void updateFromAnotherNode(ManualStore store, String id, String username) {
        StoredSession old = store.sessions.get(id);
        store.sessions.put(id, new StoredSession(id, old.createTime, old.maxInactiveInterval, old.lastAccessTime, username));
    }

    private static TestSessionService newService(ManualStore store, Duration timeout) {
        return newService(store, timeout, null);
    }

    private static TestSessionService newService(ManualStore store, Duration timeout, SyncSessionEventService events) {
        SyncSessionProperties properties = properties(timeout);
        TestSessionService service = new TestSessionService();
        service.setProperties(properties);
        service.setStore(store);
        service.setSessionEventService(events);
        service.afterPropertiesSet();
        return service;
    }

    private static SyncSessionProperties properties(Duration timeout) {
        SyncSessionProperties properties = new SyncSessionProperties();
        properties.setClazz(TokenSession.class);
        properties.setTimeout(timeout);
        properties.setBatchJobDelay(Duration.ofDays(1));
        return properties;
    }

    private static class TestSessionService extends SyncSessionServiceImpl<TokenSession> {
        void runScheduledBatch() {
            batchJob();
        }

        void runBatch(long now) {
            batchJob(now);
        }

        int runBatchUpdate(long now) {
            return batchUpdate(now);
        }

        long runBatchInvalidate(long now) {
            return batchInvalidate(now);
        }
    }

    private static class TestSessionEvents implements SyncSessionEventService {
        private Consumer<String> listener;
        private boolean available = true;
        private long invalidationVersion;

        @Override
        public void send(String body) {
            if (available) listener.accept(body);
        }

        @Override
        public void addListener(Consumer<String> listener) {
            this.listener = listener;
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public long getInvalidationVersion() {
            return invalidationVersion;
        }
    }

    private static class ManualStore implements SyncSessionStore<TokenSession> {
        private final Map<String, StoredSession> sessions = new ConcurrentHashMap<>();

        @Override
        public TokenSession newInstance() throws NoSuchMethodException, InvocationTargetException, InstantiationException, IllegalAccessException {
            return TokenSession.class.getConstructor().newInstance();
        }

        @Override
        public TokenSession find(String id, Long time) {
            StoredSession stored = sessions.get(id);
            if (stored == null) return null;
            if (stored.lastAccessTime + stored.maxInactiveInterval <= time) return null;
            TokenSession session = new TokenSession();
            session.setId(stored.id);
            session.setCreateTime(stored.createTime);
            session.setMaxInactiveInterval(stored.maxInactiveInterval);
            session.setLastAccessTime(stored.lastAccessTime);
            session.setLastUpdateAccessTime(stored.lastAccessTime);
            session.setUsername(stored.username);
            session.setAsUpdated();
            return session;
        }

        @Override
        public int deleteAllInvalidate(Long time) {
            int count = 0;
            for (StoredSession stored : List.copyOf(sessions.values())) {
                if (stored.lastAccessTime + stored.maxInactiveInterval <= time
                    && sessions.remove(stored.id, stored)) {
                    count++;
                }
            }
            return count;
        }

        @Override
        public Collection<SyncSessionId> findAllByUsername(String username) {
            return sessions.values().stream()
                    .filter(stored -> username != null && username.equals(stored.username))
                    .map(stored -> new SyncSessionId(stored.id, stored.username))
                    .toList();
        }

        @Override
        public void insert(TokenSession session) {
            StoredSession stored = StoredSession.from(session);
            if (sessions.putIfAbsent(session.getId(), stored) != null) {
                throw new IllegalStateException("Duplicate session " + session.getId());
            }
        }

        @Override
        public int update(TokenSession session) {
            StoredSession stored = sessions.get(session.getId());
            if (stored == null) return 0;
            sessions.put(session.getId(), StoredSession.from(session));
            return 1;
        }

        @Override
        public int delete(String id) {
            return sessions.remove(id) == null ? 0 : 1;
        }

        @Override
        public int[] updateLastAccessTime(List<TokenSession> list) {
            int[] counts = new int[list.size()];
            for (int i = 0; i < list.size(); i++) {
                TokenSession session = list.get(i);
                StoredSession stored = sessions.get(session.getId());
                if (stored == null) {
                    counts[i] = 0;
                    continue;
                }
                stored.lastAccessTime = session.getLastAccessTime();
                session.setLastUpdateAccessTime(session.getLastAccessTime());
                counts[i] = 1;
            }
            return counts;
        }

        boolean contains(String id) {
            return sessions.containsKey(id);
        }

        long lastAccessTime(String id) {
            StoredSession stored = sessions.get(id);
            return stored == null ? 0 : stored.lastAccessTime;
        }

        int size() {
            return sessions.size();
        }
    }

    private static class StoredSession {
        private final String id;
        private final long createTime;
        private final long maxInactiveInterval;
        private volatile long lastAccessTime;
        private final String username;

        private StoredSession(String id, long createTime, long maxInactiveInterval, long lastAccessTime, String username) {
            this.id = id;
            this.createTime = createTime;
            this.maxInactiveInterval = maxInactiveInterval;
            this.lastAccessTime = lastAccessTime;
            this.username = username;
        }

        private static StoredSession from(TokenSession session) {
            return new StoredSession(
                    session.getId(),
                    session.getCreateTime(),
                    session.getMaxInactiveInterval(),
                    session.getLastAccessTime(),
                    session.getUsername()
            );
        }
    }
}
