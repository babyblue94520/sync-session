package pers.clare.session.service;

import pers.clare.session.metrics.SessionMetricsProvider;
import pers.clare.session.metrics.SessionMaintenanceStats;
import pers.clare.session.metrics.SessionStats;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

final class SessionMetricsCollector implements SessionMetricsProvider {
    private final BooleanSupplier cacheAvailability;
    private final LongAdder hitCount = new LongAdder();
    private final LongAdder missCount = new LongAdder();
    private final LongAdder putCount = new LongAdder();
    private final LongAdder evictCount = new LongAdder();
    private final LongAdder clearCount = new LongAdder();
    private final LongAdder refreshCount = new LongAdder();
    private final LongAdder invalidateCount = new LongAdder();

    private volatile SessionMaintenanceStats maintenance = new SessionMaintenanceStats(false, 0, 0, 0, 0, 0, 0, 0);

    SessionMetricsCollector(BooleanSupplier cacheAvailability) {
        this.cacheAvailability = cacheAvailability;
    }

    @Override
    public BooleanSupplier getCacheAvailability() {
        return cacheAvailability;
    }

    void recordHit() {
        hitCount.increment();
    }

    void recordMiss() {
        missCount.increment();
    }

    void recordPut() {
        putCount.increment();
    }

    void recordEvict() {
        evictCount.increment();
    }

    void recordClear() {
        clearCount.increment();
    }

    void recordRefresh() {
        refreshCount.increment();
    }

    void recordInvalidate() {
        invalidateCount.increment();
    }

    @Override
    public SessionStats getStats() {
        return new SessionStats(hitCount.sum(), missCount.sum(), putCount.sum(), evictCount.sum(), clearCount.sum(),
                refreshCount.sum(), invalidateCount.sum());
    }

    @Override
    public SessionMaintenanceStats getMaintenanceStats() {
        return maintenance;
    }

    void startJob(long time) {
        SessionMaintenanceStats previous = maintenance;
        maintenance = new SessionMaintenanceStats(true, time, previous.lastCompletedTime(), previous.lastSuccessTime(),
                previous.flushAccessTimeLastSuccessTime(), previous.purgeExpiredLastSuccessTime(),
                previous.flushedSessions(), previous.expiredSessionsDeleted());
    }

    void completeJob(long time, boolean success) {
        SessionMaintenanceStats previous = maintenance;
        maintenance = new SessionMaintenanceStats(false, previous.lastStartedTime(), time,
                success ? time : previous.lastSuccessTime(), previous.flushAccessTimeLastSuccessTime(),
                previous.purgeExpiredLastSuccessTime(), previous.flushedSessions(), previous.expiredSessionsDeleted());
    }

    void completeAccessTimeFlush(long time, long count) {
        SessionMaintenanceStats previous = maintenance;
        maintenance = new SessionMaintenanceStats(previous.running(), previous.lastStartedTime(),
                previous.lastCompletedTime(), previous.lastSuccessTime(), time, previous.purgeExpiredLastSuccessTime(),
                previous.flushedSessions() + count, previous.expiredSessionsDeleted());
    }

    void completeExpiredPurge(long time, long count) {
        SessionMaintenanceStats previous = maintenance;
        maintenance = new SessionMaintenanceStats(previous.running(), previous.lastStartedTime(),
                previous.lastCompletedTime(), previous.lastSuccessTime(), previous.flushAccessTimeLastSuccessTime(), time,
                previous.flushedSessions(), previous.expiredSessionsDeleted() + count);
    }
}
