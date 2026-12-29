package pers.clare.session.service;

import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import pers.clare.session.configuration.SyncSessionProperties;
import pers.clare.session.constant.EventType;
import pers.clare.session.exception.SyncSessionException;
import pers.clare.session.metrics.SessionMaintenanceObserver;
import pers.clare.session.metrics.SessionMaintenanceObserver.Task;
import pers.clare.session.metrics.SessionMetricsProvider;
import pers.clare.session.util.SessionUtil;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

@Slf4j
public class SyncSessionServiceImpl<T extends SyncSession> extends SyncSessionInvalidateServiceImpl<T> implements SyncSessionService<T>, InitializingBean, DisposableBean {

    // Older than every version, so a session marked with it is reloaded before use.
    private static final long CACHE_UNAVAILABLE = -1;

    // IDs come from clients, so limit how many unknown ones are remembered.
    static final int MAX_MISSING_SESSIONS = 100_000;

    private static final int MAX_MISSING_ID_LENGTH = 36;

    protected final ConcurrentMap<String, T> sessions = new ConcurrentHashMap<>();
    protected final ConcurrentMap<String, Long> missingSessionCacheMap = new ConcurrentHashMap<>();
    protected final ConcurrentMap<String, Long> clearEventEchoGuardMap = new ConcurrentHashMap<>();
    protected final ConcurrentMap<String, Long> invalidateEventEchoGuardMap = new ConcurrentHashMap<>();

    // Counts observed outages, for event services that do not report an invalidation version.
    private final AtomicLong outageVersion = new AtomicLong();

    // Cache version the clear echo guards belong to.
    private volatile long clearEchoGuardVersion;

    private final SessionMetricsCollector metrics = new SessionMetricsCollector(this::isCacheAvailable);

    @Setter(onMethod_ = {@Autowired})
    protected SyncSessionProperties properties;

    @Setter(onMethod_ = {@Autowired(required = false)})
    private SessionMaintenanceObserver maintenanceObserver;

    // refresh session to storage interval
    private long updateInterval;

    private long maxInactiveInterval;

    private ScheduledExecutorService executor;

    @Override
    public void afterPropertiesSet() {
        maxInactiveInterval = properties.getTimeout().toMillis();

        // update session to storage interval
        updateInterval = maxInactiveInterval / 2;

        // update session job interval
        long delay = properties.getBatchJobDelay().toMillis();
        if (delay < 10000) {
            delay = 10000;
        }
        // Access times must reach the store well before other nodes consider the session expired.
        delay = Math.min(delay, Math.max(maxInactiveInterval / 4, 1000));
        // check session status scheduler
        executor = Executors.newScheduledThreadPool(1);
        executor.scheduleWithFixedDelay(this::batchJob, delay, delay, TimeUnit.MILLISECONDS);

        if (sessionEventService != null) {
            sessionEventService.addListener(this::eventHandler);
        }
    }

    @Override
    public void destroy() throws InterruptedException {
        if (executor == null) return;
        executor.shutdown();
        log.debug("{} executor shutdown...", "Session");
        if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
            executor.shutdownNow();
            log.error("Session executor did not shutdown gracefully within 30 seconds. Proceeding with forceful shutdown.");
        }
        log.debug("Session executor shutdown complete.");
    }

    private boolean isCacheAvailable() {
        return cacheVersion() != CACHE_UNAVAILABLE;
    }

    /**
     * Events may have been missed between two different versions, so sessions cached under
     * an older version must be reloaded before use.
     */
    private long cacheVersion() {
        if (sessionEventService == null) return 0;
        if (!sessionEventService.isAvailable()) {
            outageVersion.incrementAndGet();
            return CACHE_UNAVAILABLE;
        }
        return sessionEventService.getInvalidationVersion() + outageVersion.get();
    }

    // Only for sessions not cached yet, or a concurrent invalidation would be undone.
    private void init(T session) {
        session.valid = true;
        session.service = this;
    }

    @Override
    public SessionMetricsProvider getMetricsProvider() {
        return metrics;
    }

    public T find(String id) {
        if (id == null) return null;
        if (missingSessionCacheMap.containsKey(id)) {
            metrics.recordMiss();
            log.debug("session {} not exists", id);
            return null;
        }
        T session;
        long version = cacheVersion();
        if (version != CACHE_UNAVAILABLE) {
            session = findFromLocal(id, version);
            if (session == null) {
                metrics.recordMiss();
                // Load inside compute so a concurrent clear waits and then outdates what was loaded.
                session = sessions.compute(id, (key, cached) -> {
                    if (isInvalidated(key)) return cached;
                    if (cached != null && cached.valid && cached.cacheVersion >= version) return cached;
                    return toCache(findFromStore(key), cached, version);
                });
            } else {
                metrics.recordHit();
            }
        } else {
            metrics.recordMiss();
            T stored = findFromStore(id);
            // Never served from the cache, only kept so batchUpdate can flush its access time.
            session = sessions.compute(id, (key, cached) -> isInvalidated(key) ? cached : toCache(stored, cached, version));
        }
        if (session == null) {
            if (id.length() <= MAX_MISSING_ID_LENGTH && missingSessionCacheMap.size() < MAX_MISSING_SESSIONS) {
                missingSessionCacheMap.put(id, System.currentTimeMillis());
            }
        }
        return session;
    }

    /**
     * The row may still be readable while the session is being invalidated. The ID is recorded before the
     * cached copy is removed, so checking it inside compute never caches the session again.
     */
    private boolean isInvalidated(String id) {
        return missingSessionCacheMap.containsKey(id);
    }

    private T toCache(T session, T outdated, long version) {
        if (session == null) return null;
        init(session);
        session.cacheVersion = version;
        // The outdated copy may hold an access time that has not been flushed yet.
        if (outdated != null && outdated.lastAccessTime > session.lastAccessTime) {
            session.lastAccessTime = outdated.lastAccessTime;
        }
        return session;
    }

    /**
     * Keeps the cached copy until the next lookup reloads it, because its access time may not be flushed yet.
     */
    private T outdate(T cached) {
        cached.cacheVersion = CACHE_UNAVAILABLE;
        return cached;
    }

    private T findFromLocal(String id, long version) {
        T session = sessions.get(id);
        if (session == null || !session.valid || session.cacheVersion < version) return null;
        if ((session.lastAccessTime + session.maxInactiveInterval) > System.currentTimeMillis()) {
            return session;
        }
        sessions.remove(id, session);
        return null;
    }

    private T findFromStore(String id) {
        return store.find(id, System.currentTimeMillis());
    }

    public T create(
            long accessTime
            , String userAgent
            , String ip
    ) {
        try {
            T session = store.newInstance();
            session.setAsNew();
            session.createTime = accessTime;
            session.maxInactiveInterval = maxInactiveInterval;
            session.lastAccessTime = accessTime;
            session.lastUpdateAccessTime = accessTime;
            session.userAgent = userAgent;
            session.ip = ip;

            session.cacheVersion = cacheVersion();
            session.id = SessionUtil.generateId();
            init(session);
            sessions.put(session.id, session);
            metrics.recordPut();
            return session;
        } catch (Exception e) {
            throw new SyncSessionException(e);
        }
    }

    public void refresh(T session) {
        if (session == null) return;
        // Requests share the session, so save one at a time or an older snapshot could be written last.
        synchronized (session) {
            if (!session.isNew && !session.changed) return;
            // Reset before saving, so a change made meanwhile stays pending.
            session.changed = false;
            try {
                save(session);
            } catch (RuntimeException | Error e) {
                session.changed = true;
                throw e;
            }
        }
    }

    private void save(T session) {
        if (session.isNew) {
            doInsert(session, 0);
            session.isNew = false;
            metrics.recordRefresh();
        } else if (store.update(session) > 0) {
            metrics.recordRefresh();
            // This node ignores its own clear event, so outdate a different, older cached copy here.
            sessions.computeIfPresent(session.id, (id, cached) -> cached == session ? cached : outdate(cached));
            clearEvent(session.id);
        } else {
            session.valid = false;
            invalidateHandle(session.id);
        }
    }

    public boolean keepalive(String id) {
        T session = find(id);
        if (session == null) return false;
        session.setLastAccessTime(System.currentTimeMillis());
        return true;
    }

    protected T doInsert(T session, int count) {
        try {
            store.insert(session);
            return session;
        } catch (SyncSessionException e) {
            SQLException sqlException = e.getSqlException();
            if (isDuplicateKey(sqlException) && count < properties.getMaxRetryInsert()) {
                rotateSessionId(session);
                return doInsert(session, count + 1);
            }
            throw e;
        } catch (Exception e) {
            throw new SyncSessionException(e);
        }
    }

    private boolean isDuplicateKey(SQLException sqlException) {
        if (sqlException == null) return false;
        if (sqlException instanceof SQLIntegrityConstraintViolationException) {
            return true;
        }
        String sqlState = sqlException.getSQLState();
        return "23505".equals(sqlState) || sqlException.getErrorCode() == 1062;
    }

    private void rotateSessionId(T session) {
        String oldId = session.getId();
        String newId = SessionUtil.generateId();
        session.id = newId;
        if (oldId != null) {
            sessions.remove(oldId, session);
        }
        sessions.put(newId, session);
    }

    public void invalidate(SyncSession session) {
        if (session == null) return;
        session.valid = false;
        invalidate(session.id);
    }

    public void invalidate(String id) {
        if (id == null) return;
        invalidateHandle(id);
        int count = store.delete(id);
        if (count > 0) {
            metrics.recordInvalidate();
            invalidateEvent(id);
        }
    }

    protected void batchJob() {
        long now = System.currentTimeMillis();
        long started = System.nanoTime();
        metrics.startJob(now);
        boolean success = false;
        try {
            batchJob(now);
            success = true;
        } catch (Throwable e) {
            // Anything thrown from here would cancel the schedule.
            log.error(e.getMessage(), e);
        } finally {
            metrics.completeJob(System.currentTimeMillis(), success);
            recordMaintenanceDuration(Task.JOB, success, started);
        }
    }

    protected void batchJob(long now) {
        runMaintenanceTask(Task.FLUSH_ACCESS_TIME, () -> batchUpdate(now), metrics::completeAccessTimeFlush);
        runMaintenanceTask(Task.PURGE_EXPIRED, () -> batchInvalidate(now), metrics::completeExpiredPurge);
    }

    private void runMaintenanceTask(Task task, LongSupplier work, LongBiConsumer onSuccess) {
        long started = System.nanoTime();
        boolean success = false;
        try {
            long count = work.getAsLong();
            onSuccess.accept(System.currentTimeMillis(), count);
            success = true;
            log.debug("{}: {} [{}ms]", task, count, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } finally {
            recordMaintenanceDuration(task, success, started);
        }
    }

    private void recordMaintenanceDuration(Task task, boolean success, long started) {
        if (maintenanceObserver == null) return;
        try {
            maintenanceObserver.record(task, success, System.nanoTime() - started);
        } catch (RuntimeException e) {
            log.warn("Failed to record session maintenance duration for {}", task, e);
        }
    }

    @FunctionalInterface
    private interface LongBiConsumer {
        void accept(long time, long count);
    }

    protected long batchInvalidate(long now) {
        long validTime = now - maxInactiveInterval;
        clearExpired(missingSessionCacheMap, validTime);
        clearExpired(clearEventEchoGuardMap, validTime);
        clearExpired(invalidateEventEchoGuardMap, validTime);
        for (var entry : sessions.entrySet()) {
            T session = entry.getValue();
            if ((session.lastAccessTime + session.maxInactiveInterval) <= now) {
                sessions.remove(entry.getKey(), session);
            }
        }
        return store.deleteAllInvalidate(now);
    }

    protected int batchUpdate(long now) {
        int originSize = sessions.size();
        if (originSize == 0) return originSize;

        List<T> updates = new ArrayList<>(originSize);
        for (var entry : sessions.entrySet()) {
            T session = entry.getValue();
            long lastAccessTime = session.lastAccessTime;
            if ((lastAccessTime + session.maxInactiveInterval) <= now) continue;
            if (lastAccessTime == session.lastUpdateAccessTime) continue;
            if (session.lastUpdateAccessTime <= now - Math.min(updateInterval, session.maxInactiveInterval / 2)) {
                updates.add(session);
            }
        }

        // Nodes flushing the same sessions must lock the rows in the same order, or they can deadlock.
        updates.sort(Comparator.comparing(SyncSession::getId));
        int[] counts = store.updateLastAccessTime(updates);
        return processUpdateResults(updates, counts);
    }

    private void clearExpired(ConcurrentMap<String, Long> map, long validTime) {
        for (var entry : map.entrySet()) {
            if (entry.getValue() <= validTime) {
                map.remove(entry.getKey(), entry.getValue());
            }
        }
    }

    private int processUpdateResults(List<T> updates, int[] counts) {
        if (updates == null || updates.isEmpty() || counts == null || counts.length == 0) return 0;
        int count = 0;
        int length = Math.min(updates.size(), counts.length);
        for (int i = 0; i < length; i++) {
            int result = counts[i];
            if (result == 0) {
                sessions.remove(updates.get(i).id);
            } else {
                count++;
            }
        }
        return count;
    }


    private void clearEvent(String id) {
        publishEvent(EventType.CLEAR, id);
    }

    private void invalidateEvent(String id) {
        publishEvent(EventType.INVALIDATE, id);
    }

    private void publishEvent(String type, String id) {
        if (sessionEventService == null) return;
        ConcurrentMap<String, Long> echoGuardMap;
        if (type.equals(EventType.INVALIDATE)) {
            echoGuardMap = invalidateEventEchoGuardMap;
            echoGuardMap.put(id, System.currentTimeMillis());
        } else if (type.equals(EventType.CLEAR)) {
            echoGuardMap = clearEventEchoGuardMap;
            if (dropOutdatedClearEchoGuards() != CACHE_UNAVAILABLE) {
                echoGuardMap.put(id, System.currentTimeMillis());
            }
        } else {
            return;
        }
        try {
            sessionEventService.send(type + SPLIT + id);
        } catch (RuntimeException | Error e) {
            // No echo will come back, so do not ignore another node's next event.
            echoGuardMap.remove(id);
            throw e;
        }
    }

    private void eventHandler(String body) {
        log.debug("event body: {}", body);
        String[] array = body.split(SPLIT);
        if (array.length != 2) return;
        String type = array[0];
        String id = array[1];
        if (type.equals(EventType.INVALIDATE)) {
            if (invalidateEventEchoGuardMap.remove(id) != null) return;
            invalidateHandle(id);
        } else if (type.equals(EventType.CLEAR)) {
            dropOutdatedClearEchoGuards();
            if (clearEventEchoGuardMap.remove(id) != null) return;
            clearHandle(id);
        }
    }

    /**
     * An echo lost in an outage would leave its guard behind to swallow another node's clear event.
     */
    private long dropOutdatedClearEchoGuards() {
        long version = cacheVersion();
        if (version != clearEchoGuardVersion) {
            clearEventEchoGuardMap.clear();
            clearEchoGuardVersion = version;
        }
        return version;
    }

    private void clearHandle(String id) {
        sessions.computeIfPresent(id, (key, cached) -> outdate(cached));
        metrics.recordClear();
    }

    private void invalidateHandle(String id) {
        missingSessionCacheMap.put(id, System.currentTimeMillis());
        T session = sessions.remove(id);
        if (session != null) {
            session.valid = false;
            metrics.recordEvict();
        }
    }
}
