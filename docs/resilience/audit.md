# Resilience audit

> Output of step [17 — Resilience audit](../prompts/17-resilience-audit.md).
> Inputs: the [resilience design](design.md) and the code of this repository.
> Input to step [18 — Resilience implementation](../prompts/18-resilience-implementation.md).

This audit covers both things at once: the design from step 16 and the partial implementation
that is in the repository today. Each finding points to a file and a line, to a property
in `application.yml` or to a specific row of the design. What the design already decided and
documented as an accepted limit is in §5, separately, and does not count as a finding.

- §1 [Findings table](#1-findings-table)
- §2 [How to detect each one](#2-how-to-detect-each-one)
- §3 [Measured latency budget](#3-measured-latency-budget)
- §4 [Proposed mitigation](#4-proposed-mitigation)
- §5 [Accepted limitations](#5-accepted-limitations)
- §6 [Remediation order](#6-remediation-order)

**The contextual fact that shapes everything else:** there is no circuit breaker in the
code. `grep -rn resilience4j pom.xml src/` returns nothing and the real catalog chain
is `CachingAirportCatalog → CatalogAirportCatalog → RetryingCityCatalogClient →
RestCityCatalogClient` (`AdapterConfiguration.java:121-125`). Sections §§2-3 of the design are
entirely still to be done. That is not listed as a finding — it is the premise of the step — but the
findings that **survive** implementing the design exactly as written are listed: they are
the majority, and they are the ones that matter.

---

## 1. Findings table

| # | Finding | Category | Evidence | Impact | Severity |
|---|---|---|---|---|---|
| **1** | **The *stale-while-error* is the SLOW path, not the fast one.** `CachingAirportCatalog` calls the origin and only in the `catch` serves the old value. There is no "the origin is down" mark: every city, in every request, pays the full 3 attempts again before falling back to the *stale* value | fallback / latency | `CachingAirportCatalog.java:98-111`; `RetryingCityCatalogClient.java:95-119`; `AirportExistenceValidator.java:39-44` (loop **in series**) | With the catalog down and the cache populated, a `POST` **returns 201 after ~86 s** and fires 33 requests at the catalog. The fallback that existed to make the outage invisible is precisely what produces the worst request in the system, and it does so for the entire 2 h 30 m of the grace window | **Critical** |
| **2** | **The design's Redis circuit can never open because of failures.** `RedisCacheStore` catches every `RuntimeException` and returns `Optional.empty()` / no-op; the `CircuitBreakingCacheStore` that the design puts **on top** sees 100% of the calls as successful | circuit | `RedisCacheStore.java:51-83` (three `catch (RuntimeException)` that do not rethrow) vs design §5 "Redis" (order `MeteredCacheStore → CircuitBreakingCacheStore → RedisCacheStore`) and §4 row "Redis: any Lettuce `RuntimeException` → **Yes** it counts" | Redis hard down (connection refused) responds **fast**: neither a failure nor a slow call. The circuit stays `CLOSED` forever and the round trip keeps being paid on every operation. It would only open in the slow mode (>150 ms), which is the one that hurts least. The most expensive circuit to build is the least useful one | **Critical** |
| **3** | **With Redis down, the catalog *stale-while-error* disappears**: the grace window lives in the same `CacheStore` that went down | fallback | `CachingAirportCatalog.java:92` (`cache.get(key)`), `CacheConfiguration.java:63-70` + `:121-141` (`cityCatalogCacheStore` → `RedisCacheStore`). Design §7 does not analyze the correlated failure | Redis down + degraded catalog = `503` on **100%** of `POST` and `PUT` requests. The in-memory L1 the design adds (§7) starts **empty**, so it does not cover the first request for each city, which is the one that matters. The only defense of the request path depends on a dependency declared optional | **High** |
| **4** | **The fallback hides a permanent failure.** The *stale* `catch` is `RuntimeException`, so it also catches `AirportCatalogIntegrationException` (401, expired credential, body outside the contract) | fallback | `CachingAirportCatalog.java:104` (`catch (RuntimeException e)`), not `catch (AirportCatalogUnavailableException)`. Final output in `ReservationExceptionHandler.java:283-288` | An expired API key stays **invisible for up to 2 h 30 m**; afterwards it comes out as a generic `500 INTERNAL_ERROR`, with no code that names it and no metric. It is exactly the case no automatic mechanism solves, and the one that takes longest to be noticed. Design §8 wants to alert on it but does not fix the `catch` that hides it | **High** |
| **5** | **Negative *stale* values are served**: an old "does not exist" rejects a valid reservation with `400 UNKNOWN_AIRPORT`, which is not retryable | fallback | `CachingAirportCatalog.java:100,110` (same path for positives and negatives); `negative-cache-ttl: 5m` + `stale-while-error: 2h` (`application.yml:165,169`) → up to **2 h 05 m**; `ReservationExceptionHandler.java:152-155` | The user reads "fix the airport" on a correct itinerary, and there is nothing they can do. It is the most expensive error in the system: it lies about the cause and it is not retryable. Design §7 identifies it correctly; the code does not implement it | **High** |
| **6** | **`retry-ceiling: 6h` is dead configuration.** With `initial-backoff 5s`, `max-backoff 5m` and `max-attempts 10`, the ten attempts are used up in **10–20 min** of clock time, never in 6 h | retries / backoff | `application.yml:322,326,330,331`; `JdbcEventOutbox.java:342-375`. Sum of the nine backoffs with the 5 m ceiling: 5+10+20+40+80+160+300+300+300 = **1,215 s = 20 min 15 s** in the worst case, ~10 min 30 s on average | A broker outage longer than ~20 min sends the **whole** outbox to `FAILED` and the dead letter has to be drained by hand. The pair of numbers documents an intention ("six hours of retrying is a problem that already has an owner") that never happens | **High** |
| **7** | **The broker circuit *gate* does not save the outbox when the backlog is small.** The half-open probes spend real attempts, and always on the oldest messages | circuit / nesting | Design §5 "RabbitMQ" (batch of **1** in half-open, 2 probes, 60 s open) + `JdbcEventOutbox.java:95` (`ORDER BY sequence`) + `application.yml:322` (`max-attempts: 10`) | ~120 attempts spent per hour, spread across the pending messages. With a large backlog each message receives a fraction and survives; **with 5 pending messages — in the middle of the night — each one uses up its 10 attempts in less than an hour and dies anyway**. The circuit protects the noisy incident and punishes the quiet one, and it always picks the oldest ones: the `reservation.created` events, which are the ones that matter most | **High** |
| **8** | **A message returned because of a missing binding opens the broker circuit** and stops delivery of everything else | circuit | `RabbitEventPublisher.java:132-143`: the `nack` and the *return* throw **the same** `EventPublishException`. `EventPublisherPort` does not allow telling them apart, so `CircuitBreakingEventPublisher` cannot follow the design §4 rule ("returned message → does **Not** count") | A new routing key with no bound queue (e.g. a newly added `reservation.modified`) produces 100% failures for that type; if it is ≥ 60% of the batch, the circuit opens for 60 s and **stops events that were going out fine**. It is the failure mode the design itself says it wants to avoid, introduced by the circuit | **High** |
| **9** | **`markDispatched` / `markFailed` do not verify ownership of the claim, and the lease is shorter than the worst case of a tick** | retries | `JdbcEventOutbox.java:189-195` and `:225-230` (no `AND status='IN_FLIGHT'`, unlike `release` in `:244-248`). `batch-size: 50` × `confirm-timeout: 5s` = **250 s** per tick against a broker that accepts and does not confirm, vs `claim-lease: 2m` (`application.yml:316,293,335`) | Another instance — or the next tick — re-claims messages that are still in flight. The double publication is absorbed by the consumer's dedup, but a late `markFailed` **puts back in `PENDING` a message the other instance already dispatched** (indefinite resending) and `attempts` is counted twice, accelerating the dead letter of finding 6 | **High** |
| **10** | **No bulkhead and virtual threads: nothing limits the in-flight calls against `api-catalog`** | resources | `AdapterConfiguration.java:121-125` (chain without a bulkhead); `application.yml:42-46` (virtual threads on); `AirportExistenceValidator.java:39-44` | Virtual threads removed the natural *backpressure* of a bounded pool and **nothing replaced it**. 500 concurrent `POST`s against a slow catalog are up to 500 × 3 sockets against a provider with ~10 connections to MySQL: our timeout becomes their saturation, and our retry becomes their outage. Design §5 proposes 50 permits; today the limit is infinite | **High** |
| **11** | **There is no ceiling on the database side**: no `statement_timeout`, no `@Transactional(timeout)`, and `connection-timeout: 3000` | resources / latency | `application.yml:59-66` (no `data-source-properties`); `CreateReservationTransaction.java:80` and `ModifyReservationTransaction.java:55` (bare `@Transactional`); `grep -rn statement_timeout src/` → nothing | `connection-timeout` bounds the wait **for** a connection, not the use of the one already taken. A slow database holds all 20 connections with no cutoff and the whole API goes down, including the `GET`s that do not touch the slow table. The design proposes it; the code does not have it | **High** |
| **12** | **Time budget: the real worst case is ~90 s, not the 4 s target, and it exceeds the `graceful shutdown`** | latency | Calculation in §3 with `application.yml:193,194,207,208,213`; `ItineraryRequest.java:51` (**up to 10 segments → 11 distinct cities**, not 8) + `Itinerary.java:83-90,106-117`; `application.yml:3,41` (`shutdown: graceful`, 25 s) | The design calculates over 8 cities but the contract allows 11. A deploy during a catalog degradation **cuts the in-flight requests at 25 s**, and behind them there are transactions about to open. A typical proxy (ALB/nginx, 60 s) cuts before the server: the user sees a 504 while the reservation keeps being created | **High** |
| **13** | **There is no retry or *stale* metric at all: only `log.warn`** | observability | `RetryingCityCatalogClient.java:104,115` (two `log.warn`, no `Counter`); `CachingAirportCatalog.java:108` (one `log.warn`) | "Check the retry metric under load with the dependency down" is **impossible today**, and there is no way to know how many responses went out through the fallback or how old the data was. You can tell that the catalog is slow (`http.client.requests` is published, because the `RestClient` comes from the autoconfigured `Builder` in `AdapterConfiguration.java:157`), but not what our policy is doing about it | **High** |
| **14** | **The metrics cannot be scraped from outside**: there is no Prometheus registry and the management port is not published | observability | `pom.xml` without `micrometer-registry-prometheus`; `application.yml:395-405` (`management.server.port: 9090`, "not published externally") and `:416` (`include: health,info,metrics,outbox,messaging-dlq`, without `prometheus`) | The answer to "can you tell, without logging into the server, whether a circuit is open and for how long?" is **no**. `/actuator/metrics` returns one meter at a time in JSON: it is useful for looking, not for alerting. The threshold alerts that design §8 justifies have nowhere to come from | **High** |
| **15** | **The consumer backoff is fixed and has no jitter** | backoff | `application.yml:305` (`retry-delay: 30s`); `MessagingConfiguration.java:200-203` (`.ttl(retryDelay)` on the waiting queue); `ReservationEventListener.java:140-148` | All the messages that failed together come back **together**, exactly 30 s later, against a target that is still down. Five synchronized rounds in 150 s and then the DLQ: a consumer outage longer than 2 min 30 s empties the queue into the dead letter in bulk. Design §3 takes it as good ("the ones we already have") without reviewing it | **Medium-High** |
| **16** | **The consumer waiting queue has no bound, unlike the main one** | resources | `MessagingConfiguration.java:200-203` (`reservationEventsRetryQueue()`: only `.ttl()` and `.deadLetterExchange()`) vs `:185-192` (`reservationEventsQueue()` with `maxLength(100000)` + `rejectPublish`) | With the target down, the waiting queue grows without limit in the broker. The RabbitMQ disk alarm ends up stopping **the relay publications**, which is the path that did have protection: the missing bound on an internal queue turns into the whole broker going down | **Medium** |
| **17** | **`RabbitTemplate` accumulates unconfirmed `CorrelationData`** | resources | `RabbitEventPublisher.java:89,117-130`: when `confirm-timeout` expires it throws and abandons the `CorrelationData`, which stays in the template's *pending confirms* map. `MessagingConfiguration.java` does not configure `setConfirmTimeout` or schedule `checkForMissingConfirms` | With the broker accepting connections and not confirming, the pending entries grow by one object per message for the whole outage. It is the point where a slow dependency consumes unbounded memory, and it is not in the design inventory | **Medium** |
| **18** | **`COUNT_BASED` window with no expiry: under low traffic the circuit decides with data from hours ago** | circuit | Design §2 "Thresholds": all three circuits are `COUNT_BASED` | The design's rationale (with a time window, at 4 AM two failures would be 100%) is correct, but the inverse effect is not covered: a 50-call window can span several hours of the night. Failures from an incident **already resolved** keep the circuit on the edge, and old successes prevent it from opening during a new one. The right mix is counting calls **and** expiring the window | **Medium** |
| **19** | **The 20-call minimum of the catalog circuit takes a while to be reached right at the start of the outage** | circuit | Design §2 (min. 20, window 50) + §5.1 (the cache goes **outside** the circuit) + `application.yml:162` (`cache-ttl: 30m`) | With a warm cache, the first minutes of an outage produce very few real calls: the fresh entries keep being served without touching the circuit. The circuit only collects 20 votes when the entries start to expire, and until then each unlucky user pays the full worst case. It is not a threshold error: the circuit **does not protect the common case**, and the design presents it as if it did | **Medium** |
| **20** | **The `Idempotency-Key` protects the write but not the load: the user's retry duplicates the catalog calls** | nesting | `CreateReservationService.java:66-71` (the catalog is queried **before** the transaction, on purpose); `ReservationController.java:306` (mandatory `Idempotency-Key`) | A client that gives up at 30 s and retries fires another 33 requests against an already degraded catalog; the previous request is still running. The key prevents the double reservation — good — but not the amplification, and `writes: 20/min` per instance (`application.yml:277`) does not contain it | **Medium** |
| **21** | **The retry javadoc states a 6.5 s worst case that does not include the connect timeout: the real one is 7.8 s** | latency | `RetryingCityCatalogClient.java:52-56` vs `application.yml:193,194,207,208,213` | Every calculation derived from that number falls 17% short, and it is the number that was being quoted. Design §1 already points it out; the code still says 6.5 | **Low** |
| **22** | **The design bills as Redis a rate limit that is in memory** | latency | Design §6, row "Rate limit (Redis) 200 ms" vs `RateLimitFilter.java:74` (`ConcurrentHashMap`, no call to Redis) | The Redis budget of the `POST` is overestimated by 200 ms, and the other way around: the real cost of the rate limit — a quota per instance, N times the nominal one with N instances — is not deducted from any budget | **Low** |

---

## 2. How to detect each one

All tests run with `compose.yaml` + `mvn verify`. The ones that need to simulate an
outage stop a container (`docker compose stop <service>`) or start a JDK
`com.sun.net.httpserver.HttpServer` as a fake catalog — which is the only thing that
can simulate "accepts the connection and does not answer", something `MockRestServiceServer` cannot
do —. Testcontainers (PostgreSQL and RabbitMQ), Awaitility and `support/MutableClock` are already
in the project.

| # | Concrete test | If it is fine | If it is wrong |
|---|---|---|---|
| **1** | New IT `CatalogStaleLatencyIT`: a JDK `HttpServer` that accepts and never answers, pointed to by `reservations.airport-catalog.base-url`. Warm the cache with a healthy `POST`, switch the server to hung mode, send a `POST` with **10 segments** and measure the wall-clock time | `< 4 s` and `201` with `X-Degraded: airport-catalog`, and the `HttpServer` request counter shows **0 or 1** calls | **~86 s** and `201` with no mark at all; the `HttpServer` counter shows **33** calls. This is the current state |
| **2** | IT `RedisCircuitIT`: `docker compose stop redis`, 200 cache operations, and compare two Micrometer series: `resilience4j.circuitbreaker.calls{name=redis,kind=failed}` against `reservations.cache.errors` | `calls{kind=failed} ≥ cache.errors` and `circuitbreaker.state{name=redis} == open` before call 60 | `cache.errors ≈ 200` and `calls{kind=failed} == 0`, state `closed`. The inequality between the two series **is** the test and does not depend on the implementation |
| **3** | IT `CorrelatedOutageIT`: `docker compose stop redis && docker compose stop api-catalog`, two consecutive `POST`s with the same itinerary | The second `POST` responds `201` from the in-memory L1 | Both respond `503 AIRPORT_CATALOG_UNAVAILABLE`: the *stale* value does not exist because it lived in Redis |
| **4** | Extend `CachingAirportCatalogTest`: cache a positive, make the delegate throw `AirportCatalogIntegrationException` and assert the result | The exception propagates (→ `500` with its own code) and `reservations.catalog.errors{kind=integration}` is incremented | It returns the cached value: the expired credential stays hidden for 2 h 30 m |
| **5** | Extend `CachingAirportCatalogTest` with `support/MutableClock`: cache a **negative**, advance 10 min (past the 5 m `negative-cache-ttl`), the delegate throws `AirportCatalogUnavailableException` | The exception propagates → `503` + `Retry-After`, retryable and honest | It returns `false` → `400 UNKNOWN_AIRPORT` on an airport that exists |
| **6** | Extend `JdbcEventOutboxIT` with `MutableClock`: mark a message as failed in a loop, advancing the clock to the `next_attempt_at` of each round, until it ends up `FAILED`; measure the **simulated age** at which it dies | The age at death is `≈ retry-ceiling` (6 h) | It dies at an age of **10–20 min**: `max-attempts` always wins and `retry-ceiling` plays no part |
| **7** | IT `OutboxCircuitBudgetIT`: 5 pending messages, broker down (`docker compose stop rabbitmq`), circuit active, run 1 h of simulated scheduler clock | All 5 are still `PENDING` at the end of the hour | All 5 end up `FAILED`: counting `attempts` per message at the end is the assertion |
| **8** | IT on `MessagingFlowIT`: delete the binding of a routing key (`rabbitmqadmin`/`RabbitAdmin`), publish a mixed batch of events with and without a binding | The events with a binding keep being dispatched; only the orphans fail | The circuit opens and `outbox.pending` grows for the healthy types too |
| **9** | IT `OutboxClaimRaceIT`: two `JdbcEventOutbox` instances against the same Testcontainers PostgreSQL. A claims, advance the `MutableClock` past `claim-lease`, B claims the same row, B calls `markDispatched`, and only then A calls `markFailed` | The row stays `DISPATCHED` with `attempts = 1` | The row goes back to `PENDING` with `attempts = 2`: a message already delivered is resent and is two attempts closer to the dead letter |
| **10** | IT `CatalogBulkheadIT`: 200 concurrent `POST`s against the hung `HttpServer`, which keeps an `AtomicInteger` of simultaneously open exchanges | The observed maximum is `≤ 50` | The maximum is around 200: nothing bounds the in-flight calls |
| **11** | Deterministic and with no outage: get a connection from the `DataSource` and run `SHOW statement_timeout`; and an ArchUnit rule that requires `@Transactional(timeout=...)` on `..service.*Transaction` | It returns `2s` and the rule passes | It returns `0` (no limit) and the rule fails. Complement with an outage: `docker compose pause postgres` in the middle of a `POST` and assert that it responds in `< 3 s` |
| **12** | The same IT as finding 1, with the time assertion set to the declared budget, plus a test that asserts that the calculated worst case (`cities × attempts × (connect+read) + backoffs`) fits within `spring.lifecycle.timeout-per-shutdown-phase` | The worst case `< 25 s` | The worst case `≈ 90 s`: a deploy cuts in-flight reservations |
| **13** | Assertion on the context `MeterRegistry`: `reservations.catalog.retries` and `reservations.catalog.stale_served` exist with their tags | The meters exist and are incremented in the IT of finding 1 | `registry.find(...).counter() == null`. It fails today in one line |
| **14** | `GET http://localhost:9090/actuator/prometheus` from an IT | `200` with the `resilience4j_circuitbreaker_state` series | `404`: there is no Prometheus registry. Second assertion: that the state series exists with the three tags `catalog`, `redis`, `broker` |
| **15** | Extend `ConsumerResilienceIT`: 20 messages that all fail, record the redelivery instants and calculate the spread | Standard deviation `> 0`, with the retries spread out | All 20 come back within the same ~100 ms window, 30 s later: a synchronized herd |
| **16** | Assertion on the declared queue arguments: `rabbitAdmin.getQueueProperties(RETRY_QUEUE)` contains `x-max-length` and an overflow policy | Both present | Absent: the waiting queue grows without bound |
| **17** | IT with the broker in "accepts and does not confirm" mode (`rabbitmqctl suspend_listeners`): publish 200 messages and read `rabbitTemplate.getUnconfirmed(0).size()` | It stays bounded | It grows monotonically up to 200: a memory leak proportional to the outage duration |
| **18** | Unit test of the `CircuitBreaker` built with a test clock: 25 failures at T, 25 successes spread over 3 h, and assert the state and the window contents | The window expired and the failures from 3 h ago no longer weigh | The 50 votes are still in the window: the circuit decides based on an incident that ended hours ago |
| **19** | IT: warm cache with 20 cities, take the catalog down, count **how many user requests** are needed until the circuit opens | The circuit opens within the first 3-5 requests | Dozens of requests are needed, or the circuit does not open until the 30 m `cache-ttl` starts to expire |
| **20** | IT: two concurrent `POST`s with the **same** `Idempotency-Key` against the hung `HttpServer`, counting the requests to the catalog | A single reservation created **and** a single set of calls to the catalog (the second one stops early because of the key) | A single reservation created but **66** calls to the catalog: the key protects the database, not the provider |
| **21-22** | A property test that calculates the worst case from `AirportCatalogProperties` and compares it with the documented constant; and an assertion that `RateLimitFilter` does not depend on `StringRedisTemplate` | The numbers in the javadoc and in the design match those in `application.yml` | They diverge by 1.3 s and by 200 ms respectively |

---

## 3. Measured latency budget

Calculated with the **real** values from `application.yml`, not with those of the design or with the
defaults of any library.

### Cost per city (worst case)

| Component | Value | Source |
|---|---|---|
| `connect-timeout` | 500 ms | `application.yml:193` |
| `read-timeout` | 2,000 ms | `application.yml:194` |
| Cost of one attempt | **2,500 ms** | the sum of both: a connection established late and a read that times out |
| Attempts | **3** | `application.yml:207` |
| Backoff after attempt 1 | 50–100 ms | `RetryingCityCatalogClient.java:159-167`, jitter over the upper half of 100 ms |
| Backoff after attempt 2 | 100–200 ms | same, over 200 ms (500 ms ceiling, `application.yml:213`) |
| **Total per city** | **7,800 ms** | `3 × 2,500 + 100 + 200`. The javadoc says 6.5 s because it leaves out the connect timeout (finding 21) |

### How many cities

`Itinerary.airports()` returns a **`Set`** (`Itinerary.java:83-90`) and the segments have to
be chained (`Itinerary.java:106-117`), so a round trip with a layover is **3 distinct
codes**, not 8: the number in the design and in the README overestimates the typical case. But the
contract allows **10 segments** (`ItineraryRequest.java:51`), and 10 chained segments are
**11 distinct cities**: the real worst case is larger than the one the design budgeted.

### `POST /v1/reservations` — worst case, populated cache and hung catalog

It is the worst case **and** the one that returns `201`: the fallback path is the slow one.

| Step | Ceiling | Where it comes from |
|---|---|---|
| Correlation filter + JWT | ~0 ms | JWKS key cached by Nimbus |
| Rate limit | **~0 ms** | `RateLimitFilter.java:74`: in memory, not Redis (finding 22) |
| 11 × city `cache.get` | 2,200 ms | `spring.data.redis.timeout: 200ms`, **one read per city**, in series |
| **11 × city resolution against the origin** | **85,800 ms** | 11 × 7,800 ms, in series (`AirportExistenceValidator.java:39-44`) |
| 11 × `cache.put` | 0 ms | it does not run: the origin failed |
| Get a connection from the pool | 3,000 ms | `hikari.connection-timeout: 3000` |
| Transaction (6+ statements) | **no ceiling** | there is no `statement_timeout` or `@Transactional(timeout)` (finding 11) |
| `versionCache.remember` | 200 ms | `ReservationController.java:441` |
| **Boundable total** | **≈ 91 s** | plus the database time, which has no bound |

**Real requests generated by one user `POST`:** **33** to `api-catalog` (11 cities ×
3 attempts), **~23** Redis operations (11 `get` + 11 `put` + 1 version `put`) and **10+**
SQL statements. If the user retries — and at 90 s they do — all of them are duplicated
(finding 20): the `Idempotency-Key` only prevents the second reservation.

**Variant that fails fast:** if the first city does **not** have an entry in the cache, the
exception propagates on the first `exists` and the request responds `503` at **8 s** with 3 requests
to the catalog. In other words: the request that fails costs 8 s and the one that succeeds costs 91 s. The
order is exactly the opposite of what is desirable.

### `PUT /v1/reservations/{id}` — worst case

| Step | Ceiling | Note |
|---|---|---|
| JWT + rate limit | ~0 ms | |
| `findById` outside the transaction + access check and `If-Match` | 3,000 ms + no ceiling | pool connection; stops early on an old `If-Match` (`409` without touching the catalog) |
| Itinerary validation | **88,000 ms** | same as the `POST`: `ModifyReservationService.java:85` |
| Write transaction | 3,000 ms + no ceiling | |
| **Boundable total** | **≈ 94 s** | **33** requests to the catalog, ~23 to Redis, ~12 SQL statements |

### `GET /v1/reservations/{id}` and `GET /v1/reservations`

They do not touch the catalog. The worst case is a slow Redis plus the database.

| Step | Ceiling | Note |
|---|---|---|
| `versionCache.find` (detail) or total cache (list) | 200 ms | `ReservationController.java:435` / `CachingReservationSearchQuery` |
| Pool connection | 3,000 ms | |
| Query(ies) | **no ceiling** | `open-in-view: false`, 1 query with `@EntityGraph` for the detail, 3 for the list |
| `versionCache.remember` | 200 ms | |
| **Boundable total** | **≈ 3.4 s** | **1-2** Redis operations and **1-3** SQL statements per user request. No amplification |

### Against what the client is willing to wait

There is no frontend HTTP client in the repository, so the comparison is made against
the three references that **are** written down:

| Reference | Value | Comparison |
|---|---|---|
| Target stated by design §6 | `POST` ≤ **4 s**, `PUT` ≤ **4.5 s** | Exceeded **23×** and **21×** |
| The screen described in `application.yml:271-273` ("refreshes every 5 s") | ~5 s of implicit tolerance | An interface with that cadence gives up long before 91 s |
| Usual infrastructure cutoffs (ALB idle 60 s, nginx `proxy_read_timeout` 60 s) | **60 s** | The proxy cuts **before** the server. The user sees a `504` while the server keeps going and **creates the reservation anyway**, because the transaction comes after the catalog |
| `spring.lifecycle.timeout-per-shutdown-phase` | **25 s** (`application.yml:41`) | A deploy during a degradation cuts the in-flight requests: the `graceful shutdown` is 3.6× shorter than the request it should let finish |

---

## 4. Proposed mitigation

One or two lines each. No code: that is step 18.

| # | Mitigation |
|---|---|
| **1** | Make the fallback stop paying for the round trip: remember the "origin down" state (which is what a circuit breaker does out of the box) and serve the *stale* value **without** calling. And resolve the cities in parallel on virtual threads with a single `deadline` for the itinerary, as `BudgetedCityCatalogFanout` proposes in design §5 |
| **2** | Make `RedisCacheStore` **rethrow** and let the circuit decorator, which is the one that needs to see the failure, decide the degradation to the origin. Today the fallback policy and the error classification live in the same class, and that is what blinds the circuit |
| **3** | The in-memory L1 for the `city:` prefix has to be a **permanent write**, not only an emergency one: if it is always populated, it is warm when Redis goes down. And the *stale-while-error* should check it before giving up |
| **4** | Narrow the *stale* `catch` to `AirportCatalogUnavailableException`, and give `AirportCatalogIntegrationException` its own error code and a metric: it is the failure that needs a person, not a fallback |
| **5** | Split the grace window by sign: positives keep it, negatives expire with their TTL. An expired negative with the origin down is answered with `503` + `Retry-After`, never `400` |
| **6** | Pick one of the two cutoffs and make the other one consistent: either `max-attempts` goes up to ~40 so that `retry-ceiling: 6h` is the one in charge, or the ceiling goes down to the 20 min that reality describes today. What is dangerous is that they say different things |
| **7** | Make the half-open probe not spend an attempt: claim the probe message with an unconditional `release` at the end, or probe with a `NOOP` against the broker instead of a real message. And make the probe not always take the oldest one |
| **8** | Split the *return* and the `nack` into two different exceptions in the port, so the circuit can apply the rule that design §4 already wrote. A topology error of ours cannot stop the delivery of everything else |
| **9** | Add `AND status='IN_FLIGHT'` (and ideally a claim token) to `markDispatched` and `markFailed`, as `release` already has. And derive `claim-lease` from `batch-size × confirm-timeout` instead of having it as a standalone constant |
| **10** | A bulkhead of ~50 permits with zero wait in front of the catalog client, which is the explicit replacement for the *backpressure* that virtual threads removed |
| **11** | `statement_timeout` in the driver — not only `jakarta.persistence.query.timeout`, which does not cover the `flush` or the `commit` — plus `@Transactional(timeout)` on the `*Transaction` classes, and `connection-timeout` at 1 s |
| **12** | A hard itinerary budget, and calculate the number against **11** cities and not 8. That the resulting worst case is shorter than the `graceful shutdown` is the assertion that keeps it honest |
| **13** | A retry counter with an outcome tag and a `stale_served` counter with tags for the reason and the age of the data. Without those two series there is no way to audit the policy |
| **14** | Add `micrometer-registry-prometheus` and expose `prometheus` on the management port, which is still not published externally: what is opened is the *scrape*, not the surface |
| **15** | Increasing consumer backoff with several waiting queues with different TTLs (30 s / 2 m / 10 m), which is how exponential backoff is done with queue TTLs, plus jitter in the distribution |
| **16** | A bound and an overflow policy on the waiting queue, with the same criterion as the main one: `reject-publish` so that the overflow is visible and not silent |
| **17** | Configure the `RabbitTemplate` `confirm-timeout` (not only the `get` with a timeout on the future) or schedule `checkForMissingConfirms`, so that abandoned pending entries are cleaned up |
| **18** | Combine the count with an expiry: `COUNT_BASED` plus discarding calls older than N minutes, or simply `TIME_BASED` with a high minimum number of calls |
| **19** | Accept that the circuit does not cover the first minutes and compensate for it by lowering the minimum number of calls, or — better — by making the "origin down" mark from mitigation 1 the one that cuts, with the circuit as a backup |
| **20** | Resolve the `Idempotency-Key` **before** validating the itinerary: if the reservation already exists, there is nothing to validate. It turns the user's retry into a database query |
| **21-22** | Fix the two documented numbers and, better, generate them: a test that derives the worst case from the properties and fails when the documentation gets out of date |

---

## 5. Accepted limitations

These are not findings: they are decided, documented, and the reason holds.

| Limitation | Where it is documented | Why it is not a finding |
|---|---|---|
| `redis` and `rabbit` health indicators turned off | `application.yml:421-434` | Both degrade without affecting the response to the client. Marking itself `DOWN` would take the instance out of rotation for something the user does not perceive. The `db` one, which does matter, stays on |
| There is no time budget for the full request | `RetryingCityCatalogClient.java:68-70`, `README.md:664`, design §6 | The absence is noted as the next improvement. What this audit adds is not the absence but **the number** (finding 12): 91 s, 33 requests, against a 25 s `graceful shutdown` |
| A `200` with an empty body is read as "does not exist" | `RestCityCatalogClient.java:52-75` + `RestCityCatalogClientLiveTest` | A conscious decision about a provider that breaks its contract, with a test against the real service that warns the day it starts returning `404` |
| No circuit breaker for PostgreSQL | Design §2 | It fails the "there is something better to do" condition: without a database there is no reservation. A circuit would trade failing slowly for failing fast, which is what `connection-timeout` already provides |
| No circuit breaker for the IdP / JWKS | Design §2 | Accepting an unvalidated token is not degrading, it is a hole. The right mechanism (Nimbus key cache) already exists |
| `LoggingEventPublisher` and `UnavailableDeadLetterQueue` | Design §7, `application.yml:280-284` | They are the "start without a broker" path, which is something other than hot degradation and is still a requirement |
| `503` when **nothing** is cached | Design §3 | Deliberate and correct: a retryable `503` is better than a `400 UNKNOWN_AIRPORT` that lies about the cause |
| Per-instance, in-memory rate limit | `application.yml:264-268` | Documented: rate limiting belongs in the gateway; this is the last line. (That the design bills it as Redis is a finding, number 22 — the mechanism is not) |
| *At-least-once* delivery with duplicates | Design §3, `ProcessReservationEventService.java:84-97` | The duplicate is by design and it **does** have an idempotency key: `claim(messageId)` runs first and in the same transaction as the effect |
| The catalog is queried outside the transaction | `CreateReservationService.java:33-41`, `HexagonalArchitectureTest` (`noTransactionalClassReachesTheAirportCatalog`) | It is the resilience defense that already works and is backed by a test. That is why the slow catalog does **not** exhaust the Hikari pool, which was question 6 |

---

## 6. Remediation order

**Criterion:** first, what lies to the user right now or rejects a valid operation;
then, what loses a notification that never comes back; then, what amplifies the outage
outward; then, what prevents finding out; last, what is cosmetic. Within each group,
first what unblocks the next one. **Ease of fixing does not factor into the order**:
finding 5 is fixed in four lines and goes in the first group because it rejects the
reservation of a user who did everything right; finding 14 is half a day of work and goes fourth because
nobody misses a trip because of a missing metric.

| Order | Findings | Why here |
|---|---|---|
| **1. What lies to the user right now** | **5**, **4**, **1** | Finding 5 rejects valid reservations with a non-retryable error. Finding 4 hides an expired credential for 2 h 30 m. Finding 1 turns the fallback into a 91 s request. All three are on the `POST` path and all three are visible from outside. Also, finding 1 is the one that justifies the catalog circuit, so it unblocks the rest of the design |
| **2. What leaves the system without defenses** | **3**, **2** | Finding 3 makes a Redis outage wipe out the only fallback on the request path. Finding 2 makes the design's Redis circuit dead on arrival. They go together because both are solved by moving the boundary between `RedisCacheStore` and its decorator |
| **3. What loses notifications that never come back** | **6**, **9**, **7**, **8** | A message in `FAILED` never arrives unless someone drains it by hand. Finding 6 is the trigger: a 20 min outage empties the outbox into the dead letter. Finding 9 accelerates it by counting attempts twice. Findings 7 and 8 are the two ways in which the proposed circuit makes this worse instead of fixing it, so they have to be solved **before** implementing it |
| **4. What amplifies the outage outward** | **10**, **11**, **12**, **20** | They turn a third party's degradation into an outage of ours, or ours into a third party's. Findings 11 and 12 are configuration with a test that backs them; findings 10 and 20 change structure |
| **5. What prevents finding out** | **13**, **14** | They go after the fixes and not before: a metric for a mechanism that does not exist yet measures nothing. They go before what is left because they are the condition for knowing whether the above worked in production |
| **6. Adjustments to the policy already written** | **15**, **16**, **17**, **18**, **19** | They improve the behavior under long outages but none of them breaks a user operation. Findings 18 and 19 only make sense once the circuits exist |
| **7. Divergent documentation** | **21**, **22** | They do not change a single response, but every wrong number is a wrong future calculation. They are closed with the test that generates them, not by editing the text |
