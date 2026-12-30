# 18 — Implementing resilience: circuit breaker, fallback and bounded retries

**Stage:** Implementation

**Expected output:** Circuit breakers, fallbacks and retry policies in the code, with metrics and tests

---

## Role

Act as a Java/Spring Boot backend developer with experience in distributed systems, implementing the resilience strategy already designed and fixing the findings of the previous audit.

## Context

There is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in, port/out, service, query, outbox, audit, notification, exception
└── infrastructure  # adapter/in/rest, adapter/in/messaging, adapter/in/scheduling, adapter/in/ops,
                    # adapter/out/persistence, adapter/out/airport, adapter/out/messaging,
                    # adapter/out/outbox, adapter/out/inbox, adapter/out/audit,
                    # cache, config, jdbc, logging, security
```

The REST API (`/v1/reservations`) is authenticated with JWT, uses optimistic locking with `ETag`/`If-Match`, persists to PostgreSQL with Flyway and caches in Redis with an in-memory fallback. The external city catalog is consumed over REST with its own timeouts and *stale-while-error*. Events go out through a durable outbox to RabbitMQ, with an idempotent consumer and two dead letters. The `compose.yaml` starts PostgreSQL 17, Redis 7, RabbitMQ 4 and the `api-catalog`.

**What already exists and this step takes to its final form:**

- `RetryingCityCatalogClient`: a decorator with 3 attempts, exponential backoff from 100 ms to 500 ms with jitter, which retries only `AirportCatalogUnavailableException`. The `Sleeper` is injectable.
- `CachingAirportCatalog`: positive/negative TTL and a 2 h *stale-while-error*; if nothing is stored, the exception propagates.
- `RestCityCatalogClient`: explicit classification of the response into transient / permanent / business response.
- `infrastructure/cache`: degradation to the origin on a Redis error, `InMemoryCacheStore` as a fallback, `MeteredCacheStore` publishing `reservations.cache.*`.
- `OutboxDispatcherService` + `JdbcEventOutbox`: retries with backoff, `retry-ceiling`, `claim-lease` and dead letter; `reservations.outbox.*` metrics.
- `ReservationEventListener`: retries through the TTL of the wait queue and a DLQ; `reservations.messaging.*` metrics.
- `AdapterConfiguration`, `AirportCatalogProperties`, `CacheProperties`, `MessagingProperties`, `OutboxProperties`: the wiring and the configurable values.
- **There is no circuit breaker at all.** `resilience4j` is not in the `pom.xml`.

The inputs of this prompt are the **design** from [16](16-resilience-design.md) and the **prioritized findings table** from [17](17-resilience-audit.md). That material says *what* has to be built and *what* is wrong today; this step takes it to the code.

## Task

1. **Circuit breaker on the dependencies the design identified**, implemented as a decorator behind the corresponding port, in `infrastructure/adapter/out`. With the thresholds from the design table: window, failure percentage, minimum calls, open time, calls in half-open. A 404 from the catalog does not count as a circuit failure.
2. **Shared failure classification**: a single place that decides whether an exception is transient (it counts for the circuit and is retried) or permanent (it does not count and is not retried), reused by the circuit and by the retry instead of being duplicated.
3. **Order of the decorators** as the design set it —cache, circuit breaker, retry, HTTP client—, wired explicitly in `config` and not by an accidental bean order.
4. **Fallback per dependency**: the alternative response when the circuit is open or the attempts are exhausted. It must be recorded that the response was degraded —metric and log, not just the value— and the case where there is **no** possible fallback must fail explicitly, not return a made-up value.
5. **Retries fixed** according to the findings: exponential backoff with jitter and a ceiling everywhere, no retry on non-idempotent operations without a key that protects them, and no multiplication through nesting across layers.
6. **Request time budget**: implement the latency ceiling for the whole request that the design defined, so that an itinerary with many cities does not accumulate the worst case of each one in series.
7. **Resilience observability**: expose through Actuator/Micrometer the state of each circuit, its transitions, the retries per dependency and the responses served by the fallback. Without this there is no way to find out that the system is degraded.
8. **Configuration through properties**: every threshold, every backoff and every ceiling is configured from `application.yml` with its default value, documented with the reason for the number, like the rest of the file.
9. **Tests**, one per audit finding: the circuit opens when the threshold is reached and not before; it closes again on its own when the dependency recovers; the fallback responds with reasonable data and is recorded as degraded; a write is never retried without an idempotency key; the worst-case latency of the `POST` respects the budget; a 404 from the catalog does not open the circuit.

## Constraints

- **Respect the priority order of the findings table**: first what impacts the user most, not what is easiest to implement.
- **Free tier**: nothing that requires a paid plan or an external service. If a library is added, it must be free to use and declared in the `pom.xml` with a pinned version.
- **Resilience is infrastructure**: `domain` and `application` do not import the resilience library or its annotations. The ports do not change their signatures because of the circuit placed in front of them.
- `HexagonalArchitectureTest` (ArchUnit) must stay green; if needed, add the rule that prevents the resilience library from leaking inward.
- **The application must keep starting and the tests must keep running without the dependencies running**, just as it starts today without Redis, without a broker and without the catalog.
- **An open circuit cannot be permanent**: recovery is automatic, with no restart or manual intervention.
- **Non-idempotent operations are not retried.** If one needs it, it goes with its idempotency key and you have to say which one it is.
- **The fallback does not lie silently**: every degraded response leaves a trace in a metric and in a log, and the log goes through the existing PII masking.
- Consistency with what was already decided: timeouts declared per provider, degradation instead of propagating the error, health indicators of optional dependencies turned off.
- The existing tests must keep passing; if any of them no longer makes sense under the new scheme, adapt it and justify the change.

## Output format

1. **Traceability table**: audit finding | implemented mitigation | affected files | test that verifies it.
2. **List of files to create or modify**, grouped by package, with the full content of each one (circuit decorators, failure classifier, configuration, properties, `pom.xml`, `application.yml`, metrics, tests).
3. **Final resilience table**: dependency | timeout | circuit threshold | retry policy | fallback | metric that exposes it.
4. **Final latency budget** per path, broken down, compared with the one from the audit.
5. **Findings not remediated in this step**, with the reason and what would be needed to revisit them.
6. **Verification commands**: how to start the environment, how to run the build and the tests, and how to reproduce by hand the circuit opening by stopping the `api-catalog` in `compose.yaml`, and its closing when you start it again.
