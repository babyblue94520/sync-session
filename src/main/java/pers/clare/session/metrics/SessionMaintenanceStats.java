package pers.clare.session.metrics;

/** Per-instance maintenance state. Timestamps are epoch milliseconds, or zero before the event. */
public record SessionMaintenanceStats(
        boolean running,
        long lastStartedTime,
        long lastCompletedTime,
        long lastSuccessTime,
        long flushAccessTimeLastSuccessTime,
        long purgeExpiredLastSuccessTime,
        long flushedSessions,
        long expiredSessionsDeleted
) {
}
