package pers.clare.session.event;

import java.util.function.Consumer;

public interface SyncSessionEventService {

    /**
     * Send session clear events.
     */
    void send(String body);

    /**
     * Listen for session clear events.
     */
    void addListener(Consumer<String> listener);

    /*
     * Affects whether the session manage can be cached.
     */
    boolean isAvailable();

    /**
     * Thread-safe, monotonically increasing version. Increment whenever events may
     * have been missed, before making a recovered connection available again. Sessions
     * cached under an older version are reloaded from the store.
     * Without it, only outages seen through {@link #isAvailable()} are detected.
     */
    default long getInvalidationVersion() {
        return 0;
    }
}
