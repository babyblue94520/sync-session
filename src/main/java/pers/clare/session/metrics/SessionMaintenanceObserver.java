package pers.clare.session.metrics;

/** Optional Spring bean for recording duration samples after maintenance completes. */
@FunctionalInterface
public interface SessionMaintenanceObserver {
    enum Task {
        JOB,
        FLUSH_ACCESS_TIME,
        PURGE_EXPIRED
    }

    /** Called after each attempted task. Implementations should return promptly. */
    void record(Task task, boolean success, long durationNanos);
}
