# 0014 — The request has a time budget, and every ceiling is declared

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [16 — Resilience design](../prompts/16-resilience-design.md)
- **Implemented in:** [18 — Resilience implementation](../prompts/18-resilience-implementation.md)
- **Audit that originated this decision:** [`docs/resilience/audit.md`](../resilience/audit.md) · **Measurement:** [`docs/resilience/implementation.md`](../resilience/implementation.md) §4
- **Guarded by:** `LatencyBudgetTest`, `BudgetedCityCatalogFanoutTest`, `BulkheadCityCatalogClientTest`, `HexagonalArchitectureTest#transactionalMethodsDeclareATimeout`

## Context

Each dependency had its ceiling and the full request had none. The sum
gave a number nobody had calculated, and the audit calculated it: **a `POST`
with eleven cities and the catalog hung took ≈ 91 s**, generating 33 requests to the
provider for a single user action. The `PUT`, ≈ 94 s.

Both numbers are beyond any reasonable reference. The application's graceful
shutdown is 25 s: a 91 s request does not finish, the process cuts it
when it restarts. A typical proxy cuts at 60 s. And the client —a person
looking at a form— gives up much earlier, and retries, multiplying the
load on a system that is already in trouble.

Three concrete causes: cities were resolved **in sequence**, each one with its
own ceiling and no shared one; the cache read was also
sequential, one Redis call per city; and several transactions did not declare a
`timeout`, so a slow query had no cutoff.

## Decision

**A time budget for itinerary validation, implemented with
fan-out on virtual threads, and a declared ceiling on every leg of the request.**

1. **`itinerary-budget: 1600ms`, shared by all cities.**
   `BudgetedCityCatalogFanout` distributes the resolutions and they all compete against
   the same clock. Eleven cities cost 1.6 s, not eleven times the worst case of
   one. Once the budget is exhausted, what is left is resolved with whatever is in the
   cache or the request fails as in tier 4 of
   [0013](0013-explicit-and-visible-degradation.md).
2. **The fan-out runs on virtual threads**, which are already enabled. Parallelizing does not
   cost a pool: it is the only reason this is cheap.
3. **The retry checks the budget before it exists.** `RetryingCityCatalogClient`
   only retries if what is left is enough for a full attempt. A retry
   that starts knowing it will not make it is pure damage.
4. **Bulkhead of 50 concurrent calls to the catalog.** The budget bounds the
   time of **one** request; the bulkhead bounds how many of our calls can be
   in flight against the provider when there are many requests at once.
5. **The cache is read in a single round.** The eleven city keys go out in one
   `MGET`: 200 ms instead of 2,200 ms, and it is the cheapest change on the whole list.
6. **Every transactional method declares its ceiling**, and there is an ArchUnit rule
   that breaks the build if one does not. In addition, `statement_timeout` in the
   driver and `connection-timeout: 1s` in the pool (down from 3 s).
7. **The math is a test.** `LatencyBudgetTest` recalculates the budget from
   the configured values and fails the day someone changes a timeout without
   redoing the sum. A budget that lives in a document goes stale at the
   first change.

Measured result, in the worst case: **`POST` ≈ 4.1 s** (≈ 1.5 s with the catalog
circuit open) and **`PUT` ≈ 7.1 s**, against 91 s and 94 s. Real requests
to the catalog per user request go from 33 to **≤ 11**, and to **0** with the
circuit open.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Lowering the individual timeouts until the sum fits** | With eleven cities in sequence, fitting in 4 s requires ~360 ms per city, which is less than the provider takes when it is healthy. The normal case would be cut to bound the worst one | An itinerary whose size is bounded by contract |
| **Limiting the number of legs in the itinerary** | It solves the arithmetic by changing the product. A round trip with a stopover is eight cities and it is a legitimate case | A real business limit appearing |
| **Validating the airports asynchronously**, after responding | It would take the catalog off the request path, and it would create reservations against nonexistent codes that would have to be corrected later, with the itinerary already charged. It is a business change disguised as a technical improvement | A "pending validation" state on the reservation and a correction process |
| **A thread pool dedicated to the fan-out** | Virtual threads are already enabled: a pool adds one more resource to size and another one that can be exhausted | The fan-out starting to do blocking work that virtual threads cannot absorb |
| **A global request timeout in the web server** | It cuts the request but it does not release the database connection or cancel the in-flight call: the work keeps running and the resource stays taken. It cuts the symptom, not the consumption | A complement, not a replacement: it is still reasonable to add it on top |

## Consequences

### Pros

- **The worst case went from 91 s to 4.1 s**, and from 33 requests to the provider to eleven. The
  request now fits with room to spare in the 25 s graceful shutdown and well below
  a proxy's cutoff.
- **The budget cannot go stale silently**: changing a timeout
  without redoing the math turns `LatencyBudgetTest` red.
- **A large itinerary is no longer proportionally worse**: eleven cities cost
  the same as two in wall-clock time.
- **A transaction without a ceiling does not get through the build.** The ArchUnit rule closes
  the whole class of problem, not just the case the audit found.

### Cons, and accepted

- **The `POST` closes at 4.1 s against a 4 s target, and the `PUT` at 7.1 s
  against 4.5 s.** It is not met, it is measured and it is stated. The `POST`'s 100 ms
  are the cache write, which is still done inline; the `PUT`'s 2.6 s
  are the prior read, which asks the pool for a connection a second time. Both
  ceilings are declared as constants in `LatencyBudgetTest`, so
  cutting them down means changing a number and seeing what fails.
- **That is why there is no latency alert for the `PUT`.** An alert against a ceiling
  the system does not meet always fires, and an alert that always fires stops being
  read. The `PUT` goes on the dashboard; the alert is written the day the 2.6 s are
  cut down ([0016](0016-bounded-cardinality-metrics-and-alerts.md)).
- **An exhausted budget rejects requests that would have finished fine.** It is the
  definition of a hard ceiling: failing fast is chosen over failing late.
- **The parallel fan-out multiplies the instantaneous load on the provider.**
  Eleven simultaneous calls instead of eleven consecutive ones; that is why the bulkhead
  exists and why the `429` counts for the circuit
  ([0012](0012-circuit-breakers-and-failure-classification.md)).
- **Concurrency makes diagnosis harder**, and that is exactly the
  reason tracing was added later: with eight resolutions in parallel
  against a shared clock, which one consumed the budget cannot be answered
  by reading logs ([0017](0017-distributed-tracing-with-limited-scope.md)).
