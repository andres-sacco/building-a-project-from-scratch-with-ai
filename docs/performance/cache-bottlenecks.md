# Bottlenecks that are cache candidates

> Output of step [09 — Bottlenecks for caching](../prompts/09-cache-bottlenecks.md).
> Input of step [10 — Cache implementation](../prompts/10-cache-implementation.md).

Analysis done on the code of this repository, not on the problem statement: the costs
per request come from reading the adapters, the queries and the schema.

---

## 1. Real cost of each endpoint

| Endpoint | PostgreSQL queries | External HTTP calls | Notes |
|---|---|---|---|
| `GET /v1/reservations/{id}` | 1 (`@EntityGraph`: reservation + user + itinerary + segments + passengers) | 0 | Lookup by PK, but it hydrates 5 tables |
| `GET /v1/reservations` | **3** (`count`, `findPageOfIds`, `findAllByIdIn`) | 0 | The first two join reservation → itinerary → itinerary_segment → segment |
| `POST /v1/reservations` | 1 + (1–2 per segment) + (1–2 per passenger) + inserts | **2 per segment** | Catalog calls dominate latency |
| `PUT /v1/reservations/{id}` | 1 read + segment resolution + write | **2 per segment** | Same validation cost as creation |
| `DELETE /v1/reservations/{id}` | 1 read + 1 write | 0 | The cheapest; it does not validate airports |

Two facts in the code that shape everything that follows:

- **`RestCityCatalogClient` defines no timeouts and does not retry** (explicit decision, documented
  in the class itself). A slow catalog leaves the reservation request that triggered it hanging.
- **`spring.datasource.hikari.maximum-pool-size: 20`** with virtual threads enabled: thousands
  of concurrent requests compete for 20 connections with `connection-timeout: 3000`. The
  mechanism by which the cache helps is not only saving query latency — it is **freeing
  pool connections**, which is the truly scarce resource under concurrency.

### Sensitive data, endpoint by endpoint

`PassengerResponse` exposes `firstName`, `lastName`, `birthDate` and `documentNumber`.
Any full representation of a reservation —individual or inside a page— carries
the document and date of birth of natural persons. The constraint of not caching sensitive
data **rules out caching the response bodies of the three read endpoints**.
What follows works around that constraint: metadata and scalars are cached, not
representations.

---

## 2. Prioritized list

### P0 — External city catalog (behind `POST` and `PUT`)

**What it is:** `GET /city/{code}` of `api-catalog`, invoked by `AirportExistenceValidator`
once for each airport in the itinerary (origin and destination of each segment).

**Why it tops the list:**

1. It is the **only network dependency in the request path**, and the only one without timeout or
   retry. It is the point of failure that turns a provider degradation into hanging
   reservations.
2. A round-trip itinerary with a stopover is 8 sequential HTTP calls per reservation.
3. The data is **almost static**: the city catalog changes monthly, not
   per request.
4. **Negligible memory cost**: they are booleans indexed by a 3-letter code.
   A few hundred entries, in the order of tens of KB. It is the best
   benefit/memory ratio in the whole list, which is exactly what matters on a free tier.
5. **Zero sensitive data**: an IATA code and a boolean.
6. The provider answers **429** when we saturate it (`RestCityCatalogClient` already
   classifies it as a transient failure). A shared cache is also protection against
   rate limiting.

**What changes compared to today:** `CachingAirportCatalog` already exists, but it is a
**process-local** `ConcurrentHashMap`. With N instances there are N cold caches: every deploy
and every scale-out triggers a stampede against the catalog right when the system is most
fragile. Moving that decorator to Redis makes it shared and able to survive restarts,
**without touching `CatalogAirportCatalog` or the use case**: it is exactly the replacement the
decorator was designed to allow.

- **Key:** `catalog:city:{CODE}` · **Value:** boolean
- **TTL:** 30 m for positives (the current one), shorter —5 m— for negatives: a code that
  does not exist today may be added, and the cost of being wrong is rejecting a valid reservation.
- **Invalidation:** only by TTL. There is no event that signals the catalog changed.
- **Recommended extra:** *stale-while-error* — if the catalog returns 5xx/429/timeout,
  serve the last known value even if it is expired. It turns a provider outage into
  a silent degradation instead of rejected reservations.

---

### P1 — `GET /v1/reservations` (list), only the `count`

**Why it is second:** it is the most expensive endpoint in the system. Three queries per request,
two of them with the `reservation → itinerary → itinerary_segment → segment` join filtering
`leg_order = 0`. Without filters, the `count` walks the entire reservations table with a nested loop
per row. And it is the endpoint the frontends call on every screen load, with the
same default filters over and over.

**What to cache and what not:**

- ✅ **The `count(criteria)` scalar**. It is the expensive half of the request, it is a `long`, and it
  contains no personal data. The key is the filter tuple, **normalized and without
  `page`/`size`/`sort`** — the total does not depend on pagination, so the 5 pages a
  user goes through share a single entry.
- ❌ **The page bodies.** Two independent reasons, each one sufficient:
  explosive cardinality (filters × page × size × sort) against limited memory,
  and **PII of all the passengers of up to 100 reservations per entry**.

- **Key:** `rsv:count:{hash(userEmail, statuses, departureFrom, departureTo)}` · **Value:** `long`
- **TTL:** 30–60 s. The total of a pagination is a hint for the UI, not a business
  invariant: saying 1,204 when there are 1,205 breaks nothing, and a short TTL makes
  any active invalidation unnecessary.
- **Invalidation:** none, by TTL. Invalidating on write would require knowing which filters
  a new reservation matches — impossible without walking the keys.
- **Memory:** ~100 B per filter combination alive within the TTL window. In the order of
  hundreds of KB.

> **Honest warning:** here the cache hides a problem worth fixing anyway. There is no
> index on `reservation(created_at)` —which is the default order— nor on
> `segment(flight_date)`, which is the other sortable and filterable field. With a growing `OFFSET`
> the list degrades without the cache preventing it, because each page combination is a
> different key. Before caching more of this endpoint: add
> `idx_reservation_created_at (created_at DESC, id DESC)` and `idx_segment_flight_date`.

---

### P2 — `GET /v1/reservations/{id}`, only the version (`ETag`)

**Why it is third and not first:** it is the most called endpoint —every frontend
refreshes the reservation the user is looking at—, but its query is a lookup by primary
key: expensive in hydration (5 tables), not in search. And its body is exactly what
the constraint forbids caching.

**The move:** do not cache the body, **cache the version number**. The controller already emits
an `ETag` with the aggregate version. With the version in Redis, a request with a matching
`If-None-Match` is answered with **`304 Not Modified` with one `GET` to Redis**, without touching PostgreSQL,
without hydrating five tables and without serializing a single piece of passenger data.

- **Key:** `rsv:ver:{id}` · **Value:** `long` (the version)
- **Memory:** ~90 B per entry. Even with 100k hot reservations it is ~9 MB, within a
  typical 30 MB free tier — and with TTL only the real hot set lives there.
- **Sensitivity:** an integer. There is nothing to protect.
- **Benefit:** it saves the query *and* the payload. On a list the user leaves open
  with polling, most refreshes are 304.

**Invalidation — and the interaction with optimistic locking.** This is the point where a
badly built cache produces exactly the `409` the system wants to avoid:

> If the cached version went stale (it says `7`, the real one is `8`), a client with
> `If-None-Match: "7"` receives `304`, keeps its old representation, and on the `PUT` sends
> `If-Match: "7"` → **avoidable 409**. It is worse than not caching.

Three rules that close it:

1. **The write deletes the key, it does not update it.** `create`, `modify`, `cancel` and `confirm`
   do `DEL rsv:ver:{id}` after the commit. A `DEL` is idempotent and safe against partial
   failures; a `SET` with a wrong value sticks until the TTL.
2. **Short TTL anyway (60 s)**, as a safety net: if an invalidation is lost
   —process down between the commit and the `DEL`—, the damage is limited to one minute instead
   of being permanent.
3. **The write path never reads from the cache.** `ModifyReservationService`,
   `CancelReservationService` and `ConfirmReservationService` keep reading with
   `reservationRepository.findById()` inside their transaction, against PostgreSQL. The cache
   is used only to answer `If-None-Match`. With that, the worst case of a stale
   entry is **a `200` with a fresh body instead of a `304`** — a saving is lost,
   no conflict is produced.

**Design consequence:** because of this rule, the decorator **cannot sit on
`ReservationRepositoryPort`**, which reads and writes use alike. The cached version
has to hang off the read path only.

---

### P3 — `PUT` and `DELETE`: not cached, but they take part

They are writes: there is nothing to cache in them. Their role in this design is twofold:

- The `PUT` **benefits from P0**: it validates airports with the same `AirportExistenceValidator`
  as creation, so it inherits all the savings of the cached catalog.
- Both **are responsible for invalidating** `rsv:ver:{id}` (P2).

The `DELETE` is today the cheapest endpoint in the system and needs nothing.

---

## 3. What we decided NOT to cache

| Candidate | Why not |
|---|---|
| Body of `GET /{id}` and of the list pages | They carry passengers' `documentNumber` and `birthDate`: the constraint flatly forbids it |
| List pages (ids included) | Cardinality filters × page × size × sort against limited memory; low hit rate |
| `findByIdempotencyKey` of the `POST` | It is already a hit on a unique index, sub-millisecond. And caching the negative would break idempotency: two simultaneous creations with the same key could both see "does not exist". The correctness risk is not worth the saving |
| Users (`app_user` by email) | Resolved once per creation, by unique index. Besides, first and last name are personal data |
| Segments and passengers resolved on write | They are part of a write transaction; caching them introduces stale reads inside the commit |
| Outbox and notifications | They are already outside the request path: they run in the scheduler |

---

## 4. What a cache does not fix

To keep the priority in context, these three points have a better
cost/benefit ratio than any entry in the list above and do not require Redis:

1. **Timeouts in the catalog client** (`spring.http.client`). Without a read timeout, the cache
   lowers the *number* of exposed calls but does not bound the damage of the one that does go out.
2. **Missing indexes**: `reservation(created_at DESC, id DESC)` and `segment(flight_date)`.
3. **`Cache-Control: private, no-store`** on reservation responses. Since the bodies
   carry PII, a shared proxy or a CDN must be explicitly prevented from storing them.
   It goes in the same direction as the decision to cache only the `ETag` on the server side.

---

## 5. Summary

| # | Point | What is cached | Key | TTL | Invalidation | Memory |
|---|---|---|---|---|---|---|
| P0 | External catalog (`POST`/`PUT`) | Whether the city exists | `catalog:city:{CODE}` | 30 m / 5 m (neg.) | TTL only | ~tens of KB |
| P1 | `GET /reservations` | The filter `count` | `rsv:count:{hash(filters)}` | 30–60 s | TTL only | ~hundreds of KB |
| P2 | `GET /reservations/{id}` | The version, for `304` | `rsv:ver:{id}` | 60 s | Post-commit `DEL` on every write | ~90 B × hot set |
| — | `PUT` / `DELETE` | Nothing | — | — | They invalidate P2 | — |

Estimated total well below the 30 MB of a free tier, and without a single piece of passenger
or payment data in Redis.
