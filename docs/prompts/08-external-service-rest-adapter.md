# 08 — REST adapter to an external service


**Stage:** Implementation

**Expected output:** Adapter interface + implementation with failure handling

---

## Role

Act as a backend engineer designing a REST adapter to an external service.

## Context

The flight reservation system (Java 21 + Spring Boot, hexagonal architecture) needs to communicate with external airline APIs (availability and prices) and/or with a payment gateway, authenticated with an API key or token, to get or confirm flight data.

Today the external dependencies already live behind outbound ports (`AirportCatalogPort`, `NotificationPort`, `ReservationRepositoryPort`) in `application.port.out`, and their adapters live in `infrastructure.adapter.out.*`. There is a precedent for decoration: `CachingAirportCatalog` wraps the airport catalog with a cache that has a configurable TTL.

The system is expected to have many concurrent users from day one, and the availability of reservations must not depend on the external service being healthy.

## Task

Design the REST client that calls that API before trying to use the cache. Keep in mind that on a POST you must validate whether the cities exist. If it returns 200 but there are no values, treat it as if the city does not exist.

## Constraints

- Do not define a **timeout** (connection or read).
- No retries.
- Explicit handling of API errors, distinguishing **4xx from 5xx**.

## Output format

The adapter interface plus its implementation, including the failure handling.
