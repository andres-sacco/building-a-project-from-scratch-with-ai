# 10 — Implementing the cache on the bottlenecks found

**Stage:** Implementation

**Expected output:** Cache implemented at the prioritized points, with its invalidation strategy and tests

---

## Role

Act as a Java/Spring Boot backend developer focused on performance, implementing the cache on the bottlenecks that came out of a previous analysis.

## Context

There is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, exception — no Spring, no JPA, no HTTP
├── application     # port/in (use cases + commands), port/out, service, query, outbox, exception
└── infrastructure  # adapter/in/rest, adapter/in/scheduling,
                    # adapter/out/persistence, adapter/out/airport,
                    # adapter/out/notification, adapter/out/outbox, config
```

The system exposes `GET /v1/reservations/{id}`, `GET /v1/reservations`, `POST /v1/reservations`, `PUT /v1/reservations/{id}` and `DELETE /v1/reservations/{id}`, consumed by multiple different frontends with many concurrent users. Persistence is PostgreSQL with Flyway, reservations use **optimistic locking**, and the controller already exposes the version as an `ETag` and requires `If-Match` on modifications: a stale read leads to a `409` when modifying.

**There is already a caching precedent in the repository**: `CachingAirportCatalog` decorates `AirportCatalogPort` with a `ConcurrentHashMap` with a configurable TTL (`reservations.airport-catalog.cache-ttl`, 30m by default), also caches negative responses, and is wired in `AdapterConfiguration#airportCatalogPort`. A decorator was chosen —and not `@Cacheable`— so that the decision is explicit in the dependency graph, can be tested without starting Spring, and can be replaced by a distributed cache without touching the origin adapter. Today that cache is **local to the process**: with more than one instance, each one has its own.

The input of this prompt is the **prioritized list of bottlenecks from the previous step** (endpoint or dependency | reason for the choice). That document says *what* is worth caching and why; this step takes it to the code.

## Task

1. Take the prioritized list and turn it into an implementation plan: for each point, what exactly is cached, with which key, with which TTL, where the code lives and what priority it has.
2. Implement the cache at the prioritized points, following the pattern already in place: decorators over the outbound ports in `infrastructure`, wired in `config`, without the use case knowing that a cache exists.
3. Define and implement the **invalidation strategy** for each entry: which write operation invalidates which key, and what happens to the paginated lists when a single reservation changes. Make explicit what is actively invalidated and what is left to expire by TTL.
4. Solve the interaction with **optimistic locking**: a read served from the cache must not cause a client to send a stale `If-Match` and get an avoidable `409`. Decide and justify whether the cached read takes part in the modification flow or whether that flow always goes to the origin.
5. Take advantage of the `ETag` that is already emitted: support `If-None-Match` on reads to answer `304 Not Modified` and save payload, and define the `Cache-Control` headers of each endpoint according to how sensitive the returned data is.
6. Make the cache **observable**: hits, misses, size and evictions exposed through Actuator/Micrometer, so you can verify that it actually helps and detect when it stops helping.
7. Write the tests: a hit does not go to the origin, the TTL expires, invalidation actually removes the key, a write does not leave stale data being served, and nothing sensitive ends up in the cache.

## Constraints

- Respect the priority order of the input list: first what saves the most traffic or latency, not what is easiest to implement.
- **Free tier of a managed Redis provider, with limited memory**: the cache has to fit. Limit what goes in, with an estimated size per entry and an eviction policy; justify each TTL instead of choosing it out of habit.
- **Do not cache sensitive** passenger or payment **data**, in any layer: not in Redis, not in process memory, and not in `Cache-Control` headers that let a proxy or the browser store the response. The application **does not have a security layer yet** —there is no authentication or authorization—, so any entry cached today is readable by anyone who can reach the endpoint: that is the reason for the constraint, not a formality.
- The cache is an infrastructure detail: **the domain and the application do not import Redis or Spring Cache**. The ports do not change their signatures because a cache was added behind them.
- `HexagonalArchitectureTest` (ArchUnit) must stay green; if needed, add the rule that prevents the cache from leaking inward.
- **The application must keep starting and the tests must keep running without Redis available**, just as it starts today without the external catalog: the distributed cache is enabled by configuration and there is an in-memory fallback.
- A cache that is down **must not take down the service**: a failure reading from or writing to Redis degrades to going to the origin; it does not propagate the error to the client.
- Do not break the OpenAPI contract already agreed on: if `304` or new headers appear, they must be reflected in the generated document.
- Consistency with the decisions already made: the catalog client does not define timeouts or retry, and non-idempotent operations are not retried.
- The existing tests must keep passing; if any of them no longer makes sense under the new scheme, adapt it and justify the change.

## Output format

1. **Traceability table**: bottleneck | what is cached | key | TTL | invalidation | affected files | priority.
2. **List of files to create or modify**, grouped by package, with the full content of each one (decorators, configuration, properties, controller changes, tests, ADR).
3. **Points of the list that are not cached in this step**, with the reason (memory, data sensitivity, low expected hit rate) and what would be needed to revisit them.
4. **Verification commands** for the build and the tests.
