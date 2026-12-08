package pers.clare.session.metrics;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * An immutable snapshot of one service instance's cumulative cache and lifecycle counters.
 */
@Getter
@AllArgsConstructor
public final class SessionStats {
    private final long hitCount;
    private final long missCount;
    private final long putCount;
    private final long evictCount;
    private final long clearCount;
    /** Successful writes of new or changed sessions through refresh. */
    private final long refreshCount;
    /** Successful explicit removals from the session store. */
    private final long invalidateCount;

    public SessionStats(long hitCount, long missCount, long putCount, long evictCount, long clearCount) {
        this(hitCount, missCount, putCount, evictCount, clearCount, 0, 0);
    }

    /** New sessions created in the local cache. */
    public long getCreateCount() {
        return putCount;
    }

    public long getRequestCount() {
        return hitCount + missCount;
    }

    public double getHitRate() {
        long requestCount = getRequestCount();
        return requestCount == 0 ? 0.0 : (double) hitCount / requestCount;
    }

    public double getMissRate() {
        long requestCount = getRequestCount();
        return requestCount == 0 ? 0.0 : (double) missCount / requestCount;
    }
}
