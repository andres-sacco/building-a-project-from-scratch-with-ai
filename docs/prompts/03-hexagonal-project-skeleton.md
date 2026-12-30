# 03 — Project skeleton (Java 21 + Spring Boot, Hexagonal)

**Stage:** Implementation

**Expected output:** Maven project that can be imported into an IDE

---

## Role

Act as a Senior Architect who is creating a web application.

## Context

I am building a flight reservation system (backend) that lets users create, read, update and delete/cancel reservations. The system must be consumed by multiple different frontends (web, mobile, and potentially external partners through the API), so the business logic must be centralized and decoupled from the presentation — exposed as an API (REST) that any client can consume without knowing internal details.

The core domain is the reservation, which is associated with a flight, a passenger and dates. Before creating or updating a reservation, the system must validate that the origin and destination airports exist (against our own master data or an external provider; this decision is still open). In addition, every relevant operation on a reservation (creation, update, cancellation) must notify an external notification system, which is a separate service that we do not want to depend on synchronously (so that a failure in that system does not affect the availability of reservations).

The system is expected to have many concurrent users from day one; these are real concerns, not hypothetical ones.

## Task

1. Create a project with Java (version 21) and Spring Boot using hexagonal architecture.
2. Create the corresponding unit tests.
3. Validate that the application works.

## Constraints

- Do not create the endpoints.
- Do not create the database access.
- Do not create security.
- Only build the general skeleton so it can be modified later.
- Include unit tests for all the logic you create.

## Output format

A Maven project to be imported into an IDE.
