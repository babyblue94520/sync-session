package pers.clare.session.service;

import pers.clare.session.metrics.SessionMetricsProvider;

public interface SyncSessionService<T extends SyncSession> extends SyncSessionInvalidateService {
    /**
     * Returns the metrics provider, or {@code null} if this service does not expose metrics.
     */
    default SessionMetricsProvider getMetricsProvider() {
        return null;
    }

    T find(String sessionId);

    T create(long accessTime, String userAgent, String ip);

    void invalidate(T session);

    void refresh(T session);

    boolean keepalive(String sessionId);
}
