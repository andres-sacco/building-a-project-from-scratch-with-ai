# Resilience design

> Output of step [16 — Resilience design](../prompts/16-resilience-design.md).
> Input to step [17 — Resilience audit](../prompts/17-resilience-audit.md).

This design is based on the code of this repository, not on the original requirements: the costs per
call come from reading `AdapterConfiguration`, `application.yml`, the decorators in
`adapter/out/airport` and the outbox relay.

- §1 [Dependency inventory](#1-dependency-inventory)
- §2 [Where a circuit breaker goes and where it does not](#2-where-a-circuit-breaker-goes-and-where-it-does-not)
- §3 [Master table per dependency](#3-master-table-per-dependency)
- §4 [Failure classification](#4-failure-classification)
- §5 [Decorator order](#5-decorator-order)
- §6 [Request time budget](#6-request-time-budget)
- §7 [Interaction with what is already built](#7-interaction-with-what-is-already-built)
- §8 [How the system finds out it is degraded](#8-how-the-system-finds-out-it-is-degraded)
- §9 [What changes in the code](#9-what-changes-in-the-code)
- §10 [Where each number comes from](#10-where-each-number-comes-from)

---

## 1. Dependency inventory

The three failure modes are the ones in the original requirements: **(A)** random errors, **(B)** slow
responses that hold resources, **(C)** total outage with hanging calls.

| Dependency | Is it on the request path? | Mode it is vulnerable to | Concrete damage to the user today |
|---|---|---|---|
| **api-catalog** (REST, `GET /city/{code}`) | **Yes**: `POST` and `PUT` validate every airport in the itinerary | **A, B and C** | It is the only synchronous network dependency. Worst case per city today: `connect 500 ms + read 2 s` per attempt × 3 attempts + 2 backoffs ≈ **7.8 s** (the `RetryingCityCatalogClient` javadoc says 6.5 s because it does not count the connect timeout). A round trip with a layover is 8 cities **in series**: ~62 s of request before falling back to the *stale* value. The user stares at a hung form and retries, multiplying the load |
| **PostgreSQL** (JPA + Flyway) | **Yes**: every write and every read | **B and C** (A is absorbed by the pool) | No fallback is possible: it is the system of record. A slow database holds the 20 pool connections and `connection-timeout: 3000` makes 600 queued requests wait 3 s each before failing. The whole API returns errors, including the `GET`s that do not even touch the slow table |
| **Redis** (distributed cache) | **Yes**, but it is optional by design | **B and C** | With Redis dead, every `get`/`put` pays `timeout: 200 ms`. A `POST` makes up to 8 city `get`s + 8 `put`s plus the rate limit: **up to 3.4 s of pure waiting** for a component whose contribution is saving time. On top of that, the cold cache turns the Redis outage into a stampede against the catalog |
| **RabbitMQ** (publishing from the relay) | **No**: the outbox decouples it | **B and C** | The user does not wait. The damage is to the **message retry budget**: with the broker down, every relay tick claims 50 messages, each one pays `connection-timeout 2 s` + `confirm-timeout 5 s` and **spends one of its 10 attempts**. Ten ticks and perfectly recoverable messages end up in `FAILED`. The notification never arrives and has to be drained by hand |
| **Notifications system** (external consumer) | **No** | **A, B and C**, but cushioned by the queue | Nothing immediate: the messages pile up in its queue. Once the 5 TTL rounds are used up, they go to the DLQ and the user does not receive the email for their reservation — which does exist and is correct — |
| **IdP / JWKS** (`jwk-set-uri`) | **Yes**, on every authenticated request | **B and C** | It was not on the original requirements's list and it shows up when reading `JwtDecoderFactory`: if the JWKS does not respond and the key is not cached, **all** requests return 401/500. Nimbus already caches the keys; it is recorded as an inventoried dependency, with no circuit (§2) |

Two facts from the code shape everything that follows:

- **The calls to the catalog are outside the transaction on purpose**, and there is an
  ArchUnit test (`noTransactionalClassReachesTheAirportCatalog`) that enforces it. Without it, the
  catalog slowness would mean Hikari pool exhaustion. That test is the first
  resilience defense that already exists, and it is not touched.
- **Virtual threads are on**: the system does *not* run out of threads while waiting. What
  runs out is the connection pool (20) and the client's patience. That is why failure
  mode B is mitigated with time budgets and bulkheads, not with pool sizes.

---

## 2. Where a circuit breaker goes and where it does not

A circuit breaker is useful when three conditions hold at the same time: **(1)** calling the
failed dependency is expensive, **(2)** there is something better to do than wait, and **(3)** the
dependency can recover on its own. If any of them is missing, the circuit adds a new failure
mode without buying anything.

| Dependency | Circuit? | Rationale |
|---|---|---|
| **api-catalog** | **Yes** | All three hold. A call costs up to 7.8 s per city, there is something better (the last known value in the cache) and a catalog outage resolves itself. It is the textbook case |
| **Redis** | **Yes** | It costs 200 ms per operation, there is something better and obvious (going to the origin, which is what happens anyway on a miss) and a Redis failover lasts seconds. The circuit turns 3.4 s of useless waiting per request into ~0 |
| **RabbitMQ** | **Yes**, but in the relay, not on the request path | It costs 7 s per message and there is something better: **not spending the attempt**. Here the circuit does not protect latency — nobody is waiting — but the outbox retry budget, which is what separates "the email arrived late" from "the email has to be resent by hand" |
| **PostgreSQL** | **No** | It fails condition (2): there is nothing better to do. Without a database there is no reservation to create or read, so an open circuit only trades *failing slowly* for *failing fast* — and `connection-timeout` already provides that, which is a load shedder by another name. It would also trigger falsely: a slow query on one table would open the circuit for operations that were healthy, and with the relay's `SELECT ... FOR UPDATE SKIP LOCKED` competing for the same pool, a contention spike would be read as a database outage. A total database outage **does** have to take the instance out of rotation, and that is what the `db` health indicator is for, which — unlike the `redis` and `rabbit` ones — stays **on** |
| **Notifications system** | **No** | It fails condition (1): this service does not call it. Between us and the consumer there is a queue, which is a buffer with its own retry policy. A circuit needs a caller to make fail fast, and here the caller is a queue that does not mind waiting |
| **IdP / JWKS** | **No** | It fails condition (2): without keys a token cannot be validated, and accepting the request without validating it is not a degradation, it is a hole. The right mechanism is already in place: Nimbus caches the JWKS and refreshes it; what is called for is raising that cache to 15 m and alerting on massive `401`s, not opening a circuit that would produce a storm of 401s |

### Thresholds

All circuits are **`COUNT_BASED`** and not `TIME_BASED`. Reason: traffic is irregular
— frontend peaks during the day, almost nothing at night — and with a time window the threshold
means different things depending on the hour: at 4 AM two failures would be 100% of the window.
Counting calls, the threshold always means the same thing.

All of them have **`automaticTransitionFromOpenToHalfOpen: true`**. That is the
"an open circuit cannot be permanent" constraint: without it, the transition to half-open depends
on a call arriving, and a circuit that opened just when traffic dropped would
stay open until the next request. With the automatic transition, recovery needs
neither traffic nor intervention.

| Parameter | `catalog` | `redis` | `broker` |
|---|---|---|---|
| Window type | `COUNT_BASED` | `COUNT_BASED` | `COUNT_BASED` |
| Window size | 50 calls | 100 calls | 20 calls |
| Minimum calls | 20 | 30 | 5 |
| Failure threshold | 50% | 50% | 60% |
| Slow call threshold | 60% above **900 ms** | 60% above **150 ms** | 60% above **2 s** |
| Time open | **5 s** | **10 s** | **60 s** |
| Calls in half-open | 4 | 5 | 2 |
| Automatic transition to half-open | yes | yes | yes |
| Unit counted | one **city resolution** (not one HTTP attempt) | one `get`/`put`/`evict` operation | one publication with its confirm |

The rationale for each number is in §10.

---

## 3. Master table per dependency

| Dependency | Failure mode | Circuit breaker | Retries | Fallback | What the user sees |
|---|---|---|---|---|---|
| **api-catalog** | A, B, C | Window of 50 calls, min. 20, **50%** failures or **60%** of calls > 900 ms → opens for **5 s**, half-open with **4** calls, automatic transition. `AirportCatalogUnavailableException` and the timeout count; 404, empty 200 and `AirportCatalogIntegrationException` do **not** count | Only `GET /city/{code}` (idempotent read). **2 attempts** (1 retry, down from 3), initial backoff 100 ms, ceiling 200 ms, jitter drawn over the upper half. **It does not retry 429** or any permanent failure. It only retries if the remaining itinerary budget is enough for another full attempt (1.1 s) | Tiered: **1)** fresh entry in the cache → it is served; **2)** expired entry but within the grace window **and positive** → the *stale* value is served (up to 2 h 30 m old) with a header, a metric and a WARN; **3)** **negative** *stale* entry → it is **not** served (§7); **4)** nothing stored → there is no fallback: `503 AIRPORT_CATALOG_UNAVAILABLE` + `Retry-After: 5` | Cases 1 and 2: their reservation is created normally, with `X-Degraded: airport-catalog` in the response when the data is old. Cases 3 and 4: `503` with `Retry-After`, which is retryable and honest — never a `400 UNKNOWN_AIRPORT` on an airport that does exist |
| **PostgreSQL** | B, C | **None**, on purpose (§2). Instead: pool of 20, `connection-timeout` **1 s** (down from 3 s), 2 s `statement_timeout` in the driver, `@Transactional(timeout = 2)` on the `*Transaction` classes, `db` health indicator on | **None in the application.** Retrying a write without a key that protects it duplicates reservations; and the `POST` is idempotent only through the `Idempotency-Key`, which belongs to the client. The only repetition allowed is the one the client makes with the same `Idempotency-Key`, and `CreateReservationTransaction` resolves it by looking up that key before inserting | **There is none.** It is the only case in the design where the request has to fail | `503` (`500` today: see §9) when the pool does not provide a connection within 1 s, with `Retry-After: 1`. If the database is completely down, the health indicator takes the instance out of rotation and the load balancer sends the traffic to another one |
| **Redis** | B, C | Window of 100 calls, min. 30, **50%** failures or **60%** of calls > 150 ms → opens for **10 s**, half-open with **5**, automatic transition. Any Lettuce `RuntimeException` counts, including the timeout | **None.** Retrying a cache means paying 200 ms again for data that, if missing, is fetched from the origin anyway. The "retry" of a cache is the origin | Circuit open or error: `get` returns empty, `put` and `evict` are no-ops, and the flow goes to the origin. **Exception**: keys with the `city:` prefix fall back to a bounded `InMemoryCacheStore` (10,000 entries, same TTL), because they are the only data invalidated only by TTL and they are the ones that protect the expensive dependency. The `reservation:version:*` keys **never** fall back to memory: they are actively invalidated on every write and a per-instance copy would produce different `ETag`s depending on which instance serves the request | Nothing visible, except latency: paginated `GET`s recompute the total and cities are revalidated against the catalog. Without the circuit, they would see up to 3.4 s extra per request |
| **RabbitMQ** | B, C | Window of 20, min. **5**, **60%** failures or **60%** of confirms > 2 s → opens for **60 s**, half-open with **2**, automatic transition. `AmqpException`, confirm timeout and negative confirm count; a message returned because of a missing binding does **not** count (it is a topology error, not a broker error) | **None in process.** The outbox *is* the retry: durable, with backoff from 5 s to 5 m, `max-attempts: 10` and `retry-ceiling: 6h`. A retry inside the publisher would duplicate that policy and hold the relay thread | The message stays in the outbox **without spending an attempt**: with the circuit open the scheduler skips the whole tick (it does not even query the database) and, if the circuit opens in the middle of a batch, the dispatcher releases the remaining messages without marking them as failed. In half-open the tick dispatches a batch of **1** message, which is the test call | Nothing at the moment: the reservation is created, confirmed and cancelled just the same. The notification arrives late — as late as the outage lasts — instead of never arriving |
| **Notifications** (consumer) | A, B, C | **None** (§2) | The ones that already exist: waiting queue TTL, `retry-delay: 30s`, `max-retry-rounds: 5`, then DLQ. The consumer is idempotent by `messageId` (`JdbcProcessedMessageStore`), which is the key that authorizes those retries | The DLQ. It is an operational fallback, not an automatic one: someone drains it with `POST /actuator/messaging-dlq/replay` | Nothing, until they do not receive the email. The reservation exists and can be queried through the API: the degraded channel is the notification, not the data |
| **IdP / JWKS** | B, C | **None** (§2) | Nimbus's own, with the key cache raised to 15 m | **There is none, and there must not be one**: accepting an unvalidated token is not degrading | `401` if their token does not validate; if the JWKS is down and the key is not cached, `500`. It is the only place where a failed dependency propagates the error instead of degrading, and it is deliberate |

---

## 4. Failure classification

The classification already exists and is written in `RestCityCatalogClient`; this design uses it as
is and adds one distinction (`429`) and one new rule (what counts for the circuit).

| Exception or response | Does it count for the circuit? | Is it retried? | Why |
|---|---|---|---|
| `200` with a valid body | No (it is a success) | — | — |
| `404`, or `200` with an empty body | **No** | **No** | It is a business response: "that city does not exist". The provider is healthy. Counting it would open the circuit on a burst of mistyped codes, exactly when everything works |
| `429 Too Many Requests` → `AirportCatalogThrottledException` | **Yes** | **No** (changes from today) | The provider is explicitly telling us to slow down. Retrying is disobeying it and making its saturation worse; the right thing is to count it so that the circuit opens and really stops the traffic, and to fall back to the *stale* value |
| `5xx` → `AirportCatalogUnavailableException` | **Yes** | **Yes** | There is nothing wrong with the request, the problem is on the other side and by definition it may have been resolved within 100 ms |
| Read timeout / connect timeout / `ResourceAccessException` | **Yes** (and also as a *slow call* if it exceeded 900 ms) | **Yes** | It is failure mode B in its purest form: counting it as slow is what makes the circuit open **before** the provider returns errors |
| `4xx` that is not 404 or 429 (401, 403, expired credential) → `AirportCatalogIntegrationException` | **No** | **No** | It is permanent: the same request gives the same result until someone rotates the API key. An open circuit would **hide** it behind a generic `503` and delay the diagnosis. It is alerted on through a metric (§8), which is the right response to a failure that needs a person |
| `200` with an unreadable body or without `code` → `AirportCatalogIntegrationException` | **No** | **No** | Broken integration, not a provider that is down. Insisting gives the same result |
| `CallNotPermittedException` (circuit open) | **No** (by definition: the circuit does not count its own rejections) | **No** | It is **translated** to `AirportCatalogUnavailableException` at the decorator boundary, so that `CachingAirportCatalog` triggers the *stale* value and `ReservationExceptionHandler` keeps returning `503` and not a `500` for an exception it does not know how to handle |
| `BulkheadFullException` | **Yes** | **No** | It means "there are already 50 calls of ours in flight against the catalog". Retrying is pushing against a closed door; counting it is right because our own saturation is a symptom of the other side's slowness |
| Itinerary budget exhausted → `AirportCatalogUnavailableException` | **No** | **No** | We set the cutoff, not the provider. Counting it would mix our latency policy with the health of the catalog |
| `IllegalArgumentException` (empty code) | **No** | **No** | It is our bug. A circuit that opens because of our own bug hides the bug |
| **Redis**: `RedisCommandTimeoutException`, `RedisConnectionFailureException`, any Lettuce `RuntimeException` | **Yes** | **No** | All of them degrade to the origin anyway; the circuit exists only to avoid paying the 200 ms |
| **Broker**: `AmqpException`, confirm timeout, negative confirm | **Yes** | **No** in process (the outbox does it) | A `nack` is the broker rejecting because of a full queue or a disk alarm: transient and on its side |
| **Broker**: returned message (`publisher-returns`, no binding) | **No** | Not in process | It is a topology error of ours. Opening the circuit because of a routing key with no queue would stop the delivery of **all** the other events, which were going out fine |
| **Broker**: `JsonProcessingException` when serializing → `IllegalStateException` | **No** | **No** | Permanent and ours. It goes to `FAILED` with `OutboxFailure.PERMANENT`, as the dispatcher already does |
| **Database**: `SQLTransientConnectionException` (pool exhausted) | There is no circuit | **No** | A retry against an exhausted pool makes the queue longer. The right move is to reject with `503` + `Retry-After` |
| **Database**: `OptimisticLockingFailureException` | There is no circuit | **No** | It is a race between two clients, not an infrastructure failure. It is already translated to `409 CONCURRENT_UPDATE` and the client resolves it by reading the `ETag` again |

---

## 5. Decorator order

### The general rule

```
cache  →  circuit breaker  →  bulkhead  →  retry  →  HTTP client
```

From the outside in. Each boundary is chosen, not inherited from the library's default
order:

1. **The cache goes outside everything.** A hit does not have to consume a circuit call or
   a bulkhead permit: it does not touch the network. If the circuit were above the cache,
   an open circuit would stop serving data that was stored and fresh — the worst
   possible outcome —. And the *stale-while-error* **needs** to be above the circuit
   to be able to react to `CallNotPermittedException`: the fallback is a `catch` around
   everything else.

2. **The circuit breaker goes outside the retry**, which is the decision the original requirements asks
   to justify. A retry inside and one outside do not count the same:

   - **With the retry inside** (the chosen option), the unit the circuit counts is *resolving a
     city*, including its up to 2 attempts. An unlucky request is worth **one** vote.
   - **With the retry outside**, each HTTP attempt would be a vote, and a single network event
     would weigh double or triple depending on how many attempts that day's policy made.
     The "50% failures" threshold would stop meaning "half of the resolutions fail"
     and would mean "half of the packets fail", which is not what we want to measure.
   - And the decisive reason: with the circuit inside, an **open** circuit would make the retry
     loop spin on `CallNotPermittedException` — sleeping backoff for nothing — unless
     it is taught to ignore that particular exception. With the circuit outside, an
     open circuit short-circuits the whole retry and the call costs microseconds, which is
     exactly what we are buying.
   - **The cost, stated plainly**: the circuit only sees the failures that survived the retry,
     so it opens later. That is compensated by two things: the minimum number of calls is low (20,
     ≈ 3 itineraries) and **slow calls** are counted, and they show up before the failures.

3. **The bulkhead goes between the circuit and the retry.** Not in the innermost position, which is
   where the default order would put it. If it were inside the retry, a rejection because of a full
   bulkhead would be retried, which is exactly the opposite of what has to be done when there are already
   too many of our own calls in flight. Above the retry, the permit represents "this request
   is occupying the provider" and it is held for the whole retried sequence, instead
   of being released and taken again between attempts — which would let a burst pass the
   bulkhead on the first attempt and double it on the second —. The price is that the permit
   stays taken during the backoff: with a 200 ms ceiling and 50 permits, it is acceptable.

4. **The retry sits right next to the HTTP client**, where the classification of the response is still
   fresh and there is no need to look at status codes again.

### City catalog

```
AirportExistenceValidator                  (application: only knows the port)
└── CachingAirportCatalog                  (hit → 0 calls; stale-while-error; marks the degradation)
    └── BudgetedCityCatalogFanout          (NEW: 1.6 s budget for the itinerary + fan-out on virtual threads)
        └── CatalogAirportCatalog          (port ↔ client)
            └── CircuitBreakingCityCatalogClient   (NEW: circuit + translation of CallNotPermitted)
                └── BulkheadCityCatalogClient      (NEW: ≤ 50 calls in flight, no waiting queue)
                    └── RetryingCityCatalogClient  (2 attempts, budget-aware)
                        └── RestCityCatalogClient  (connect 300 ms / read 700 ms; classifies the response)
```

The fan-out is the missing piece and the one that turns "each city has its ceiling" into "the
itinerary has its own": it first resolves the cache hits in a single read and launches
the missing cities **in parallel** on virtual threads, with a single `deadline`.
Whatever did not answer when the budget runs out is treated as unavailable, and follows the
normal fallback path. Eight cities stop costing the sum and start costing the maximum.

### Redis

```
MeteredCacheStore                 (the metrics are still visible even when the circuit is open)
└── CircuitBreakingCacheStore     (NEW: circuit + fallback policy by key prefix)
    └── RedisCacheStore           (200 ms timeout; already degrades to the origin on error)
```

The meter stays **outside** the circuit on purpose: if it were inside, with the
circuit open we would stop publishing `reservations.cache.gets` and the dashboard would show
silence instead of degradation. There is no retry there because there is nothing to retry.

### RabbitMQ

```
OutboxDispatchScheduler                    (infrastructure: checks the circuit state before the tick)
└── OutboxDispatcherService                (application: does not know there is a circuit)
    └── EventPublisherPort
        └── CircuitBreakingEventPublisher  (NEW: circuit + translation to EventPublisherUnavailableException)
            └── RabbitEventPublisher       (confirm-timeout 5 s)
```

Here the order has one more twist: besides the decorator, **the scheduler checks the state
of the circuit before firing the tick**. Without that, the circuit would save the 7 s per message
but the relay would still claim 50 rows from the database only to discard them. With the gate:

| State | What the tick does |
|---|---|
| `CLOSED` | Normal batch of 50 |
| `OPEN` | It does not fire: it neither queries the database nor touches the broker. Metric `reservations.outbox.dispatch.skipped` |
| `HALF_OPEN` | Batch of **1**: that message is the test call |

And if the circuit opens in the middle of a batch, `CircuitBreakingEventPublisher` throws
`EventPublisherUnavailableException`, which `OutboxDispatcherService` distinguishes from a
publication failure: it releases the remaining messages with `release(...)` and **does not spend their attempt**.
That is the whole point of the circuit for this dependency.

### PostgreSQL

No decorators. The limits are configuration — pool, `connection-timeout`,
`statement_timeout`, `@Transactional(timeout)` — and the last-resort mechanism is the
`db` health indicator, which is on.

---

## 6. Request time budget

**There is no global request timeout, and there will not be one**: with virtual threads and no
filter that cuts, the ceiling of a request is the **sum of the ceilings of its components**. That
is why each component has to have its own, and why the budget is declared here.

**Declared target: `POST /v1/reservations` ≤ 4 s in the worst case, `PUT` ≤ 4.5 s.**
The p99 target with everything healthy is 400 ms; the 4 s are the ceiling that cannot be crossed.
It comes from the fact that on the other side there is a person waiting for the result of a form: beyond
a few seconds the client retries, and a retry on a degraded system is
exactly what we do not want.

### `POST /v1/reservations`, worst case, cold cache and degraded catalog

| Step | Ceiling | Where it comes from |
|---|---|---|
| Correlation filter + JWT | ~0 ms | The JWKS is cached; validating a signature is CPU |
| Rate limit (Redis) | 200 ms → **0 ms** with the circuit open | `spring.data.redis.timeout` |
| City cache read (up to 8 keys) | 200 ms → **0 ms** with the circuit open | A single grouped read, not 8 |
| **Itinerary validation (≤ 8 cities)** | **1,600 ms** | Hard fan-out budget. Each city: `connect 300 + read 700` = 1 s per attempt, 2 attempts + backoff ≤ 200 ms = 2.2 s of its own ceiling — which the budget trims to 1.6 s. In parallel, 8 cities cost as much as the slowest one, not the sum |
| City cache write | 200 ms → 0 ms with the circuit open | Grouped, same as the read |
| Get a connection from the pool | **1,000 ms** | `hikari.connection-timeout`, lowered from 3 s |
| Transaction: `findByEmail` + `findByIdempotencyKey` + `findOrRegister` + `save` + `enqueue` + audit | **1,000 ms** | `statement_timeout: 2s` in the driver bounds each statement; `@Transactional(timeout = 2)` bounds the whole. 1 s is the realistic ceiling for 6 indexed statements |
| Serialization + outbound filters | ~100 ms | |
| **Total** | **≈ 3.9 s** | It fits in the 4 s budget |

With the catalog circuit **open**, the same request costs ~1.1 s: the whole validation
is resolved against the *stale* data without touching the network. That is the concrete value of the
circuit — and the reason the budget can be held even with the provider down.

### `PUT /v1/reservations/{id}`

| Step | Ceiling | Note |
|---|---|---|
| JWT + rate limit | 200 ms | |
| `findById` (outside the transaction) + access and version check | **1,000 ms** | Connection + one query with `@EntityGraph`. It stops early on an old `If-Match`: a `409` never touches the catalog |
| Itinerary validation | **1,600 ms** | Same budget as the `POST` |
| Write transaction | **1,500 ms** | Connection + `save` + `enqueue` + audit |
| Serialization | ~100 ms | |
| **Total** | **≈ 4.4 s** | It fits in the 4.5 s budget |

### What gets trimmed if it does not fit

In this order, and the order matters: first trim what does not change the result.

1. **The second attempt.** The retry is budget-aware: if what is left is not enough
   for a full attempt (1.1 s), it does not retry. It saves up to 1.2 s per city without changing
   anything else.
2. **Parallelism above 8 cities.** An itinerary with more segments does not enlarge the
   budget: it enlarges the fan-out. The budget belongs to the itinerary, not to the city.
3. **The cache write.** If the budget is exhausted, the `put` is done without waiting: the
   data is stored for the next request, not for this one.
4. **The validation itself.** Once the budget is exhausted, whatever was left unresolved is treated as
   unavailable and goes into the fallback: *stale* if there is something stored, `503` if not. A city is never
   accepted without validation to gain time.

What is **not** trimmed: the `statement_timeout`, the idempotency check and the
version check. Trimming there changes correctness, not latency.

---

## 7. Interaction with what is already built

### The catalog *stale-while-error*: **kept, and it changes shape**

It is the fallback, and the circuit does not replace it: it **feeds** it. Before the circuit, reaching the
*stale* value cost 7.8 s per city; with the circuit open it costs microseconds. They are
complementary pieces — the circuit decides *when* not to call, the *stale* value decides *what to answer*.

Two changes:

- **The 2 h window only applies to positives.** A *stale* negative means serving "that
  city does not exist" based on old data, and that rejects valid reservations with a `400
  UNKNOWN_AIRPORT` that tells the user to fix an itinerary that was correct. It is the
  most expensive error this system can make: it is not retryable and it lies to the client
  about the cause. An expired negative, with the origin down, is resolved with `503` +
  `Retry-After`, which is retryable and honest. Positives are served expired: serving
  a city that was removed two hours ago accepts a reservation that the rest of the flow
  can correct later, and that error is recoverable.
- **It stops being silent.** Today the only trace is a `log.warn`. A metric and a
  header are added (§8): a fallback that serves old data without saying so is indistinguishable from a
  healthy system, and that is exactly what makes nobody find out about the provider
  outage until someone complains.

### The in-memory cache fallback: **kept, with a reduced scope**

Today `InMemoryCacheStore` is used when `reservations.cache.redis.enabled=false` — the mode
for the tests and for starting without Redis — and that does not change.

What is added is its use as a **hot** fallback, and only for the `city:` prefix. The
reason for not using it for everything: `reservation:version:*` is actively invalidated on every
write, and a per-instance copy does not receive that invalidation. With N instances, an `ETag`
served from the memory of instance A after B modified the reservation produces a
`412` on a correct `If-Match`, or worse, a `304` on a resource that changed. A degraded
cache can afford to be slow; it cannot afford to be inconsistent. For those keys,
an open circuit means a **miss**, which is always correct.

### The outbox: **kept entirely, and the circuit protects it**

The outbox is not redundant with the circuit: they are different things. The outbox guarantees that the
message **is not lost**; the circuit guarantees that the message **does not spend its attempts**
against a broker we know is down. Without the circuit, `max-attempts: 10` is used up in minutes
during a long outage and `retry-ceiling: 6h` never gets to act, which is exactly the opposite
of what that pair of numbers meant to say.

### What becomes redundant

| Piece | Status |
|---|---|
| The third attempt of the catalog retry | **Redundant.** With the circuit measuring and the *stale* value answering, the third attempt adds 1.2 s to the worst case and recovers almost nothing: if two attempts 200 ms apart failed, the provider is not having a micro-outage. It goes down to 2 |
| The `429` retry | **Counterproductive.** It is removed (§4) |
| Hikari `connection-timeout: 3000` | **Poorly calibrated, not redundant.** It goes down to 1 s: waiting 3 s for a connection when queries take milliseconds only makes the queue longer |
| `UnavailableDeadLetterQueue` and `LoggingEventPublisher` | **Kept as is.** They are the "start without a broker" path, which is something other than hot degradation and is still a requirement |
| `redis` and `rabbit` health indicators turned off | **Kept.** The circuit reinforces the decision: now there is a metric that says the dependency is down without having to mark the instance as `DOWN` |

---

## 8. How the system finds out it is degraded

No fallback in this design is silent. For each one, three levels:

| Degradation | Metric | Log | Visible to the client |
|---|---|---|---|
| Catalog served *stale* | `reservations.catalog.stale_served{reason=circuit_open\|retries_exhausted\|budget_exhausted}` | `WARN` with the code and the age of the data | **`X-Degraded: airport-catalog`** header in the `2xx` response |
| Circuit open (any) | `resilience4j.circuitbreaker.state{name=catalog\|redis\|broker}` and `...calls{kind=failed\|successful\|not_permitted}` | `WARN` on every state transition | — |
| Catalog with a permanent error | `reservations.catalog.errors{kind=integration}` | `ERROR` with the HTTP status | `500` (not `503`: it is not retryable) |
| Redis degraded | `reservations.cache.errors{operation}`, already existing | `WARN`, already existing | — |
| Itinerary budget exhausted | `reservations.catalog.budget_exhausted` | `WARN` with how many cities were left unresolved | `X-Degraded` or `503`, depending on whether there is *stale* data or not |
| Relay stopped by the circuit | `reservations.outbox.dispatch.skipped` + the outbox `lag`, already existing | `WARN` once per transition, not per tick | — |

The header is the piece missing today and the one that makes the degradation auditable
from outside: a frontend can show "outdated catalog data" and an integration
test can assert that the *stale* value was used. It is emitted from an infrastructure
`OncePerRequestFilter` that reads a mark left by `CachingAirportCatalog` in a `ScopedValue`; neither
the domain nor the application finds out.

**Alerts this design justifies** (the threshold is the part that cannot be left for
later):

- `resilience4j.circuitbreaker.state{name=catalog} == open` for more than 2 min → warning.
- `reservations.catalog.errors{kind=integration} > 0` sustained for 5 min → **page someone**:
  it is the case no automatic mechanism solves (an expired API key).
- `reservations.outbox.pending` growing for 15 min → warning; the open broker circuit
  explains the cause without having to look at logs.

---

## 9. What changes in the code

### `pom.xml`

**Added**: `resilience4j-circuitbreaker`, `resilience4j-bulkhead` and
`resilience4j-micrometer` (Apache 2.0, no external service or paid plan). `resilience4j-spring-boot3`
is **not** added: that module brings AOP and annotations, and a
`@CircuitBreaker` annotation is exactly what this design does not want to be able to show up in an
application service. With the base modules, the circuits are wired by hand in
`AdapterConfiguration`, just as the cache and retry decorators are already wired — the
same reason this repository used a decorator instead of `@Cacheable` —.

### `domain`

**Nothing.** It is not touched.

### `application`

| Piece | Change |
|---|---|
| `port/out/AirportCatalogPort` | **Replaces** `boolean exists(AirportCode)` with `Set<AirportCode> unknown(Collection<AirportCode>)`. It is the change that enables the budget and the parallelism: as long as the port asks one city at a time, the adapter cannot do anything better than a loop in series |
| `service/AirportExistenceValidator` | **Simplified**: it goes from iterating over the airports to delegating the set and throwing `UnknownAirportException` with what comes back. It still does not know a circuit exists |
| `exception/AirportCatalogThrottledException` | **New**, extends `AirportCatalogUnavailableException`. It is what allows deciding "do not retry, but do count" without the application importing anything from the library |
| `exception/EventPublisherUnavailableException` | **New**, extends `EventPublishException`. It is the translation of `CallNotPermittedException` that crosses the port |
| `service/OutboxDispatcherService` | **Modified**: it distinguishes `EventPublisherUnavailableException` from a publication failure — it releases the rest of the batch and stops the cycle **without spending attempts** |
| `service/CreateReservationTransaction`, `ModifyReservationTransaction` | `@Transactional(timeout = 2)`. It is Spring, which the application already uses; it is not the resilience library |

### `infrastructure`

| Package | Piece | Change |
|---|---|---|
| `adapter/out/airport` | `CachingAirportCatalog` | **Modified**: it implements the port in bulk, distinguishes positive from negative *stale* data and marks the degradation for the header |
| `adapter/out/airport` | `BudgetedCityCatalogFanout` | **New**: 1.6 s budget and fan-out on virtual threads |
| `adapter/out/airport/catalog` | `CircuitBreakingCityCatalogClient` | **New**: circuit + translation of `CallNotPermittedException` |
| `adapter/out/airport/catalog` | `BulkheadCityCatalogClient` | **New**: 50 calls in flight, no queue |
| `adapter/out/airport/catalog` | `RetryingCityCatalogClient` | **Modified**: 3 → 2 attempts, does not retry `AirportCatalogThrottledException`, checks the remaining budget before sleeping. The injectable `Sleeper` is kept |
| `adapter/out/airport/catalog` | `RestCityCatalogClient` | **Modified** in a single line: the `429` throws `AirportCatalogThrottledException`. The classification was already correct and it is the basis for everything else |
| `cache` | `CircuitBreakingCacheStore` | **New**: circuit + fallback by key prefix |
| `cache` | `MeteredCacheStore`, `RedisCacheStore`, `InMemoryCacheStore` | **Kept**. `InMemoryCacheStore` gains a second use as the L1 for `city:` |
| `adapter/out/messaging` | `CircuitBreakingEventPublisher` | **New** |
| `adapter/in/scheduling` | `OutboxDispatchScheduler` | **Modified**: gate by circuit state and batch of 1 in half-open |
| `adapter/in/rest` | `DegradationHeaderFilter` | **New**: emits `X-Degraded` |
| `adapter/in/rest` | `ReservationExceptionHandler` | **Modified**: adds handling of `SQLTransientConnectionException` / `CannotCreateTransactionException` → `503` + `Retry-After: 1`; today they fall into the generic `500` |
| `config` | `ResilienceConfiguration` | **New**: the three `CircuitBreakerRegistry` instances and the `Bulkhead`, plus their Micrometer binder |
| `config` | `AirportCatalogProperties`, `CacheProperties`, `MessagingProperties` | **Modified**: each one gains its `CircuitBreakerProperties` sub-record. The thresholds are configuration, not constants |
| `config` | `AdapterConfiguration` | **Modified**: it builds the decorator chain from §5 |

### `application.yml`

```yaml
reservations:
  airport-catalog:
    connect-timeout: 300ms        # was 500ms
    read-timeout: 700ms           # was 2s
    itinerary-budget: 1600ms      # NEW: the ceiling that was missing
    retry:
      max-attempts: 2             # was 3
      initial-backoff: 100ms
      max-backoff: 200ms          # was 500ms
    bulkhead:
      max-concurrent-calls: 50
      max-wait: 0ms
    circuit-breaker:
      sliding-window-size: 50
      minimum-number-of-calls: 20
      failure-rate-threshold: 50
      slow-call-duration-threshold: 900ms
      slow-call-rate-threshold: 60
      wait-duration-in-open-state: 5s
      permitted-calls-in-half-open-state: 4
      automatic-transition-from-open-to-half-open: true
  cache:
    circuit-breaker:
      sliding-window-size: 100
      minimum-number-of-calls: 30
      failure-rate-threshold: 50
      slow-call-duration-threshold: 150ms
      slow-call-rate-threshold: 60
      wait-duration-in-open-state: 10s
      permitted-calls-in-half-open-state: 5
      automatic-transition-from-open-to-half-open: true
  messaging:
    circuit-breaker:
      sliding-window-size: 20
      minimum-number-of-calls: 5
      failure-rate-threshold: 60
      slow-call-duration-threshold: 2s
      slow-call-rate-threshold: 60
      wait-duration-in-open-state: 60s
      permitted-calls-in-half-open-state: 2
      automatic-transition-from-open-to-half-open: true

spring:
  datasource:
    hikari:
      connection-timeout: 1000    # was 3000
      data-source-properties:
        options: "-c statement_timeout=2000"   # NEW: the hard cutoff, on the driver side
  jpa:
    properties:
      jakarta.persistence.query.timeout: 1000  # NEW: bounds the JPA queries
```

### `src/test`

| Piece | Change |
|---|---|
| `HexagonalArchitectureTest` | **New rule** `resilienceStaysInInfrastructure`: no class in `domain..` or `application..` can depend on `io.github.resilience4j..`. It is the original requirements's constraint turned into a test, with the same shape as the cache, security and messaging rules that already exist |
| `RetryingCityCatalogClient` tests | Extended with the "budget exhausted" and "429 is not retried" cases. The injectable `Sleeper` keeps them running without sleeping |
| New circuit tests | With a fake `CityCatalogClient` that fails on demand: they verify that the circuit opens at 20 calls with 50% failures, that while open not a single call reaches the delegate, and that after 5 s it moves to half-open on its own. No network and no real waiting: the circuit is built with a test `Clock` |
| Budget test | An 8-city itinerary against a catalog that takes 5 s returns in ≤ 1.6 s |

---

## 10. Where each number comes from

None of them is the library default. The resilience4j defaults — window of 100, 50%
failures, 60 s open, 10 calls in half-open — are meant for a generic
high-traffic service; here the traffic, the cost of the call and the value of the fallback are different
for each dependency, and that is precisely what sets the thresholds.

| Number | Where it comes from |
|---|---|
| Catalog: `read-timeout` **700 ms** | `GET /city/{code}` is a key lookup against MySQL on a table of a few thousand cities: the expected service time is single-digit milliseconds. 700 ms is ~20× the expected p99, which covers a provider GC pause and a network hiccup, and nothing more. Today's 2 s were ~200× and were chosen when there was no request budget to respect. **This is the first value that has to be replaced by the measured one**: as soon as `http.client.requests` publishes the catalog histogram, the timeout becomes p99 × 5 |
| Catalog: `connect-timeout` **300 ms** | Establishing a connection is fast or it will not happen. On the same network, the TCP handshake takes microseconds; 300 ms covers a slow DNS. It went down from 500 ms only because it is now part of the per-attempt ceiling (exactly 1 s: 300 + 700), and a round ceiling is easier to reason about in the budget |
| Catalog: **2 attempts** | The first retry recovers the micro-outage, which is 90% of transient network failures. The third one costs 1.2 s more in the worst case and only helps if the provider goes down and recovers in less than 400 ms, which is too narrow a window to pay for on every request. And with the circuit and the *stale* data behind it, the cost of giving up early is low |
| Catalog: backoff **100 ms → 200 ms**, jitter over the upper half | The initial 100 ms is kept: it is the order of a retry that arrives after the micro-outage and before the user notices anything. The ceiling goes down from 500 to 200 ms because with 2 attempts the third step would never be used, and 200 ms is what fits in the budget. The jitter over the upper half (50–100% of the calculated value) is the one already in `RetryingCityCatalogClient` and there is no reason to change it: it desynchronizes N instances without making the ceiling unpredictable |
| Catalog: **1.6 s** budget | It is derived backwards from the request budget: 4 s ceiling − 2 s of persistence − 0.4 s for everything else. It is what is left, and it is enough for a full attempt (1 s) plus a partial retry |
| Catalog: window **50**, minimum **20** | A typical itinerary has 4 cities and a complex one 8. 20 calls ≈ 3 itineraries: enough so that an unlucky burst from a single request does not open the circuit, and few enough to detect an outage in seconds. The window of 50 gives the circuit a memory of ~7 itineraries, which is the order of what happens during a brief incident |
| Catalog: **50%** failures | Above half there is no longer any doubt that the problem is the provider's. With 20 minimum calls, 10 failures. Lower would open on a partially degraded provider that still serves half of the queries — and half a good validation is worth more than none —; higher would delay opening until almost everything fails |
| Catalog: slow **900 ms / 60%** | 900 ms is just below the ceiling of one attempt (1 s): if a city resolution took that long, the first attempt already used up its timeout. It is failure mode B detected **before** it turns into errors, which is the only way the circuit can help with a slow dependency instead of a dead one |
| Catalog: open **5 s** | Short on purpose, and it is the number that departs most from the 60 s default. The fallback serves data that ages, so every second of open circuit has a cost in freshness; and probing is cheap: 4 calls of ≤1 s. With 5 s, a 1-minute outage is paid with ~12 probe rounds (~48 wasted calls, nothing) and recovery is detected within 5 s |
| Catalog: half-open **4** | Two round numbers: with 4 calls, the 50% threshold is decided with 2 failures, and 4 is the size of a typical itinerary — a single reservation is enough to decide whether the provider is back — |
| Catalog: bulkhead **50** | `api-catalog` is a Spring Boot application with a pool to MySQL of around 10 connections. More than ~50 of our requests in flight are not served any faster: they queue up inside it, and there our timeout becomes its saturation. 50 permits with zero wait is the limit that makes the queue ours — and visible — instead of theirs |
| Redis: no retries | The cost of a miss is going to the origin, which is what already happens. A retry pays 200 ms more for optional data |
| Redis: slow **150 ms** | The timeout is 200 ms; an operation that took 150 ms is already in the zone where the cache stopped being a shortcut. A healthy Redis read on the same network takes single-digit milliseconds: 150 ms is 20× that |
| Redis: window **100**, minimum **30** | It is the dependency with the most calls per request (up to 17 in a `POST`), so 30 calls are ~2 requests: the minimum is reached right away and the window of 100 still represents a few seconds of traffic |
| Redis: open **10 s** | A Redis failover or a container restart takes on the order of 5 to 15 s. Less than 10 s would mean probing against something that is not back yet, and each probe round costs 5 × 200 ms |
| Broker: minimum **5**, window **20** | The relay publishes little and in batches: a tick is up to 50 publications, but one tick every 5 s. Requiring 20 minimum calls would delay opening until the middle of the first batch. Five consecutive publication failures against a broker are not ambiguous |
| Broker: **60%** failures | Higher than the rest because an isolated publication failure can be a specific message (a queue full because of the `reject-publish` of a single routing key) and not the whole broker. With 5 minimum calls, 3 failures open it |
| Broker: slow **2 s** | A `publisher confirm` against a healthy broker takes single-digit milliseconds. Above 2 s the broker is under flow control or has a disk alarm: it still answers, but the relay will not drain the queue at that pace. The 5 s `confirm-timeout` is kept as the hard cutoff |
| Broker: open **60 s** | The only case where the long default is the right one. Nobody is waiting, the message is safe in the outbox, and **probing is expensive**: 2 s of connect + 5 s of confirm for each probe call. Also, the outbox backoff itself already works on the 5 s to 5 m scale, so a 60 s circuit does not delay anything that was not already delayed |
| Broker: half-open **2** | One probe publication per tick, two ticks to decide. With batches of 1 in half-open, that is exactly 2 messages at risk per recovery attempt |
| Hikari: `connection-timeout` **1 s** | With 20 connections and indexed queries of a few milliseconds, a 3 s wait for a connection means the queue has hundreds of requests ahead. Waiting longer only makes the queue bigger: past a certain point, rejecting is the right answer. 1 s is the time in which a legitimate peak is absorbed and a real saturation becomes visible |
| `statement_timeout` **2 s** | No statement in this system has the right to take longer: the documented worst case is pagination with three queries on indexes. It goes in the driver and not only in JPA because `jakarta.persistence.query.timeout` does not cover the `flush` or the `commit`, which is exactly where a slow database hits |
| `@Transactional(timeout = 2)` | The ceiling for the whole, not for each statement. It closes the gap of a transaction with six statements of 1.9 s each |
| Stale: **2 h** for positives | The value already decided is kept. A city that existed two hours ago almost certainly still exists: the city catalog changes on a monthly basis |
| Stale: **0** for negatives | It is not a number adjustment, it is a policy change: serving an old negative rejects a valid reservation with an error that is not retryable (§7) |
