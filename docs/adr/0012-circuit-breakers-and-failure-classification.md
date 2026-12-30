# 0012 — Circuit breakers on three dependencies, with a shared failure classification

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [16 — Resilience design](../prompts/16-resilience-design.md)
- **Implemented in:** [18 — Resilience implementation](../prompts/18-resilience-implementation.md)
- **Full design:** [`docs/resilience/design.md`](../resilience/design.md) · **Audit:** [`docs/resilience/audit.md`](../resilience/audit.md) · **Implementation:** [`docs/resilience/implementation.md`](../resilience/implementation.md)
- **Guarded by:** `CircuitTest`, `CircuitBreakingCityCatalogClientTest`, `CircuitBreakingCacheStoreTest`, `FailuresTest`, `CatalogResilienceIT`, `HexagonalArchitectureTest#resilienceStaysInInfrastructure`

## Context

The system had timeouts, retries and *stale-while-error*, and **no circuit
breaker**: `resilience4j` was not in the `pom.xml`. With the catalog down, every
new request paid the full path again before falling back to the stale data —up to
7.8 s per city, and a round trip with a stopover looks up eight cities in sequence—.
With Redis down, a `POST` paid the 200 ms timeout up to twenty-two times: more
than 3 s of pure waiting for a component whose only contribution is saving time. And
with the broker down, every relay tick spent one attempt of each message
against a connection that was not going to open: ten ticks and recoverable messages
ended up dead.

All three are the same problem: **continuing to call something we already know does not
answer**. The catalog's failure classification
([0009](0009-integration-with-the-external-catalog.md)) existed, but only the retry
used it, and there was none for Redis or for the broker.

## Decision

**Circuit breaker on three dependencies —catalog, Redis and broker— and on no
others. A single place decides whether an exception is transient or permanent, and
both the circuit and the retry use it.**

### Where yes and where no

A circuit is useful when three conditions hold at the same time: calling is
expensive, there is something better to do than wait, and the dependency recovers by itself.

| Dependency | Circuit? | Why |
|---|---|---|
| **api-catalog** | Yes | All three conditions. It is the textbook case |
| **Redis** | Yes | It costs 200 ms, the best option is going to the origin (which is what happens on a miss) and a failover takes seconds |
| **RabbitMQ** | Yes, **in the relay**, not on the request path | It does not protect latency —nobody is waiting— but the **outbox retry budget**: it is what separates "the email arrived late" from "it has to be resent by hand" |
| **PostgreSQL** | **No** | It fails condition 2: without a database there is nothing to degrade. Opening a circuit only trades failing slowly for failing fast, and `connection-timeout` already gives that. Besides, it would trip falsely: the relay competes for the same pool, and a contention spike would be read as a database outage. A total outage **does** have to take the instance out of rotation, and for that the `db` health indicator stays **on** |
| **Notifications** (consumer) | **No** | It fails condition 1: we do not call it. There is a queue in between, which is a buffer with its own policy |
| **IdP / JWKS** | **No** | It fails condition 2: accepting a token without validating it is not degrading, it is a hole. The right thing is Nimbus's key cache and alerting on mass `401`s |

### The thresholds, and why they are what they are

| Parameter | `catalog` | `redis` | `broker` |
|---|---|---|---|
| Window | 50 calls | 100 calls | 20 calls |
| Minimum calls | 20 | 30 | 5 |
| Failure threshold | 50% | 50% | 60% |
| Slow call | 60% above 900 ms | 60% > 150 ms | 60% > 2 s |
| Time open | 5 s | 10 s | 60 s |
| Half-open | 4 calls | 5 | 2 |
| Unit counted | one **city resolution**, not one HTTP attempt | one store operation | one publication with its confirm |

Three common properties, and all three are decisions:

- **`COUNT_BASED` and not `TIME_BASED`.** Traffic is irregular —daytime peaks, almost
  nothing at night— and with a time window the threshold means different things
  depending on the hour: at 4 AM two failures would be 100% of the window.
- **`automaticTransitionFromOpenToHalfOpen: true`.** Without it, the transition
  depends on a call arriving, and a circuit that opened just when traffic
  dropped would stay open until the next request. No circuit can
  stay open forever, and recovery needs neither traffic nor a
  person.
- **Slow calls count, not just errors.** That is what makes the
  circuit open **before** the dependency starts returning errors, which
  is the failure mode that hurts the most.

### There is a single classification and everyone shares it

`infrastructure/resilience/Failures` and `FailureClassification` are the only place
where it is decided whether something is transient or permanent. Before, that logic was
duplicated between the retry and nothing; now the circuit and the retry ask the
same function, so they cannot disagree. What the decision adds on top of
[0009](0009-integration-with-the-external-catalog.md):

- **A `404` does not count for the circuit.** It is a business response. Counting it
  would open the circuit on a burst of mistyped codes, precisely when everything
  works.
- **A `429` counts and is no longer retried.** The provider is explicitly
  telling us to slow down: retrying is disobeying it.
- **A permanent failure does not count.** An expired credential hidden behind a
  generic `503` delays diagnosis; that is what the alert is for, which is the
  right response to a failure that needs a person.
- **`CallNotPermittedException` is translated** to `AirportCatalogUnavailableException`
  at the edge of the decorator, so that the cache triggers *stale* and the handler
  keeps returning `503` and not a `500` for an exception it does not know how to handle.

### The order of the decorators is wired, not accidental

```
CachingAirportCatalog → BudgetedCityCatalogFanout → CatalogCityResolver
    → CircuitBreaking → Bulkhead → Retrying → RestCityCatalogClient
```

The retry goes **inside** the circuit: that way a city resolution is **one**
counted call, not three. The other way around, a circuit with the retry outside counts
the same thing three times and opens with a third of the real failures. The cache goes outside
everything because a hit must consume neither circuit nor budget.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **`@CircuitBreaker` from `resilience4j-spring-boot`** | It brings the whole starter and puts the decision in an annotation on the protected method. The same argument as with `@Cacheable`: it is not visible in the wiring, it cannot be tested without Spring, and it does not let you choose which of the five decorator layers it goes in | Nothing foreseeable |
| **A circuit on PostgreSQL too** | There is no possible fallback and it would trip falsely because of pool contention. `connection-timeout: 1s` already gives fail-fast | Read replicas: then there is something better to do than wait |
| **Time window (`TIME_BASED`)** | With irregular traffic the threshold changes meaning depending on the hour | Even traffic around the clock |
| **The library's default thresholds** | They are a number someone chose for another system. Every value in the table comes from observed behavior and is justified in §10 of the design | Nothing |
| **A single circuit for all dependencies** | A Redis problem would open the path to the catalog. A shared circuit propagates the failure instead of containing it | Nothing |
| **Retries outside the circuit** | It multiplies by three what the circuit counts and makes it open with a third of the real failures | Nothing |

## Consequences

### Pros

- **With the catalog down, the cost per city goes from seconds to ~0** as soon as
  the circuit opens, and the reservation is resolved with the stored data. It can be reproduced
  by hand by stopping `api-catalog` in `compose.yaml` and checking that it closes
  again by itself when it is brought back up.
- **With Redis down, up to 3.4 s of pure waiting per request are no longer paid.**
- **The outbox stops burning attempts against a downed broker**: with the circuit
  open the scheduler skips the whole tick without querying the database, and if the
  circuit opens in the middle of a batch, the remaining messages are released without
  being marked as failed.
- **The classification cannot disagree between the retry and the circuit**, because it is
  the same function and it has its own test (`FailuresTest`).
- **The state of each circuit and its transitions are visible through Actuator**, without
  logging into the server.

### Cons, and accepted

- **One more library in the `pom.xml`**, pinned to 2.2.0 and not to a range: the
  threshold of a circuit is a design decision and its semantics cannot change
  in a reproducible build.
- **Eight numbers per dependency that someone will have to recalibrate.** They come
  from today's observed behavior; the day the provider changes its latency
  profile, a badly calibrated circuit is worse than none: either it never opens, or
  it cuts healthy traffic.
- **An open circuit cuts calls that might have worked.** It is the
  definition of the pattern and the price of not paying the timeout; the half-open
  state bounds it.
- **The cache's hot-path fallback was narrowed by prefix.** The
  `rsv:ver:*` keys do **not** fall back to the in-memory store: they are actively invalidated and a
  per-instance copy does not receive that invalidation, so an `ETag` served from
  A's memory after B modified the reservation would be incoherent. A degraded
  cache can afford to be slow, not incoherent. This narrows the decision of
  [0010](0010-optional-distributed-cache-with-in-memory-fallback.md), which did not
  distinguish between keys.
- **The outbox `max-attempts` went from 10 to 80.** With the circuit protecting the
  budget, the attempt cutoff became the safety net again and the real cutoff became
  time again (`retry-ceiling: 6h`), which is what
  [0005](0005-messaging-delivery-guarantees-and-remediation.md) §5 decided.
  **The 0005 decision does not change —two cutoffs, whichever comes first wins—;
  the number changes**, and the application warns at startup if the two
  diverge again.
- **The Redis circuit can open because of network slowness and not the server's.** The
  slow-call threshold is 150 ms: on a degraded network a circuit opens
  on a healthy dependency. The damage is bounded —it goes to the origin— and it is
  preferable to the opposite.
