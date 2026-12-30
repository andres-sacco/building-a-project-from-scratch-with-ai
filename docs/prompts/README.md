# Prompts

Chronological record of the prompts used to design and build the flight reservation system.

Each file documents **one prompt** with its full structure (Role / Context / Task / Constraints / Output format), so that the AI-assisted design process is auditable and reproducible.

## Index

| # | Prompt | Stage | Expected output |
|---|--------|-------|-----------------|
| 01 | [Requirements extraction](01-requirements-extraction.md) | Analysis | Table of functional and non-functional requirements |
| 02 | [Layers vs. Hexagonal](02-layers-vs-hexagonal-comparison.md) | Architectural decision | Comparison table + recommendation |
| 03 | [Project skeleton](03-hexagonal-project-skeleton.md) | Implementation | Maven project (Java 21 + Spring Boot) |
| 04 | [3NF data model](04-3nf-data-model.md) | Modeling | Described ERD + DDL script |
| 05 | [Persistence and domain](05-persistence-and-domain.md) | Implementation | Updated domain, JPA, mappers, adapter, migration |
| 06 | [API contract (OpenAPI)](06-openapi-contract.md) | API design | OpenAPI 3.0 specification in YAML |
| 07 | [Inbound REST adapter](07-inbound-rest-adapter.md) | Implementation | Controllers, DTOs, mappers, error handling and tests |
| 08 | [REST adapter to an external service](08-external-service-rest-adapter.md) | Implementation | Interface + implementation with failure handling |
| 09 | [Bottlenecks for caching](09-cache-bottlenecks.md) | Performance | Prioritized list of endpoints to cache |
| 10 | [Cache implementation](10-cache-implementation.md) | Implementation | Cache at the prioritized points + invalidation and tests |
| 11 | [Security audit (STRIDE)](11-stride-security-audit.md) | Security | Threat / STRIDE / mitigation table |
| 12 | [Security remediation](12-security-remediation.md) | Implementation | Mitigations in the code + traceability matrix |
| 13 | [Events and queues topology](13-events-and-queues-topology.md) | Architectural decision | Queues/topics with publisher, consumer and contract |
| 14 | [Messaging audit](14-messaging-audit.md) | Review | Findings table + how to detect each one |
| 15 | [Messaging implementation](15-messaging-implementation.md) | Implementation | Durable outbox, broker, idempotent consumer and DLQ |
| 16 | [Resilience design](16-resilience-design.md) | Architectural decision | Circuit breaker, retries and fallback per dependency |
| 17 | [Resilience audit](17-resilience-audit.md) | Review | Findings table + latency budget |
| 18 | [Resilience implementation](18-resilience-implementation.md) | Implementation | Circuits, fallbacks and bounded retries with metrics |
| 19 | [Observability design](19-observability-design.md) | Architectural decision | Log schema, levels, metrics, traces and alerts |
| 20 | [Observability audit](20-observability-audit.md) | Review | Findings table + traceability map |
| 21 | [Observability implementation](21-observability-implementation.md) | Implementation | JSON logs, request metrics, traceability and alerts |
| 22 | [Multi-stage Dockerfile](22-multi-stage-dockerfile.md) | Implementation | Commented Dockerfile + `.dockerignore` |
| 23 | [Image audit](23-image-audit.md) | Review | Findings table + image measurement |
| 24 | [CI pipeline: testing, quality, security and image publishing](24-ci-cd-pipeline.md) | Implementation | Complete GitHub Actions workflow |
| 25 | [Pipeline audit: tests that do not run, gates that do not stop anything and metrics that lie](25-pipeline-audit.md) | Review | Findings table + time measurement |
| 26 | [ADRs for the decisions](26-adrs-for-the-decisions.md) | Documentation | One ADR per decision + updated index |
| 27 | [ADRs audit](27-adrs-audit.md) | Review | Consistency matrix + verification against the code |
| 28 | [C4 diagrams in Mermaid](28-c4-diagrams-in-mermaid.md) | Documentation | Mermaid blocks for Context and Containers |
| 29 | [C4 diagrams audit](29-c4-diagrams-audit.md) | Review | Findings table + comparison against the system |

## Conventions

- **File name:** `NN-descriptive-slug.md`, numbered in execution order.
- **Internal structure:** every prompt keeps the five sections (Role, Context, Task, Constraints, Output format). The context is repeated in each prompt on purpose: each one must be able to run on its own in a new session.
- **Traceability:** if a prompt led to an architectural decision, the corresponding ADR in `docs/adr/` is linked from the _Notes_ section.
- **Immutability:** prompts are not edited retroactively. If one has to be reworded, a new file is added with the next number and it references the previous one.

## Relationship with the rest of the repository

```
.
├── docs/
│   ├── prompts/   <- this directory: prompts used in the process
│   ├── adr/       <- architecture decisions (Architecture Decision Records)
│   └── api/       <- how the API contract is generated and what verifies it
└── ...            <- source code (Maven project)
                   #  the OpenAPI contract is generated from the code with
                   #  springdoc and published at /v3/api-docs
```
