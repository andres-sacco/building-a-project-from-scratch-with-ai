# 0011 — What is cached: only data without PII, with positive and negative TTL

- **Status:** Accepted — *stale-while-error* was narrowed by [0013](0013-explicit-and-visible-degradation.md)
- **Date:** 2026-09-25
- **Source prompt:** [09 — Finding cache bottlenecks](../prompts/09-cache-bottlenecks.md)
- **Full design:** [`docs/performance/cache-bottlenecks.md`](../performance/cache-bottlenecks.md)
- **Complements:** [0010 — The cache is distributed, optional and lives in decorators](0010-optional-distributed-cache-with-in-memory-fallback.md)
- **Guarded by:** `CacheIT`, `CachingAirportCatalogTest`, `CachingReservationSearchQueryTest`, `ReservationVersionCacheTest`

> Written retroactively on 2026-09-25. The number reflects the order in which the
> decision was made, not the order in which the document was written.

## Context

[0010](0010-optional-distributed-cache-with-in-memory-fallback.md) decided *where*
the cache lives. This decision is the other half: **what goes in**, and it is the one that was
squeezed by the constraints.

Two limits, and neither is negotiable. The first is memory: free tier, on the order
of 30 MB, so you cannot cache "whatever works". The second is harder —**no
sensitive passenger or payment data is cached, in any layer**— and at that
point it had a concrete, not formal, reason: the application **did not yet have a
security layer**. Any cached entry was readable by anyone who
reached the endpoint.

The three endpoints that weighed the most did not match the ones that could be cached
the most. `GET /{id}` is the most called and its body is exactly what it is
forbidden to store. The listing is the most expensive and its pages carry data for up to
100 reservations per entry. And the only network dependency on the write path
—the catalog— is not one of our endpoints.

On top of that, optimistic locking sets a trap: a read served from a
stale cache makes the client send an old `If-Match` and take an
**avoidable** `409`. A badly done cache here is worse than having no cache.

## Decision

**Three things are cached, and none of them is personal data: whether a
city exists, the listing total and the version number of a reservation.**

| # | What is cached | Key | TTL | Invalidation |
|---|---|---|---|---|
| P0 | The city exists / does not exist | `catalog:city:{CODE}` | 30 m positive, **5 m negative** | TTL only |
| P1 | The listing's `count(criteria)` | `rsv:count:{hash(filters)}` | 45 s | TTL only |
| P2 | The reservation version, to respond `304` | `rsv:ver:{id}` | 60 s | `DEL` after the commit of every write |

The four rules that make this correct and not just fast:

1. **Two TTLs for the catalog, and the negative one is shorter.** A city that does not
   exist today may be added tomorrow, and the cost of being wrong in that
   direction is rejecting a valid reservation. Caching only the positives would leave
   unprotected the case that hits the provider hardest: a burst of mistyped
   codes.
2. **On a catalog failure, the last known value is served**
   (*stale-while-error*, 2 h window). It turns a provider outage into
   a degradation instead of a rejection of reservations.
3. **The write path never reads from the cache.** `Modify`, `Cancel` and
   `Confirm` read with `findById()` inside their transaction, against PostgreSQL. The
   cached version serves **only** to answer `If-None-Match`. With that,
   the worst case of a stale entry is a `200` with a fresh body instead of a
   `304`: a saving is lost, no conflict is generated. Design consequence:
   the decorator **cannot go on `ReservationRepositoryPort`**, which is used by
   reads and writes alike.
4. **The write deletes the key, it does not update it.** A `DEL` is idempotent and
   safe under partial failures; a `SET` with a wrong value sticks
   until it expires. The short TTL is the safety net in case the `DEL` is lost.

**What was decided NOT to cache, with the reason written down:** the body of `GET /{id}`
and the listing pages (they carry document and date of birth); users
(first and last name are personal data, and they are already resolved through a unique index); and
`findByIdempotencyKey` —caching its negative would break idempotency: two
simultaneous creations with the same key could both see "does not exist"—.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Caching the body of `GET /{id}`** | It is the most called endpoint and it would be the biggest saving. It carries the document and date of birth of every passenger: flatly forbidden. Caching the version captures a good part of the benefit without storing a single piece of personal data | Encrypting the entry with the same key as the column and its own retention policy; the saving does not justify that machinery today |
| **Caching the listing pages** | Two independent reasons, each one sufficient: explosive cardinality (filters × page × size × sort) against limited memory, and PII for up to 100 reservations per entry | The listing returning only ids and the detail being requested separately |
| **Caching the full reservation and invalidating by event** | Coherence through active invalidation over data with PII: it brings together the worst of both worlds | Nothing |
| **`SET` of the new version instead of `DEL`** | It writes the correct value 99% of the time and leaves a wrong value stuck the remaining 1%, which is the one that generates the avoidable `409` | Nothing |
| **A single TTL for positives and negatives** | A long TTL for negatives delays the addition of a new city; a short one for positives throws away the data that repeats the most | Nothing |
| **Caching `findByIdempotencyKey`** | It breaks a correctness guarantee to save a sub-millisecond lookup on a unique index | Nothing |

## Consequences

### Pros

- **There is not a single piece of passenger or payment data in Redis.** It is verifiable by
  inspection: the three keys store a boolean, a `long` and a `long`.
- **The memory budget fits comfortably.** Tens of KB for the catalog,
  hundreds of KB for the totals, ~90 B per version: well below the 30 MB of the
  free tier, even with the full hot set.
- **The cache does not introduce `409`s.** Rule 3 guarantees it by construction, not
  by care: the write path has no way to read the cache.
- **A catalog outage no longer rejects reservations** as long as there is a known
  value, and that is what later became the formal degradation policy
  ([0013](0013-explicit-and-visible-degradation.md)).

### Cons, and accepted

- **The most called endpoint still goes to the database when it changes.** Only the
  `304` case is saved; a `GET` without `If-None-Match`, or for a reservation that changed, hydrates
  the five tables anyway.
- **The listing total can lie for up to 45 seconds.** Saying 1,204 when there
  are 1,205 is acceptable for paging and would not be for anything accounting-related. It is
  documented and it is the reason there is no active invalidation: you cannot
  know which filters a new reservation matches without walking the keys.
- **The listing cache hides a problem that is still there.**
  `idx_reservation_created_at` and `idx_segment_flight_date` are missing; with a growing
  `OFFSET` the listing degrades anyway, because each page is a different key.
  Explicit debt, recorded in the bottlenecks document.
- ***Stale-while-error* can serve data up to 2 h old.** It is the longest window
  in the system and it was accepted because the city catalog changes on a
  monthly basis. [0013](0013-explicit-and-visible-degradation.md) narrowed it
  later: only **positive** entries are served, and the response says so.
- **A lost invalidation leaves a stale `ETag` for up to 60 s.** The process can
  die between the commit and the `DEL`. The damage is self-limited to the TTL and, by rule
  3, it never goes beyond an extra `304`.
