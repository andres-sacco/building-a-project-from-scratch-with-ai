# 16 — Resilience design: circuit breaker, fallback and retry policy

**Stage:** Architectural decision

**Expected output:** Table per dependency with the circuit breaker threshold, the retry policy and the fallback

---

## Role

Act as a site reliability engineer (SRE) designing the resilience of the calls to external dependencies.

## Context

The flight reservation system is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in, port/out, service, query, outbox, audit, notification, exception
└── infrastructure  # adapter/in/rest, adapter/in/messaging, adapter/in/scheduling, adapter/in/ops,
                    # adapter/out/persistence, adapter/out/airport, adapter/out/messaging,
                    # adapter/out/outbox, adapter/out/inbox, adapter/out/audit,
                    # cache, config, jdbc, logging, security
```

The REST API (`/v1/reservations`) is authenticated with JWT, uses optimistic locking with `ETag`/`If-Match`, and is consumed by several frontends with many concurrent users. The `compose.yaml` starts PostgreSQL 17, Redis 7, RabbitMQ 4 and the `api-catalog` with its MySQL.

**The dependencies this system calls out to, and what each one has today:**

| Dependency | Where it lives | What protection it has today |
|---|---|---|
| City catalog (`api-catalog`, REST) | `infrastructure/adapter/out/airport/catalog` | `connect-timeout: 500ms`, `read-timeout: 2s`, retries **only** on `GET /city/{code}` (`RetryingCityCatalogClient`: 3 attempts, exponential backoff from 100 ms to 500 ms with jitter) and a 2 h *stale-while-error* in `CachingAirportCatalog` |
| PostgreSQL (JPA + Flyway) | `infrastructure/adapter/out/persistence` | Hikari pool of 20 connections, `connection-timeout: 3000` |
| Redis (distributed cache) | `infrastructure/cache` | `timeout: 200ms`, `connect-timeout: 200ms`, fallback to `InMemoryCacheStore` if it is turned off, degradation to the origin on error |
| RabbitMQ (event publishing) | `infrastructure/adapter/out/messaging` | Durable outbox in PostgreSQL, `confirm-timeout: 5s`, retries with backoff from 5 s to 5 m, `max-attempts: 10`, `retry-ceiling: 6h`, its own dead letter |
| Notification system (consumer) | outside this service | Retries through the TTL of the wait queue (`retry-delay: 30s`, `max-retry-rounds: 5`) and a DLQ |

**What is already decided and is not up for discussion here:**

- **Timeouts are declared per provider**, not globally: the one the catalog tolerates does not have to be the one for the next service that gets integrated.
- **Only idempotent operations are retried.** The catalog `GET` is; creating a reservation is not —it is idempotent only thanks to the `Idempotency-Key`— and the `PUT` depends on a version that a blind retry would overwrite.
- A **dependency that is down degrades the service instead of taking it down**: the Redis and RabbitMQ health indicators are turned off on purpose so the instance is not taken out of rotation because of a component it does not need in order to respond.
- Startup does not depend on anyone: the application starts without Redis, without a broker and without the catalog.

**What does not exist today, and is the starting point of this design:**

- **There is no circuit breaker at all.** Not on the catalog, not on the broker, not on the database. `resilience4j` is not in the `pom.xml`. When the catalog goes down, every new request pays the full path again —up to 6.5 s per city, and a round trip with a layover queries 8 cities in series— before falling back to *stale-while-error*.
- **There is no time budget for the whole request**: each city has its own ceiling, the whole itinerary does not. It is noted as debt in the javadoc of `RetryingCityCatalogClient`.
- **There is no resource isolation** (bulkhead): the calls to the catalog, the database queries and the outbox dispatch share the same process and the same connection pool.

The three failure modes this design has to cover are:

1. **Random errors**: a small percentage of requests fails with no clear pattern —an occasional network timeout—.
2. **Long wait times**: the dependency responds, but so slowly that it saturates threads and connections while you wait for it.
3. **Total outages**: the service stops responding and every new call also hangs.

## Task

Design the resilience of each critical dependency by combining the three patterns: **Circuit Breaker**, **Retries** and **Fallback Method**.

1. **Inventory the dependencies** and, for each one, say which of the three failure modes it is vulnerable to and what the concrete damage to the user is when it happens.
2. **Circuit Breaker**: decide which dependencies need one and which do not, and justify it. For those that do, define the measurement window, the opening threshold (percentage of failures and/or slow calls over a minimum number of calls), how long it stays open, how many trial calls the half-open state allows, and which exceptions count as failures. A 404 from the catalog —"that city does not exist"— is **not** a circuit failure.
3. **Retries**: for each dependency, say whether it is retried, on which operations exactly, how many attempts, with which backoff and with which jitter. Justify which kind of failure is retried (transient) and which is not (permanent), and how they are told apart in the code.
4. **Fallback**: define the alternative response of each dependency when the circuit is open or the attempts are exhausted. Say explicitly what the user sees, how stale the data can be, and in which cases there is **no** possible fallback and the request has to fail.
5. **How the three combine**: set the order of the decorators —cache, circuit breaker, retry, HTTP client— and justify why that one. A retry inside the circuit and one outside it do not count the same.
6. **Request time budget**: define the worst-case latency ceiling of a `POST /v1/reservations` and verify that the combination of timeouts, retries and backoff respects it. If it does not, say what gets cut.
7. **Interaction with what is already built**: what happens to the catalog's `stale-while-error`, to the cache's in-memory fallback and to the outbox when the circuit is added. What is kept, what is replaced and what becomes redundant.

## Constraints

- **Define the three numbers of each dependency**: circuit opening threshold, retry backoff and fallback behavior. A design without concrete values is not a design.
- **Each value is justified by the observed behavior of the dependency**, not by the library default. Say where the number comes from.
- **Resilience is infrastructure**: `domain` and `application` cannot import annotations or classes from the resilience library. `HexagonalArchitectureTest` (ArchUnit) must stay green.
- **Free tier**: nothing that requires a paid plan or an external service to run the project locally.
- **Non-idempotent operations are not retried.** If the design proposes retrying a write, it has to say which idempotency key protects it.
- **The fallback must not lie silently**: if it returns stale data, say how the system finds out (metric, log, header) that it is degraded.
- **An open circuit cannot be permanent**: there must be an automatic recovery path, with no manual intervention.
- Consistency with what was already decided: timeouts per provider, degradation instead of propagating the error, and startup without dependencies running.

## Output format

1. **Table per dependency**: dependency | failure mode it is vulnerable to | circuit breaker threshold (window, failure %, minimum calls, open time, calls in half-open) | retry policy (operations, attempts, backoff, jitter) | fallback | what the user sees when it kicks in.
2. **Failure classification table**: exception or response code | does it count for the circuit? | is it retried? | why.
3. **Order of the decorators** per dependency, with the diagram of how they wrap each other and the justification of the order.
4. **Latency budget** of the `POST` and the `PUT` in the worst case, broken down by call.
5. **What changes in the current code**: pieces that are kept, replaced or added, by package.
