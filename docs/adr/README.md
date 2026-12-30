# Architecture Decision Records (ADR)

Architecture decisions of the flight reservations system.

The big picture —who the system talks to and which containers it is made
of— is in [`docs/architecture/c4.md`](../architecture/c4.md).

Each ADR documents a significant decision, its context and its consequences. The format follows Michael Nygard's:

```markdown
# NNNN — Decision title

- **Status:** Proposed | Accepted | Rejected | Superseded by [NNNN](...)
- **Date:** YYYY-MM-DD

## Context

## Decision

## Consequences
```

## Conventions

- **File name:** `NNNN-descriptive-slug.md` (4-digit, sequential numbering).
- An ADR is never deleted or rewritten: if a decision changes, a new one is created to supersede it and the status of the old one is updated.
- When an ADR came from a prompt, link the corresponding file in [`docs/prompts/`](../prompts/README.md).

## Index

| # | Decision | Status | Source prompt |
|---|----------|--------|---------------|
| [0001](0001-hexagonal-architecture-in-a-single-module.md) | Hexagonal architecture in a single module, with package separation | Accepted | [02 — Layers vs. Hexagonal](../prompts/02-layers-vs-hexagonal-comparison.md) |
| [0002](0002-relational-3nf-model-in-postgresql.md) | Relational model normalized to 3NF on PostgreSQL | Accepted | [04 — 3NF data model](../prompts/04-3nf-data-model.md) |
| [0003](0003-authentication-authorization-and-sensitive-data.md) | Authentication, per-resource authorization and sensitive data | Accepted | [12 — Security remediation](../prompts/12-security-remediation.md) |
| [0004](0004-asynchronous-messaging-and-broker.md) | Asynchronous messaging: events over RabbitMQ with an outbox in PostgreSQL | Accepted | [13 — Events and queues topology](../prompts/13-events-and-queues-topology.md) |
| [0005](0005-messaging-delivery-guarantees-and-remediation.md) | Messaging delivery guarantees: idempotency, two dead letters and classified retries | Accepted | [15 — Messaging implementation](../prompts/15-messaging-implementation.md) |
| [0006](0006-flyway-owns-the-schema.md) | Flyway owns the schema and Hibernate only validates it | Accepted | [05 — Persistence and domain](../prompts/05-persistence-and-domain.md) |
| [0007](0007-openapi-contract-generated-from-code.md) | The OpenAPI contract is generated from the code and versioned in the repository | Accepted | [06 — API contract](../prompts/06-openapi-contract.md) |
| [0008](0008-optimistic-concurrency-and-idempotency-in-the-protocol.md) | Optimistic concurrency and idempotency are expressed in the HTTP protocol | Accepted | [07 — Inbound REST adapter](../prompts/07-inbound-rest-adapter.md) |
| [0009](0009-integration-with-the-external-catalog.md) | The city catalog is integrated behind a port, with explicit failure classification | Accepted * | [08 — REST adapter to an external service](../prompts/08-external-service-rest-adapter.md) |
| [0010](0010-optional-distributed-cache-with-in-memory-fallback.md) | The cache is distributed, optional and lives in decorators | Accepted * | [10 — Cache implementation](../prompts/10-cache-implementation.md) |
| [0011](0011-cache-scope.md) | What is cached: only data without PII, with positive and negative TTL | Accepted * | [09 — Cache bottlenecks](../prompts/09-cache-bottlenecks.md) |
| [0012](0012-circuit-breakers-and-failure-classification.md) | Circuit breakers on three dependencies, with a shared failure classification | Accepted | [16 — Resilience design](../prompts/16-resilience-design.md) |
| [0013](0013-explicit-and-visible-degradation.md) | When a dependency is missing, the system degrades and says so | Accepted | [16 — Resilience design](../prompts/16-resilience-design.md) |
| [0014](0014-request-latency-budget.md) | The request has a time budget, and every ceiling is declared | Accepted | [16 — Resilience design](../prompts/16-resilience-design.md) |
| [0015](0015-structured-json-logging.md) | JSON logs, with the same format in every environment | Accepted | [19 — Observability design](../prompts/19-observability-design.md) |
| [0016](0016-bounded-cardinality-metrics-and-alerts.md) | Bounded-cardinality metrics and six alerts versioned in the repository | Accepted | [19 — Observability design](../prompts/19-observability-design.md) |
| [0017](0017-distributed-tracing-with-limited-scope.md) | Distributed tracing, with a small and explicit scope | Accepted | [19 — Observability design](../prompts/19-observability-design.md) |
| [0018](0018-multi-stage-container-image.md) | Multi-stage, layered, unprivileged container image | Accepted | [22 — Multi-stage Dockerfile](../prompts/22-multi-stage-dockerfile.md) |
| [0019](0019-ci-pipeline-publishing-a-versioned-image.md) | CI pipeline that tests, measures and publishes an identifiable image — and does not deploy | Accepted | [24 — CI pipeline](../prompts/24-ci-cd-pipeline.md) |

All the alternatives evaluated and discarded, with the condition that would
reopen each one, are indexed in
[`discarded-alternatives.md`](discarded-alternatives.md).

\* **Accepted, with one point narrowed by a later decision.** None is
superseded: the decision still stands, and what changed is named in the
header of the ADR itself and in the one that narrowed it.

| ADR | What was narrowed | Narrowed by |
|---|---|---|
| [0009](0009-integration-with-the-external-catalog.md) | The timeout and retry values (the failure classification did not change) | [0012](0012-circuit-breakers-and-failure-classification.md), [0014](0014-request-latency-budget.md) |
| [0010](0010-optional-distributed-cache-with-in-memory-fallback.md) | Which keys use the in-memory fallback on the hot path | [0012](0012-circuit-breakers-and-failure-classification.md) |
| [0011](0011-cache-scope.md) | *Stale-while-error* serves only positive entries | [0013](0013-explicit-and-visible-degradation.md) |

## About the numbering

ADRs **0001, 0002 and 0006 to 0019** were written retroactively on
2026-09-25, by going through [`docs/prompts/`](../prompts/README.md), the
design documents and the code. **Their number reflects the chronological order
in which the decision was made, not the order in which the document was
written**: that is why 0001 and 0002 —architecture and data model, the two
earliest decisions— take the numbers that were left free, and why 0006 (which
follows 0002 in time) has a number after 0005.

ADRs 0003, 0004 and 0005 already existed and **were not touched**: none of them
was superseded by a later decision. Where a new decision recalibrated a value
that one of them cites —the outbox `max-attempts`, which went from 10 to 80—
the new ADR says so; the old one is not rewritten.
