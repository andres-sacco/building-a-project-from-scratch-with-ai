# 0013 — When a dependency is missing, the system degrades and says so

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [16 — Resilience design](../prompts/16-resilience-design.md)
- **Implemented in:** [18 — Resilience implementation](../prompts/18-resilience-implementation.md)
- **Audit that originated a good part of this decision:** [`docs/resilience/audit.md`](../resilience/audit.md)
- **Complements:** [0012 — Circuit breakers and failure classification](0012-circuit-breakers-and-failure-classification.md)
- **Guarded by:** `CatalogResilienceIT`, `ResilienceObservabilityIT`, `CachingAirportCatalogTest`
- **Shown in:** [C4 context and container diagrams](../architecture/c4.md)

## Context

[0012](0012-circuit-breakers-and-failure-classification.md) decided when the
system stops calling a dependency. What is left is the question the user
actually sees: **what is returned at that moment.**

The existing answer was uneven and in two cases outright misleading. The
catalog's *stale-while-error* served any stored entry, **including
negative ones**: with the provider down, a "that city does not exist" cached five
minutes earlier rejected, for two hours, a reservation for a city that does
exist, and the client saw a `400 UNKNOWN_AIRPORT` — an error that asks them to
correct a correct form. And a response served with stale data went out
exactly the same as a fresh one: not a header, not a metric, not a log
line. A fallback that does not announce itself is a fallback nobody knows is
acting, neither the client nor whoever operates the system.

## Decision

**Every degradation is explicit: tiered, marked in the response, counted in
a metric and recorded in the log. And where no degradation is possible, the request
fails with an honest code instead of inventing a value.**

### The catalog degrades in four tiers

| # | Situation | What is done |
|---|---|---|
| 1 | Fresh entry in the cache | it is served, unmarked |
| 2 | Expired entry, within the grace window **and positive** | it is served *stale* (up to 2 h 30 m old), with `X-Degraded`, a metric and a `WARN` |
| 3 | **Negative** *stale* entry | **it is not served** |
| 4 | Nothing stored | there is no fallback: `503 AIRPORT_CATALOG_UNAVAILABLE` + `Retry-After` |

**The asymmetry between tier 2 and tier 3 is the decision.** The two errors do not
cost the same: serving an old positive accepts a reservation against a city
that almost certainly still exists —the catalog changes on a
monthly basis—; serving an old negative **rejects** a legitimate reservation and blames
the user. When in doubt, it fails toward accepting and warning, not
toward rejecting silently.

### An honest `503` instead of a lying `400`

When it was not possible to find out whether the airport exists, the response is
`503 AIRPORT_CATALOG_UNAVAILABLE` with `Retry-After`, never
`400 UNKNOWN_AIRPORT`. The difference is not cosmetic: a `400` tells the client
that it made a mistake and should not try the same thing again; a `503` with `Retry-After`
tells it the problem is ours and when to retry.

### The fallback does not lie silently

Three records, and all three are written by the same place (`DegradationRecorder`)
so they cannot drift apart:

- **`X-Degraded: airport-catalog`** in the response, also exposed in the
  CORS allowlist: if the frontend cannot read it, it cannot warn that what it
  is showing may be stale.
- **A metric** of degraded responses, labeled by dependency.
- **A `WARN`** with the age of the data, passed through PII masking.

### Where there is **no** fallback, and it is deliberate

| Dependency | What happens |
|---|---|
| **PostgreSQL** | The request fails. It is the system of record: there is no stale data to serve and no honest partial response |
| **IdP / JWKS** | The request fails with `401`/`500`. Accepting a token without validating it is not degrading |
| **Notifications** | The fallback is **operational, not automatic**: the dead letter and its replay endpoint. Someone drains it |

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Also serving expired negative entries** | That is what existed. It turns a provider outage into the rejection of valid reservations for two hours, with a message that blames the user | Nothing |
| **Accepting the reservation without validating the airports** when the catalog does not respond | It is the most generous fallback and it produces reservations against nonexistent codes that then have to be corrected by hand, in a system where the itinerary has already been charged | A deferred validation with a correction process and a "pending validation" reservation state: it is a business change, not a resilience change |
| **Returning `200` with the stale data and without marking it** | That is what it did. Nobody —neither the client nor whoever operates the system— can distinguish a healthy system from a degraded one | Nothing |
| **Unlimited grace window** | Indefinitely old data stops being a degradation and becomes an out-of-date catalog of our own that nobody decided to have | Nothing; if the data is that stable, it should be replicated on purpose ([0009](0009-integration-with-the-external-catalog.md)) |
| **Circuit and fallback on PostgreSQL** | There is no honest degraded response for "I don't know whether your reservation was saved" | Read replicas: a `GET` could degrade |

## Consequences

### Pros

- **A catalog outage no longer rejects valid reservations**, and that is tested:
  `CatalogResilienceIT` takes the provider down and verifies that creation still goes through
  with `X-Degraded` and that an expired negative is **not** served.
- **The client can react.** A `503` with `Retry-After` can be retried by
  the frontend without human intervention; a `400` cannot.
- **"How many responses went out degraded?" can be answered** with a number
  and shown to product to decide whether the fallback is acceptable.
- **Degradation is an observable state, not a hypothesis.** It appears in the
  response, in a metric and in the log, and all three are written together.

### Cons, and accepted

- **A reservation can be created against data up to 2 h 30 m old.**
  If in that window a city stopped operating, the reservation is created against an
  airport that no longer exists. It is the accepted risk, and the window is the
  parameter that regulates it.
- **`X-Degraded` is a non-standard header** that every client has to learn and
  that most will ignore. Without a frontend that shows it, the user does not find
  out about anything.
- **The `503` is still an error for the user.** When nothing is cached —a
  cold start with the catalog down— the reservation cannot be created, and the
  honesty of the code does not fix that.
- **Three records per degraded response** are extra volume exactly during
  an incident, which is when there are the most logs. The `WARN` is per response, not per
  city, to bound it.
- **The notifications dead letter still needs a person.** It is the only
  fallback in the system that does not resolve itself, and it has been accepted since
  [0005](0005-messaging-delivery-guarantees-and-remediation.md).
