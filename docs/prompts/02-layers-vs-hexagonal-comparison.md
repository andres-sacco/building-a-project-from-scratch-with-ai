# 02 — Comparison: Layered vs. Hexagonal architecture

**Stage:** Architectural decision

**Expected output:** Comparison table with a justified recommendation

---

## Role

Act as a Senior Architect evaluating trade-offs, not giving a single closed answer.

## Context

I am building a flight reservation system (backend) that lets users create, read, update and delete/cancel reservations. The system must be consumed by multiple different frontends (web, mobile, and potentially external partners through the API), so the business logic must be centralized and decoupled from the presentation — exposed as an API (REST) that any client can consume without knowing internal details.

The core domain is the reservation, which is associated with a flight, a passenger and dates. Before creating or updating a reservation, the system must validate that the origin and destination airports exist (against our own master data or an external provider; this decision is still open). In addition, every relevant operation on a reservation (creation, update, cancellation) must notify an external notification system, which is a separate service that we do not want to depend on synchronously (so that a failure in that system does not affect the availability of reservations).

The system is expected to have many concurrent users from day one; these are real concerns, not hypothetical ones.

## Task

Compare a Layered architecture vs. a Hexagonal architecture for this project.

## Constraints

Use explicit criteria:

- Testability
- Coupling
- Maintenance cost
- Team learning curve

## Output format

A comparison table with a justified recommendation, not an essay.
