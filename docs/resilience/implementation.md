# Resilience implementation

> Output of step [18 — Resilience implementation](../prompts/18-resilience-implementation.md).
> Inputs: the [design](design.md) (step 16) and the [audit](audit.md) (step 17).

The work order is the one from §6 of the audit — first what lies to the user,
then what loses notifications, then what amplifies the outage outward,
then what prevents finding out — and not the order of ease of fixing.

- §1 [Traceability finding → mitigation → test](#1-traceability)
- §2 [Files by package](#2-files-by-package)
- §3 [Final resilience per dependency](#3-final-resilience-per-dependency)
- §4 [Final latency budget](#4-final-latency-budget)
- §5 [What is not remediated in this step](#5-what-is-not-remediated-in-this-step)
- §6 [Verification commands](#6-verification-commands)

---

## 1. Traceability

| # | Finding | Mitigation implemented | Files | Test that verifies it |
|---|---|---|---|---|
| **5** | Negative *stale* values are served: an old "does not exist" rejects a valid reservation with a non-retryable `400` | The grace window is **only for positives**. Negatives are stored with TTL = `negative-cache-ttl` and **no** window, so an expired negative structurally does not exist in the cache; with the origin down the result is `503` + `Retry-After` | `CachingAirportCatalog` | `CachingAirportCatalogTest#neverServesAStaleNegative` |
| **4** | The *stale* `catch (RuntimeException)` hides a permanent failure (expired credential) for up to 2 h 30 m | The fallback only applies to what the resolver marked `UNAVAILABLE`. `AirportCatalogIntegrationException` is counted (`reservations.catalog.errors{kind=integration}`) and **propagates**; it comes out with its own code `AIRPORT_CATALOG_ERROR` | `CatalogCityResolver`, `CachingAirportCatalog`, `ApiErrorCode`, `ReservationExceptionHandler` | `CachingAirportCatalogTest#doesNotHideAPermanentFailure`, `CircuitBreakingCityCatalogClientTest#aPermanentFailureNeverOpensTheCircuit` |
| **1** | The *stale-while-error* is the **slow** path: every city, in every request, pays the full attempts before falling back to the old value (≈86 s per `POST`) | Two cutoffs: the **circuit** (the call costs microseconds) and the `originAvailable` probe in the cache, which with the circuit open does not even go down the chain. Plus the **parallel fan-out with a budget** | `CircuitBreakingCityCatalogClient`, `Circuit`, `CachingAirportCatalog`, `BudgetedCityCatalogFanout`, `AdapterConfiguration` | `CatalogResilienceIT#aHungCatalogWithAWarmCacheStaysInsideTheBudget`, `CachingAirportCatalogTest#doesNotCallTheOriginWhenItIsKnownToBeDown` |
| **3** | With Redis down, the *stale-while-error* disappears: the grace window lives in the `CacheStore` that went down | In-memory L1 for the `catalog:city:` prefix, **always written** (not only in an emergency) so that it is warm when needed | `CircuitBreakingCacheStore`, `CacheConfiguration` | `CircuitBreakingCacheStoreTest#theCityFallbackIsWrittenThrough` |
| **2** | The Redis circuit can never open: `RedisCacheStore` caught every `RuntimeException` | `RedisCacheStore` **rethrows**; the degradation to the origin is decided by the decorator, which is the one that needs to see the failure to count it | `RedisCacheStore`, `CircuitBreakingCacheStore` | `CircuitBreakingCacheStoreTest#aHardRedisOutageOpensTheCircuit`, `RedisCacheStoreTest#rethrowsOnReadFailure` |
| **6** | `retry-ceiling: 6h` is dead configuration: `max-attempts: 10` runs out in 20 min | `max-attempts` goes up to **80**, so the time ceiling is once again the cutoff in charge. The application **warns at startup** if the two diverge again | `OutboxProperties`, `AdapterConfiguration`, `application.yml` | `OutboxRetryBudgetTest#theAttemptBudgetCoversTheTimeCeiling` |
| **9** | `markDispatched`/`markFailed` do not verify ownership of the claim; the lease is shorter than the worst case of a tick | `AND status = 'IN_FLIGHT'` in both, plus the status check before counting the attempt. The lease is **derived** from `batch-size × confirm-timeout` | `JdbcEventOutbox`, `OutboxProperties`, `AdapterConfiguration` | `JdbcEventOutboxIT$ClaimOwnership` (4 tests) |
| **7** | The half-open probe spends real attempts, and always on the oldest messages | `dispatchProbe()`: claims **one at random** (`ORDER BY random()`) and, if it fails, **releases** it without counting the attempt | `EventOutboxPort`, `JdbcEventOutbox`, `OutboxDispatcherService`, `OutboxDispatchScheduler` | `OutboxDispatcherServiceTest#aFailedProbeReleasesTheMessage`, `JdbcEventOutboxIT#theProbeSpreadsTheRisk` |
| **8** | A message returned because of a missing binding would open the broker circuit and stop what was going out fine | `EventRoutingException` separated from the `nack`, and the check order inverted (the *return* before the ack). The classifier marks it `PERMANENT`: it does not count | `EventRoutingException`, `RabbitEventPublisher`, `Failures` | `FailuresTest#aReturnedMessageNeverOpensTheCircuit` |
| **10** | No bulkhead and virtual threads: nothing limits the in-flight calls against `api-catalog` | A bulkhead of 50 permits with **zero wait**, between the circuit and the retry | `BulkheadCityCatalogClient`, `ResilienceConfiguration` | `BulkheadCityCatalogClientTest` (3 tests) |
| **11** | There is no ceiling on the database side: no `statement_timeout`, no `@Transactional(timeout)`, `connection-timeout: 3000` | `statement_timeout=2000` in the **driver**, `@Transactional(timeout)` on every transactional method, `connection-timeout: 1000`, and `503 DATABASE_UNAVAILABLE` + `Retry-After: 1` instead of `500` | `application.yml`, the six transactional services, `ReservationExceptionHandler`, `ApiErrorCode` | `DatabaseCeilingsIT` (2 tests), `HexagonalArchitectureTest#transactionalMethodsDeclareATimeout` |
| **12** | Real worst case ≈ 90 s (eleven cities, not eight), above the 25 s `graceful shutdown` | A hard itinerary budget (1.6 s) with fan-out on virtual threads, calculated over **eleven** cities | `BudgetedCityCatalogFanout`, `CatalogDeadline`, `AirportCatalogProperties` | `BudgetedCityCatalogFanoutTest`, `LatencyBudgetTest#theWorstCaseFitsInsideTheGracefulShutdown` |
| **20** | The `Idempotency-Key` protects the write but not the load: the user's retry duplicates the catalog calls | The key is resolved **before** validating the itinerary, in a read-only transaction with a 1 s ceiling | `ReservationIdempotencyLookup`, `CreateReservationService` | `IdempotentWriteProtectionTest` (4 tests) |
| **13** | There is no retry or *stale* metric: only `log.warn` | `reservations.catalog.retries{result}`, `reservations.degraded.responses{dependency,reason}`, `reservations.degraded.stale.age`, `reservations.degraded.exhausted`, `reservations.catalog.errors{kind}`, `reservations.catalog.budget_exhausted`, `reservations.outbox.dispatch.skipped|probes`, plus the **`X-Degraded`** header | `DegradationRecorder`, `Degradation`, `DegradationHeaderFilter`, `RetryingCityCatalogClient`, `CatalogCityResolver`, `BudgetedCityCatalogFanout` | `CachingAirportCatalogTest#everyDegradedResponseLeavesATrace`, `RetryingCityCatalogClientTest#publishesRetryMetrics`, `CatalogResilienceIT` |
| **14** | The metrics cannot be scraped from outside | `micrometer-registry-prometheus` + `prometheus` in `management.endpoints.web.exposure.include`, on the management port that **is still not published** | `pom.xml`, `application.yml`, `ResilienceConfiguration` (resilience4j binders) | `ResilienceObservabilityIT` (4 tests) |
| **15** | The consumer backoff is fixed and has no jitter | Exponential backoff with jitter, written as a **per-message** expiration; the queue TTL becomes the ceiling (`max-retry-delay: 10m`) | `ReservationEventListener`, `MessagingConfiguration`, `MessagingProperties` | `ReservationEventListenerBackoffTest` (5 tests) |
| **16** | The consumer waiting queue has no bound | `x-max-length` + `reject-publish`, with the same criterion as the main one | `MessagingConfiguration`, `MessagingProperties` | `ConsumerResilienceIT#theRetryQueueIsBounded` |
| **17** | `RabbitTemplate` accumulates unconfirmed `CorrelationData` | When the confirm expires, the abandoned pending entries are swept (`getUnconfirmed`), on the same path that produces them | `RabbitEventPublisher` | — (see §5) |
| **18** | `COUNT_BASED` window with no expiry: under low traffic the circuit decides with data from hours ago | The whole window is discarded if `window-max-age` went by without calls, and **only** with the circuit closed | `Circuit`, `CircuitBreakerProperties` | `CircuitTest#theWindowExpires`, `#anOpenCircuitIsNeverReset` |
| **19** | The 20-call minimum takes a while to be reached with a warm cache: the circuit does not cover the first minutes | Accepted, and compensated by the two pieces that do cover that gap: the **budget** bounds the worst case to 1.6 s even if the circuit has not opened, and the `originAvailable` probe makes sure that as soon as it opens no city pays for the round trip again | `BudgetedCityCatalogFanout`, `CachingAirportCatalog` | `BudgetedCityCatalogFanoutTest#anItineraryAgainstAHungCatalogRespectsTheBudget` |
| **21** | The retry javadoc states a 6.5 s worst case; the real one was 7.8 s | The worst case is **derived** from the properties (`attemptCost()`, `worstCasePerCity()`, `Retry#worstCaseBackoff()`) instead of being written down | `AirportCatalogProperties`, `RetryingCityCatalogClient` | `LatencyBudgetTest#theWorstCasePerCityIsDerived`, `RetryingCityCatalogClientTest#worstCaseBackoffIsDerivedAndNotWritten` |
| **22** | The design bills as Redis a rate limit that is in memory | Fixed in the budget, with a structural test that enforces it | `LatencyBudgetTest` | `LatencyBudgetTest#theRateLimitDoesNotCostARedisRoundTrip` |

---

## 2. Files by package

### `pom.xml`
`resilience4j-circuitbreaker`, `-bulkhead` and `-micrometer` **2.2.0** (Apache 2.0, pinned version);
`micrometer-registry-prometheus` (version from the BOM). `resilience4j-spring-boot3` is
**not** added: it brings AOP and the annotations this design does not want to be able to
show up in an application service.

### `application` (new)
| File | What it is |
|---|---|
| `exception/AirportCatalogThrottledException` | The `429`: it counts for the circuit, it is not retried |
| `exception/EventPublisherUnavailableException` | "It was not attempted": the attempt is not spent |
| `exception/EventRoutingException` | Returned message: our topology, not broker health |
| `service/ReservationIdempotencyLookup` | Resolves the key before validating the itinerary |

### `application` (modified)
`port/out/AirportCatalogPort` (bulk signature), `port/out/EventOutboxPort` (`pollProbe`),
`port/in/DispatchPendingNotificationsUseCase` (`dispatchProbe`),
`service/AirportExistenceValidator`, `service/CreateReservationService`,
`service/OutboxDispatcherService`, and `@Transactional(timeout)` on the six transactional
services.

### `infrastructure/resilience` (new package)
| File | What it is |
|---|---|
| `FailureKind`, `FailureClassification` | The two axes: what counts and what is retried |
| `Failures` | **The only place** where a failure is classified, per dependency |
| `Circuit` | Wrapper: a window that expires + transition logging + disabling through configuration |
| `Degradation` | The request's degradation mark, which the edge turns into `X-Degraded` |
| `DegradationRecorder` | Metric + log + mark, together, so that none of them can be forgotten |

### `infrastructure/adapter/out/airport`
New: `CityResolution`, `CityResolver`, `BudgetedCityCatalogFanout`,
`catalog/CatalogDeadline`, `catalog/CircuitBreakingCityCatalogClient`,
`catalog/BulkheadCityCatalogClient`, `catalog/CatalogCityResolver`.
Modified: `CachingAirportCatalog`, `StaticAirportCatalog`,
`catalog/RetryingCityCatalogClient`, `catalog/RestCityCatalogClient`.
Removed: `catalog/CatalogAirportCatalog` (replaced by `CatalogCityResolver`, which
resolves by set and translates the library's rejection).

### `infrastructure/cache`
New: `CircuitBreakingCacheStore`. Modified: `CacheStore` (`getAll`),
`RedisCacheStore` (rethrows, `MGET`).

### `infrastructure/adapter/out/messaging`
New: `CircuitBreakingEventPublisher`. Modified: `RabbitEventPublisher`.

### `infrastructure/adapter/out/outbox`
Modified: `JdbcEventOutbox`, `MeteredEventOutbox`.

### `infrastructure/adapter/in`
New: `rest/DegradationHeaderFilter`. Modified: `rest/ReservationExceptionHandler`,
`rest/dto/ApiErrorCode`, `scheduling/OutboxDispatchScheduler`,
`messaging/ReservationEventListener`.

### `infrastructure/config`
New: `ResilienceConfiguration`, `CircuitBreakerProperties`.
Modified: `AdapterConfiguration` (the explicit chain), `CacheConfiguration`,
`MessagingConfiguration`, `AirportCatalogProperties`, `CacheProperties`,
`MessagingProperties`, `OutboxProperties`, `security/SecurityConfiguration`.

### `src/test`
New: `CatalogResilienceIT`, `ResilienceObservabilityIT`, `DatabaseCeilingsIT`,
`resilience/FailuresTest`, `resilience/CircuitTest`,
`adapter/out/airport/BudgetedCityCatalogFanoutTest`,
`adapter/out/airport/catalog/CircuitBreakingCityCatalogClientTest`,
`adapter/out/airport/catalog/BulkheadCityCatalogClientTest`,
`cache/CircuitBreakingCacheStoreTest`, `config/LatencyBudgetTest`,
`config/OutboxRetryBudgetTest`, `adapter/in/messaging/ReservationEventListenerBackoffTest`,
`application/service/IdempotentWriteProtectionTest`.
New ArchUnit rules: `resilienceStaysInInfrastructure`,
`transactionalMethodsDeclareATimeout`, `onlyIdempotentReadsAreRetried`.

---

## 3. Final resilience per dependency

| Dependency | Timeout | Circuit | Retries | Fallback | Metric |
|---|---|---|---|---|---|
| **api-catalog** | connect 300 ms + read 700 ms = **1 s per attempt**; itinerary budget **1.6 s**; bulkhead of 50 with no wait | Window 50, min. 20, 50% failures or 60% > 900 ms → opens for **5 s**, half-open 4, automatic transition, window expires after 10 min. 404, integration errors and exhausted budget do **not** count | **2 attempts**, backoff 100 → 200 ms with jitter over the upper half, budget-aware. It does **not** retry 429, integration errors or a full bulkhead | **Positive** *stale* within 2 h + `X-Degraded`; negative *stale* **never**; with nothing stored, `503` + `Retry-After: 5` | `resilience4j_circuitbreaker_{state,calls}{name=catalog}`, `reservations.catalog.retries{result}`, `reservations.catalog.errors{kind}`, `reservations.catalog.budget_exhausted`, `reservations.degraded.responses{dependency=airport-catalog,reason}` |
| **PostgreSQL** | `connection-timeout` **1 s**, `statement_timeout` **2 s** in the driver, `@Transactional(timeout=1)` on writes and `2` on reads | **None**, on purpose: there is nothing better to do without a database | **None**. The only repetition allowed is the client's, with the same `Idempotency-Key` | **There is none.** `503 DATABASE_UNAVAILABLE` + `Retry-After: 1`; the `db` health indicator stays on | `hikaricp.*`, `reservations.degraded.exhausted` |
| **Redis** | `timeout`/`connect-timeout` 200 ms | Window 100, min. 30, 50% or 60% > 150 ms → opens for **10 s**, half-open 5, window expires after 10 min | **None**: the "retry" of a cache is the origin | `catalog:city:` prefix → in-memory L1 (10,000 entries, permanent write). The rest → **miss** | `resilience4j_circuitbreaker_*{name=redis}`, `reservations.cache.{gets,puts,errors}` (measured **outside** the circuit) |
| **RabbitMQ** | connect 2 s + confirm 5 s | Window 20, min. **5**, 60% or 60% > 2 s → opens for **60 s**, half-open 2, window expires after 30 min. A returned message does **not** count | **None in process**: the outbox is the retry (5 s → 5 m, 80 attempts, 6 h ceiling) | The message stays in the outbox **without spending an attempt**. `OPEN` → the tick does not fire; `HALF_OPEN` → a random probe that does not spend an attempt either | `resilience4j_circuitbreaker_*{name=broker}`, `reservations.outbox.{pending,lag,dead}`, `reservations.outbox.dispatch.{skipped,probes}` |
| **Notifications** (consumer) | — | **None** (we do not call it: there is a queue in between) | Per-message TTL, exponential with jitter 30 s → 10 m, 5 rounds, then DLQ. Idempotent by `messageId` | The DLQ, which can be drained with `POST /actuator/messaging-dlq/replay` | `reservations.messaging.{consumed,dead-lettered}`, `reservations.messaging.dlq.depth` |
| **IdP / JWKS** | Nimbus's own | **None**: accepting an unvalidated token is not degrading | Nimbus's own | **There is none, and there must not be one** | `http.client.requests` |

---

## 4. Final latency budget

Every row comes from a configured ceiling; the calculation is generated by `LatencyBudgetTest`
and it fails the day someone changes a timeout without redoing the math.

### `POST /v1/reservations`, worst case (eleven cities, hung catalog, populated cache)

| Step | Audit | Now | Where it comes from |
|---|---|---|---|
| Correlation + JWT | ~0 ms | ~0 ms | cached JWKS key |
| Rate limit | ~0 ms | ~0 ms | in memory, not Redis (finding 22) |
| City cache read | 2,200 ms (eleven, in series) | **200 ms** | a single `MGET` |
| **Itinerary validation** | **85,800 ms** | **1,600 ms** | hard budget + fan-out on virtual threads |
| Cache write | 0 ms | 200 ms | grouped |
| Pool connection | 3,000 ms | **1,000 ms** | `hikari.connection-timeout` |
| Transaction | **no ceiling** | **1,000 ms** | `@Transactional(timeout = 1)` + `statement_timeout` |
| Serialization | 200 ms | 100 ms | |
| **Total** | **≈ 91 s** | **≈ 4.1 s** | **22× less** |
| Requests to the catalog | 33 | **≤ 11**, and **0** with the circuit open | |

With the catalog circuit **open**, the same request costs **≈ 1.5 s**: the whole
validation is resolved against the stored value without touching the network.

### `PUT /v1/reservations/{id}`, worst case

| Step | Audit | Now |
|---|---|---|
| JWT + rate limit | ~0 ms | ~0 ms |
| Version cache | 200 ms | 200 ms |
| `findById` outside the transaction | 3,000 ms + no ceiling | 1,000 ms + 2,000 ms |
| Itinerary validation | 88,000 ms | **1,600 ms** |
| Cache write | — | 200 ms |
| Write transaction | 3,000 ms + no ceiling | 1,000 ms + 1,000 ms |
| Serialization | 200 ms | 100 ms |
| **Total** | **≈ 94 s** | **≈ 7.1 s** |

### Against the audit references

| Reference | Value | Before | Now |
|---|---|---|---|
| Design §6 target | `POST` ≤ 4 s | 23× above | **4.1 s**: 100 ms above (see §5) |
| Design §6 target | `PUT` ≤ 4.5 s | 21× above | **7.1 s**: still above (see §5) |
| `graceful shutdown` | 25 s | 3.6× shorter than the request | the request fits with room to spare |
| Typical proxy cutoff | 60 s | the proxy cut first | not anymore |

---

## 5. What is not remediated in this step

| # | What is left | Why | What it would take |
|---|---|---|---|
| **12 (partial)** | The `POST` ends at **4.1 s** against the **4 s** target, and the `PUT` at **7.1 s** against **4.5 s** | The 100 ms of the `POST` are the cache write, which the design lists as the third available trim ("if the budget is exhausted, the `put` is done without waiting") and which is still done inline. The 2.6 s of the `PUT` are the previous read: the design calculation did not bill getting the connection **twice**, nor the ceiling of the `findById` query | Asynchronous cache write (`put` without waiting) and reusing the connection between the previous read and the transaction, or lowering `statement_timeout` for the read with `@EntityGraph`. Both ceilings are declared as constants in `LatencyBudgetTest`, so lowering them means changing a number and seeing what fails |
| **15 (partial)** | The consumer backoff grows and has jitter, but it still runs on **a single** waiting queue | With a single queue there is head-of-line blocking: a message with a long expiration in front delays the ones behind it. It is bounded — the jitter is drawn over the last quarter, so the maximum delay is 25% of the step — but not eliminated. The alternative that eliminates it (three queues with different TTLs) requires changing `RETRY_EXCHANGE` from *fanout* to *direct*, which is a topology migration on a broker with messages in flight | Declare `notifications.reservation-events.retry.{fast,medium,slow}`, switch the exchange to *direct* and coordinate the deployment with the consumer. It is an infrastructure change, not a code change |
| **17** | Abandoned confirms are swept **when a confirm expires**, not periodically | The sweep happens exactly when there is something to sweep and it does not add another scheduler. The gap is the case "the broker stopped confirming and also stopped receiving traffic": there is no new expiration to trigger the sweep and the pending entries stay until the next publication | A scheduled task that calls `checkForMissingConfirms` every N minutes. It was not added because the relay publishes every 5 s: for the gap to matter, the outbox has to be empty — and then there are no pending entries |
| **18 (partial)** | The window expires due to inactivity, not due to the age of each call | Resilience4j does not support a hybrid window (counting calls **and** discarding old ones one by one). What was implemented discards the whole window when `window-max-age` went by without any call, which covers the case the audit describes — the middle of the night — but not the case of low and constant traffic | A custom `CircuitBreaker` implementation, or migrating to `TIME_BASED` with a high minimum number of calls, which is the trade-off design §2 rightly rejected |
| **19 (partial)** | The circuit still does not cover the first minutes of an outage with a warm cache | It is structural: the cache goes **outside** the circuit on purpose, so a hit does not produce a vote. Lowering the minimum number of calls would trade the problem for false positives | It is already compensated by the budget — which bounds the worst case to 1.6 s even when the circuit is closed — and by the `originAvailable` probe. If more were needed, the next step is a circuit that also counts the *hits* that were served *stale* |

---

## 6. Verification commands

### Start the environment

```bash
docker compose up -d
```

It starts PostgreSQL 17, Redis 7, RabbitMQ 4 and `api-catalog`. The application starts anyway
without any of them: without Redis the cache is in memory, without a broker the events pile up
in the outbox, and without the catalog the master data comes from the stub.

```bash
./mvnw spring-boot:run
```

### Build and tests

```bash
./mvnw -o test
```

555 unit tests, no Docker.

```bash
./mvnw verify
```

It adds 136 integration tests with Testcontainers (PostgreSQL and RabbitMQ) plus the in-process
fake catalog.

### See the state of the circuits

```bash
curl -s localhost:9090/actuator/prometheus | grep resilience4j_circuitbreaker_state
```

### Reproduce the circuit opening by hand

Stop the catalog:

```bash
docker compose stop api-catalog
```

Fire a few reservations (with a development token) and watch it open:

```bash
curl -s localhost:9090/actuator/prometheus | grep 'resilience4j_circuitbreaker_state{.*name="catalog"'
```

The series with `state="open"` goes to `1.0` within the first requests. From then on,
the `2xx` responses carry `X-Degraded: airport-catalog` as long as there is a stored value, and
`503` + `Retry-After: 5` when there is not. The saved calls can be seen in:

```bash
curl -s localhost:9090/actuator/prometheus | grep 'circuitbreaker_calls.*kind="not_permitted"'
```

And start it again:

```bash
docker compose start api-catalog
```

After 5 s the circuit moves to `half_open` on its own — with no restart and no traffic
needed — and with 4 good calls it goes back to `closed`. The transition is logged as
`[circuit] catalog: OPEN -> HALF_OPEN`.
