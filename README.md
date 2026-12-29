# Sync Session

Sync Session is a Spring Boot library for shared session management in distributed systems.
It stores session state in a shared store and uses an event bus to keep each node's local cache converged.
It is designed for microservice architectures where a request may pass through multiple services, and each service needs to validate the session independently without sacrificing security or performance.
The request's authenticated identity remains verifiable throughout the entire service chain: every service validates the session as user-originated context instead of trusting an internal service-to-service protocol or a caller-supplied user ID.

Languages: English | Traditional Chinese: `README.zh-TW.md`

## What This Library Solves

Use Sync Session when you want:

- one session shared by multiple Spring Boot services
- each microservice to verify sessions locally while serving the same request flow
- server-side session invalidation across nodes
- centralized session security with local-cache performance
- preserve user authentication across service boundaries, so APIs execute on behalf of a validated user rather than an arbitrary `userId` parameter
- cookie or header based session id transport
- a simple RDBMS-backed session store without Spring Session

## User-originated Request Validation

In a microservice request flow, authentication must remain verifiable even when the request crosses service boundaries. Each service validates the session before processing the request and derives the current user from that validated session.

This prevents an internal service-to-service protocol from becoming an implicit authentication mechanism. It also prevents an API from performing a user-specific action merely because the caller supplied a `userId`. Request parameters may identify a target resource, but the caller's identity must come from the validated session.

## Requirements

| Minimum Java version | Spring Boot version used to build | `sync-session` versions |
| --- | --- | --- |
| 17 | 4.2.0 | `4.0.0-RELEASE`, `4.1.0-RELEASE` |
| 17 | 3.0.0 | `2.0.0-RELEASE`, `2.0.1-RELEASE`, `3.0.0-RELEASE`, `3.1.0-RELEASE`, `3.2.0-RELEASE` |
| 11 | 2.5.6 | `1.0.0-RELEASE`, `1.1.0-RELEASE`, `1.2.0-RELEASE` |

- Sync Session 4.x requires Servlet 6.1+.
- Database: MySQL, H2, or PostgreSQL

## Add Dependency

Choose the dependency version for your application's Java and Spring Boot stack using the table above. The example uses `4.1.0-RELEASE`. To install the version from this checkout into your local Maven repository, run `./mvnw install` (`.\mvnw.cmd install` on Windows).

```xml
<dependency>
  <groupId>io.github.babyblue94520</groupId>
  <artifactId>sync-session</artifactId>
  <version>4.1.0-RELEASE</version>
</dependency>
```

UUIDv7 generation uses `uuid-creator` internally.

## Quick Start

### 1. Enable Sync Session

```java
@EnableSyncSession
@Configuration
public class SessionConfig {
}
```

### 2. Configure the library

```yaml
sync-session:
  name: SSESSIONID
  mode: Cookie
  store: DataSource
  timeout: 30m
  clazz: com.example.session.TokenSession
  ds:
    table-name: session
```

### 3. Read or create a session in a request

```java
SyncSessionRequestContext<SyncSession> sessionContext = SyncSessionRequestContextHolder.get();
SyncSession session = sessionContext.getSession(true);
```

### 4. Update fields on a custom session class

```java
public class TokenSession extends SyncSession {
    private String csrfToken;

    public void setCsrfToken(String csrfToken) {
        this.csrfToken = csrfToken;
        this.setAsChanged();
    }
}
```

Register the custom session class in configuration:

```yaml
sync-session:
  clazz: com.example.session.TokenSession
```

```java
SyncSessionRequestContext<TokenSession> sessionContext = SyncSessionRequestContextHolder.get();
TokenSession session = sessionContext.getSession(true);
session.setUsername("clare");
session.setCsrfToken("token");
```

### 5. Invalidate a session

```java
session.invalidate();
```

## Common Usage

### Session id transport

Sync Session supports two transport modes:

- `Cookie` (default): `Set-Cookie: SSESSIONID=...`
- `Header`: request/response header `SSESSIONID`

Example:

```yaml
sync-session:
  mode: Header
```

### Store type

Two store types are available:

- `DataSource` (default): recommended for distributed systems
- `Local`: local file persistence for single-node or demo use

Example:

```yaml
sync-session:
  store: Local
  local:
    path: temp
    file-name: session.ser
```

### Invalidate by username

Invalidate all sessions for a user:

```java
syncSessionService.invalidateByUsername(username);
```

Or exclude specific session ids:

```java
syncSessionService.invalidateByUsername(username, excludeSessionId1, excludeSessionId2);
```

## Distributed Deployment

For multi-node deployments, provide a `SyncSessionEventService` implementation.
This is the bridge between the shared session store and each node's local in-memory cache.

```java
@Log4j2
@Service
@RequiredArgsConstructor
public class NatsSyncSessionEventService implements SyncSessionEventService, InitializingBean {
    private final Connection natsConnection;
    
    private final List<Consumer<String>> messageListeners = new CopyOnWriteArrayList<>();
    
    @Override
    public void afterPropertiesSet() throws Exception {
      dispatcher = natsConnection.createDispatcher(this::onMessage);
    }

    private void onMessage(Message message) {
      String payload = new String(message.getData());
      for (Consumer<String> listener : messageListeners) {
        try {
          listener.accept(payload);
        } catch (Exception e) {
          log.error(e.getMessage(), e);
        }
      }
    }
    
    @Override
    public void send(String body) {
        // publish body to NATS subject
      NatsMessage msg = NatsMessage.builder()
              .subject(topic)
              .data(body)
              .build();
      natsConnection.publish(msg);
    }

    @Override
    public void addListener(Consumer<String> listener) {
        // subscribe once and call listener.accept(body)
      messageListeners.add(listener);
    }

    @Override
    public boolean isAvailable() {
        // check bus health
        return true;
    }

    @Override
    public long getInvalidationVersion() {
        // AtomicLong incremented by the connection callback on every disconnect
        return invalidationVersion.get();
    }
}
```

### Event payloads

Typical payloads are:

- `INVALIDATE\n<sessionId>`
- `CLEAR\n<sessionId>`

### Multi-node event flow

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant NodeA as Node A
    participant Store as Shared Store
    participant Bus as Event Bus
    participant NodeB as Node B

    Client->>NodeA: Request updates session
    NodeA->>Store: insert/update/delete session

    alt invalidate session
        NodeA->>NodeA: invalidateHandle(sessionId)
        NodeA->>Bus: send("INVALIDATE\n<sessionId>")
        Bus-->>NodeB: INVALIDATE event
        NodeB->>NodeB: invalidateHandle(sessionId)
    else clear local cache only
        NodeA->>NodeA: clearHandle(sessionId)
        NodeA->>Bus: send("CLEAR\n<sessionId>")
        Bus-->>NodeB: CLEAR event
        NodeB->>NodeB: clearHandle(sessionId)
    end
```

### Expected behavior

Your `SyncSessionEventService` implementation should:

- publish raw event bodies to a shared topic, subject, or channel
- subscribe once and forward every message back to Sync Session
- return `false` from `isAvailable()` when the bus is unhealthy
- increment `getInvalidationVersion()` whenever events may have been missed, before `isAvailable()` returns `true` again
- after a reconnect, report the bus as available only once the subscription is active again. For NATS that is the `RESUBSCRIBED` event, because `RECONNECTED` comes earlier and events in between are lost
- detect silent connection loss quickly, for example with a short NATS ping interval. Until it is noticed, this instance keeps serving its cached sessions
- deliver events back to the sending instance too, because it ignores the next `CLEAR` for a session it has just updated
- throw from `send()` when an event cannot be sent, and avoid silently dropping messages

### If the event bus is unavailable

When `isAvailable()` returns `false`:

- local cache is not trusted for reads
- `find(id)` reads directly from the shared store
- access times are still flushed to the store by the batch job, so active sessions do not expire
- correctness is preferred over cache speed

After recovery, sessions cached before the outage are reloaded from the shared store on their next read, keeping the latest local access time.
`getInvalidationVersion()` is optional and defaults to `0`. Without it, an outage is only noticed if this instance calls `isAvailable()` while the bus is down, for example through a request or a metrics scrape.
Events that this instance fails to publish are not resent, so other instances that stayed connected can keep an older copy.

## Session Cache Metrics

The default `SyncSessionService` exposes cumulative, per-instance cache and lifecycle statistics with either the Local or DataSource store.

```java
SessionMetricsProvider metrics = sessionService.getMetricsProvider();
if (metrics != null) {
    SessionStats stats = metrics.getStats();
}
```

Both types are in `pers.clare.session.metrics`. A custom `SyncSessionService` can return `null` from `getMetricsProvider()`.

| `SessionStats` methods | What they measure |
| --- | --- |
| `getHitCount()`, `getMissCount()` | Each `find(id)` with a non-null ID counts once. A valid local session is a hit. A lookup that reaches the store or is short-circuited by a known missing ID is a miss. Store failures and fallback when the event bus is unavailable also count as misses. |
| `getPutCount()`, `getCreateCount()` | New sessions added to the local cache by `create()`. Both methods return the same count. |
| `getRefreshCount()` | Successful store writes by `refresh()` when it inserts a new session or updates a changed session. |
| `getInvalidateCount()` | Sessions explicitly removed from the store by the current instance, including individual removals through `invalidateByUsername()`. |
| `getEvictCount()` | Cached sessions removed by explicit or received invalidation, or when an update finds that a session is gone from the store. Expiration is excluded. |
| `getClearCount()` | Incoming `CLEAR` events handled for individual session IDs, including events for IDs absent from the local cache. The node ignores echoes of its own events. |
| `getRequestCount()`, `getHitRate()`, `getMissRate()` | Hits plus misses and their respective shares, from `0.0` to `1.0`. Both rates start at `0.0`. |

### Export to Prometheus with Spring Boot Actuator

Add `spring-boot-starter-actuator` and `micrometer-registry-prometheus` to the application. Put this configuration in the application's component scan. Each counter reads the latest snapshot when sampled.

```java
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import pers.clare.session.metrics.SessionMetricsProvider;
import pers.clare.session.service.SyncSessionService;

@Configuration(proxyBeanMethods = false)
public class SyncSessionMetricsConfiguration {
    @Bean
    public MeterBinder syncSessionMetrics(SyncSessionService<?> sessionService) {
        return registry -> {
            SessionMetricsProvider metrics = sessionService.getMetricsProvider();
            if (metrics == null) {
                return;
            }

            var cacheAvailability = metrics.getCacheAvailability();
            if (cacheAvailability != null) {
                Gauge.builder("sync.session.cache.available", cacheAvailability, check -> check.getAsBoolean() ? 1 : 0)
                        .strongReference(true).register(registry);
            }

            FunctionCounter.builder("sync.session.cache.requests", metrics, p -> p.getStats().getHitCount())
                    .tag("result", "hit").register(registry);
            FunctionCounter.builder("sync.session.cache.requests", metrics, p -> p.getStats().getMissCount())
                    .tag("result", "miss").register(registry);
            FunctionCounter.builder("sync.session.cache.puts", metrics, p -> p.getStats().getPutCount())
                    .register(registry);
            FunctionCounter.builder("sync.session.cache.evictions", metrics, p -> p.getStats().getEvictCount())
                    .register(registry);
            FunctionCounter.builder("sync.session.cache.clears", metrics, p -> p.getStats().getClearCount())
                    .register(registry);
            FunctionCounter.builder("sync.session.create", metrics, p -> p.getStats().getCreateCount())
                    .register(registry);
            FunctionCounter.builder("sync.session.refresh", metrics, p -> p.getStats().getRefreshCount())
                    .register(registry);
            FunctionCounter.builder("sync.session.invalidate", metrics, p -> p.getStats().getInvalidateCount())
                    .register(registry);
        };
    }
}
```

Expose the endpoint in `application.properties`.

```properties
management.endpoints.web.exposure.include=health,prometheus
```

After exercising the session cache, check `/actuator/prometheus` for `sync_session_cache_requests_total` with `result="hit"` and `result="miss"`. The endpoint also reports `sync_session_cache_puts_total`, `sync_session_cache_evictions_total`, and `sync_session_cache_clears_total`.

The `sync_session_cache_available` gauge is `1` when the instance can use its local Session cache for lookups, and `0` when lookups bypass that cache because its event service is unavailable. An instance with no event service configured reports `1`.

The lifecycle counters are `sync_session_create_total`, `sync_session_refresh_total`, and `sync_session_invalidate_total`.

### Maintenance job metrics

`SessionMetricsProvider.getMaintenanceStats()` exposes the running flag, last start, completion and success timestamps, and the last successful time of each stage. Timestamps are epoch milliseconds and start at zero. `flushedSessions()` and `expiredSessionsDeleted()` sum the counts returned by successfully completed stages.

Register a `SessionMaintenanceObserver` bean to receive one duration sample per attempted job or stage. Each sample provides the task, success flag, and duration in nanoseconds. The scheduler runs `FLUSH_ACCESS_TIME` first and `PURGE_EXPIRED` second. If the first stage throws, the job and the attempted stage report failure, and the purge retains its previous state. A successful empty stage still advances its success timestamp.

## Configuration Reference

```yaml
sync-session:
  name: SSESSIONID
  mode: Cookie
  store: DataSource
  timeout: 30m
  batch-job-delay: 1m
  max-retry-insert: 5
  ds:
    bean-name:
    table-name: session
    update-batch-size: 100
  local:
    persistence: false
    path: temp
    file-name: session.ser
```

### Main properties

- `sync-session.name`: session id key used by cookie/header
- `sync-session.mode`: `Cookie` or `Header`
- `sync-session.store`: `DataSource` or `Local`
- `sync-session.timeout`: session timeout
- `sync-session.clazz`: custom session class, must extend `SyncSession`
- `sync-session.batch-job-delay`: background cleanup/update interval, at least 10 seconds but never more than a quarter of `timeout`
- `sync-session.max-retry-insert`: retry count when generated session id collides

### `ds` properties

- `bean-name`: choose a specific `DataSource` bean
- `table-name`: session table name
- `update-batch-size`: batch size for last-access-time updates

### `local` properties

- `persistence`: persist sessions to local file on shutdown
- `path`: persistence directory
- `file-name`: persistence file name

## Session Model Notes

- session id uses UUIDv7 for better index locality
- session attributes are stored from your custom `SyncSession` subclass
- configure the subclass with `sync-session.clazz`
- if you add custom setters, call `setAsChanged()` when the session content changes
- a stored session whose attributes no longer fit this class is logged as an error and treated as not logged in, so keep field types compatible when upgrading
- `setMaxInactiveInterval()` overrides `timeout` for one session and is stored with it. Keep it above twice `batch-job-delay`, or another node may delete the session while it is in use
- `getSession()` returns `null` once the session has been invalidated, also within the same request
- the session cookie is marked `Secure` when `request.isSecure()` is `true`. Behind a proxy that terminates TLS, configure forwarded headers

## Schema

When using `DataSource` store, Sync Session initializes the table from the SQL scripts under `src/main/resources/schema`
using the configured `ds.table-name`. Existing tables are not altered. Session IDs are matched case-sensitively whatever the column collation.

## Stress Test Reference

The following results are reference measurements from the database-specific `SessionCreateStress*Test` classes.
It is useful for rough capacity planning, but it should not be treated as a guaranteed production baseline.

### Environment

- Database: MySQL 8 / PostgreSQL
- CPU: `Intel(R) Core(TM) i7-6700 CPU @ 3.40GHz`
- Memory max capacity: `32 GB`
- Memory type: `DDR4`
- Memory type detail: `Synchronous`
- Memory speed: `2133 MT/s`

### Test input

- Threads: `100`
- Target sessions: `1,000,000`
- Cache access operations: `100,000,000`; database access operations: `1,000,000`

### Final result

The measurements below use `100,000,000` cache-hit operations and `1,000,000` database-read operations.

MySQL:

```text
session stress completed: threads=100, targetSessions=1000000, create[success=1000000, failure=0, elapsed=64377ms, rps=15533.34, latencyMs[min=1.973, mid=5.958, max=77.117]], cacheHit[success=100000000, failure=0, elapsed=4996ms, rps=20012963.60, latencyMs[min=0.000, mid=0.000, max=61.160]], databaseFind[success=1000000, failure=0, elapsed=14434ms, rps=69278.47, latencyMs[min=0.178, mid=1.146, max=31.402]], jvmSessions[count=1000000, heapDelta=392.39MB (0.3832GB)], tableRows[count=4237289, added=1000000]
```

PostgreSQL:

```text
session stress completed: threads=100, targetSessions=1000000, create[success=1000000, failure=0, elapsed=32892ms, rps=30402.01, latencyMs[min=0.446, mid=2.645, max=235.973]], cacheHit[success=100000000, failure=0, elapsed=4702ms, rps=21267488.28, latencyMs[min=0.000, mid=0.002, max=40.837]], databaseFind[success=1000000, failure=0, elapsed=11278ms, rps=88662.54, latencyMs[min=0.179, mid=0.903, max=35.572]], jvmSessions[count=1000000, heapDelta=382.39MB (0.3734GB)], tableRows[count=7270040, added=1000000]
```

### How to read the numbers

- `threads`: worker threads used by the stress test
- `targetSessions`: total number of sessions the test tries to create
- `create`: session creation phase, including store insert and local cache retention
- `cacheHit`: `100,000,000` access operations that hit the local session cache
- `databaseFind`: `1,000,000` access operations that bypass local cache and query the store
- `success`: operations completed successfully in each phase
- `failure`: failed operations in each phase
- `elapsed`: phase wall-clock time
- `rps`: average completed operations per second for the phase
- `latencyMs.min`: fastest observed operation latency
- `latencyMs.mid`: representative middle latency after trimming the lowest `10%` and highest `10%` samples
- `latencyMs.max`: slowest observed operation latency
- `jvmSessions.count`: local in-memory session count held by the JVM after the run
- `jvmSessions.heapDelta`: observed JVM heap growth before vs. after the stress run
- `tableRows.count`: total rows in the session table after the run
- `tableRows.added`: rows inserted by this stress run

### What this result means

- both runs created `1,000,000` sessions successfully with no failures
- MySQL created sessions in about `64.4` seconds at around `15,533 sessions/sec`
- PostgreSQL created sessions in about `32.9` seconds at around `30,402 sessions/sec`
- local cache completed `100,000,000` reads in `4.996` seconds on MySQL and `4.702` seconds on PostgreSQL
- local cache throughput reached about `20,012,964 ops/sec` on MySQL and `21,267,488 ops/sec` on PostgreSQL
- compared with forced database reads, the local cache reached about `289x` the MySQL throughput and `240x` the PostgreSQL throughput
- forced database reads completed at around `69,278 ops/sec` on MySQL and `88,663 ops/sec` on PostgreSQL
- the JVM retained about `1,000,000` local sessions after each run, with observed heap growth around `392.39 MB` on MySQL and `382.39 MB` on PostgreSQL
- `tableRows.added=1000000` confirms that each run inserted the expected number of rows
- based on this run, the retained in-memory session footprint was relatively modest compared with the total session count, but actual production memory usage still depends on your custom session fields, GC behavior, and surrounding application load

### Notes

- `mid` removes the lowest `10%` and highest `10%` latency samples, then takes the middle value from the remaining range
- `heapDelta` is the observed JVM heap increase before and after the stress run
- `tableRows.count` may include rows created before the current run; use `tableRows.added` to validate this run's insert count
- latency samples are capped at `1,000,000` per phase to avoid allocating hundreds of megabytes for a `100,000,000`-operation cache run; throughput counters still include every operation
