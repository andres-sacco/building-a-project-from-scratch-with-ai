# 11 — Security audit (STRIDE)


**Stage:** Security

**Expected output:** Table of threats with their STRIDE category and proposed mitigation

---

## Role

Act as a security specialist applying threat modeling (STRIDE).

## Context

The flight reservation system exposes CRUD endpoints for reservations, consumed by multiple different frontends with many concurrent users; it handles sensitive data such as passenger data and, potentially, payment data.

The backend is Java 21 + Spring Boot with a hexagonal architecture on PostgreSQL. It integrates external services (airport catalog, notifications and, potentially, airlines and a payment gateway) and it still **has no security layer**: there is no authentication or authorization implemented.

## Task

Identify the threats and vulnerabilities of the current design.

## Constraints

- Prioritize by **severity** and **business impact**.

## Output format

Table: threat | STRIDE category | proposed mitigation.
