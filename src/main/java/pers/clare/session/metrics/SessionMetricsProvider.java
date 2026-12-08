package pers.clare.session.metrics;

import java.util.function.BooleanSupplier;

public interface SessionMetricsProvider {
    /**
     * Returns a snapshot of cumulative session cache and lifecycle statistics for this service instance.
     */
    SessionStats getStats();

    /** Returns a live cache availability check, or {@code null} if this provider omits it. */
    default BooleanSupplier getCacheAvailability() {
        return null;
    }

    /** Returns the maintenance state, or {@code null} if the implementation omits it. */
    default SessionMaintenanceStats getMaintenanceStats() {
        return null;
    }
}
