# 0002 — Relational model normalized to 3NF on PostgreSQL

- **Status:** Accepted — two of its constraints were revised by [0003](0003-authentication-authorization-and-sensitive-data.md)
- **Date:** 2026-09-25
- **Source prompt:** [04 — Data model normalized to 3NF](../prompts/04-3nf-data-model.md)
- **Implemented in:** [05 — Persistence and domain](../prompts/05-persistence-and-domain.md)
- **Guarded by:** `src/main/resources/db/migration/V1__initial_schema.sql`, `ReservationPersistenceAdapterIT`

> Written retroactively on 2026-09-25. The number reflects the order in which the
> decision was made, not the order in which the document was written.

## Context

The domain had five entities and one relationship that was not obvious: **segments
repeat across itineraries**. The EZE→MAD flight on a Tuesday is the same flight
for everyone who books it, and the itinerary is an ordered sequence of those
flights with its own price. A reservation has one itinerary, N passengers and
belongs to a single user.

The numbers of the problem were small and known: up to 100,000 records per
entity. What was not small was concurrency: **the system had to support
concurrent writes without creating duplicate reservations**, and from day one,
not as a hypothetical concern.

The domain model that existed at that point (Reservation, Flight, Passenger, Seat)
did not match any of these entities: it was the skeleton from
[0001](0001-hexagonal-architecture-in-a-single-module.md) with placeholder names.

## Decision

**Seven tables in PostgreSQL, normalized to 3NF, with uniqueness and concurrency
handled by database constraints and not by code.**

```
app_user ──< reservation >── itinerary ──< itinerary_segment >── segment
               │                             (leg_order)
               └──< reservation_passenger >── passenger
```

The four decisions that carry the weight:

1. **The segment is a shared entity**, with
   `UNIQUE (origin, destination, airline, flight_date)`. Two itineraries that go
   through the same flight point to the same row. This is what avoids having to
   propagate a flight's schedule change to N copies.
2. **The itinerary order lives in the join table**, not in the segment:
   `itinerary_segment` has `PRIMARY KEY (itinerary_id, leg_order)`. The same
   flight can be the first leg of one itinerary and the second of another.
3. **The price belongs to the itinerary**, not to the reservation or the segment.
   It depends on the full combination of legs, which is the definition of a
   functional dependency on the itinerary key: putting it anywhere else is what
   breaks 3NF.
4. **Both concurrency guarantees come from the database**:
   `UNIQUE (idempotency_key)` on `reservation` —two simultaneous creations with the same
   key produce a single reservation, and the loser gets a uniqueness violation,
   not a second reservation— and a `version` column for optimistic locking. No
   `SELECT ... FOR UPDATE` and no application locks: with two instances, an
   in-memory lock is not a lock.

**PostgreSQL and not another engine.** Relational because the model is relational
and because the two guarantees above are declarative constraints; PostgreSQL
specifically because it runs in `compose.yaml` without a paid plan, it has a free
tier on several managed providers, and because the pieces that came later —the
outbox with `FOR UPDATE SKIP LOCKED` ([0004](0004-asynchronous-messaging-and-broker.md))
and the *append-only* audit trigger
([0003](0003-authentication-authorization-and-sensitive-data.md))— rely on
primitives that were already there.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Denormalizing the itinerary** (storing the segments as JSON in the reservation) | Fewer joins and fewer tables, but every reservation would have its own copy of the flight and a schedule correction would be a bulk `UPDATE` with `jsonb`. With 100k records the join is not the problem | The itinerary becoming an immutable historical snapshot —the day we need to keep what the customer bought even if the flight changes—; then both forms coexist, one does not replace the other |
| **Pessimistic locking (`SELECT … FOR UPDATE`)** | It serializes the clients that read and write the same reservation, which in practice are the holder and nobody else. Real conflicts are rare; paying for a lock on every write for the rare case is backwards | Measured contention on a single row, which does not exist today: a reservation is touched by its owner |
| **A document database (MongoDB)** | The reservation would be read as a single document, but the shared segment and the uniqueness of the idempotency key across documents have to be written by hand. The guarantee that mattered most was precisely the one a declarative constraint gives for free | The model no longer having relationships that matter and the volume growing two orders of magnitude |
| **Natural key on `passenger`** (`UNIQUE (document_number)`) | **It was adopted and then reverted.** It deduplicated passengers across reservations, and in doing so turned creation into an oracle: by sending someone else's document, the `201` returned the real name of its holder. It was removed by [0003](0003-authentication-authorization-and-sensitive-data.md) (V2, T-06) | Identity reconciliation is still desirable **as an internal process**, never as an observable effect of creation |

## Consequences

### Pros

- **Two simultaneous creations with the same `Idempotency-Key` produce a single
  reservation**, and the guarantee does not depend on the code getting the order of
  operations right: a unique index provides it. `ReservationPersistenceAdapterIT`
  exercises it against a real PostgreSQL with Testcontainers.
- **A modification based on a stale read fails instead of overwriting.** The
  `version` column is what later allowed the conflict to be exposed to the client as
  `ETag`/`If-Match` ([0008](0008-optimistic-concurrency-and-idempotency-in-the-protocol.md))
  instead of resolving it with a silent *last write wins*.
- **Correcting a flight's schedule is a one-row `UPDATE`**, and it is reflected
  in every itinerary that includes it.
- **The schema documents its own rules.** `CHECK (origin <> destination)`,
  `CHECK (price >= 0)` and `CHECK (status IN (…))` are in the DDL with a
  `COMMENT ON CONSTRAINT` that explains what each one is for.

### Cons, and accepted

- **Reading a full reservation takes five tables.** `GET /v1/reservations/{id}`
  hydrates `reservation → itinerary → itinerary_segment → segment` plus
  `reservation_passenger → passenger`. It is expensive in hydration, not in lookup, and it
  is what led to caching the **version** and not the body
  ([0011](0011-cache-scope.md)).
- **The listing pays for the join twice**, once for the page and once for the
  `count`, and it sorts by a column without an index. It is recorded as debt in
  [`docs/performance/cache-bottlenecks.md`](../performance/cache-bottlenecks.md)
  §P1: `idx_reservation_created_at (created_at DESC, id DESC)` and
  `idx_segment_flight_date` are missing. Caching the total hides the symptom, not
  the problem, and that is stated there.
- **Optimistic locking moves the conflict to the client.** A `409` is not a
  system error: it is work the frontend has to know how to redo. If the
  client does not re-read and retry, the user sees an error and does not understand
  why.
- **The model does not version the itinerary.** If a segment changes schedule,
  reservations already created change with it: there is no record of what the
  customer bought. It is a known limitation and the only alternative is the
  denormalization discarded above.
- **The `BIGSERIAL`s are sequential and ended up exposed in the API.** In the
  model it is the right thing; at the HTTP edge it turned out to be enumerable, and
  [0003](0003-authentication-authorization-and-sensitive-data.md) had to close it
  with per-resource authorization. The ids are still sequential: the defense is
  authorization, not the opacity of the identifier.
