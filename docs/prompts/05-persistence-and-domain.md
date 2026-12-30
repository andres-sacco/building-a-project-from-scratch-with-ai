# 05 — Domain alignment and persistence layer

**Stage:** Implementation

**Expected output:** Updated domain, JPA entities, mappers, persistence adapter and versioned migration

---

## Role

Act as a Java/Spring Boot backend developer focused on persistence and hexagonal architecture, building on the 3NF data model that was already designed.

## Context

There is already a Maven/Spring Boot project with a lightweight Hexagonal architecture (a single module, separated by packages: `domain.model`, `domain.port.in`, `domain.port.out`, `domain.service`, `adapter.in.rest` (empty), `adapter.out.persistence`, `adapter.out.notification`, `adapter.out.airport`, `config`).

The current domain model (Reservation, Flight, Passenger, Seat) is out of date: we already defined a data model normalized to 3NF with the entities User, Reservation, Itinerary (with price/currency), Segment (shared across itineraries), Passenger (first name/last name/date of birth, N:M with Reservation through `reservation_passenger`), and `itinerary_segment` as a join table with an order. That data model does not match the current domain classes 1:1.

## Task

1. Adjust the domain model so it reflects the entities and relationships of the data model already defined, updating the ports only if strictly necessary.
2. Generate the corresponding JPA entities.
3. Generate the mappers between domain entities and JPA entities.
4. Implement the persistence adapter(s) that replace the current in-memory stub, respecting the outbound ports.
5. Generate the migration script equivalent to the DDL already designed.
6. Generate a Docker Compose file that lets you run the database without installing it.
7. Update the unit tests wherever necessary.

## Constraints

- Relational engine (PostgreSQL).
- Up to 100k records per entity.
- Concurrent writes without duplicate reservations (take advantage of the `UNIQUE` constraints and the optimistic locking already defined in the DDL).
- Use Spring Data JPA.
- JPA entities must not leak outside `adapter.out.persistence` (the domain never imports `jakarta.persistence.*`).
- Do not create REST exposure DTOs yet (there are no endpoints).
- Migrations are versioned (`src/main/resources/db/migration`), not a standalone script.

## Output format

A list of files to create or modify, grouped by package, with the full content of each one (updated domain classes, JPA entities, mappers, persistence adapter and the migration file).
