# 09 — Finding bottlenecks for caching

**Stage:** Performance

**Expected output:** Prioritized list of endpoints with the reason for each choice

---

## Role

Act as a performance engineer specialized in caching.

## Context

The flight reservation system exposes the following endpoints:

- `GET /reservations/{id}`
- `GET /reservations`
- `POST /reservations`
- `PUT /reservations/{id}`
- `DELETE /reservations/{id}`

plus the queries to the external flight availability API, all under high concurrency from many users and different frontends.

Persistence is PostgreSQL and reservations use optimistic locking: a stale read can lead to a `409` when modifying.

## Task

Find the bottlenecks that would benefit most from a cache. Include external communication with other applications.

## Constraints

- Free tier of a managed Redis provider, with **limited memory**.
- **Do not cache sensitive** passenger or payment **data**.

## Output format

A prioritized list of endpoints with the reason for each choice.
