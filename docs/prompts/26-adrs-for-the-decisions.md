# 26 — ADRs for the project's decisions

**Stage:** Documentation

**Expected output:** One ADR document per decision, in Markdown, with the updated index

---

## Role

Act as a software architect documenting technical decisions.

## Context

An ADR (*Architecture Decision Record*) is a short, immutable document that records a key architectural decision: why a technology was adopted or discarded, what benefits it brings, and what technical debt and risks were accepted in exchange. It lives in the Git repository, next to the code, so that the "why" is not lost when the people who made the decision are gone.

The flight reservation system is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in, port/out, service, query, outbox, audit, notification, exception
└── infrastructure  # adapter/in/rest, adapter/in/messaging, adapter/in/scheduling, adapter/in/ops,
                    # adapter/out/persistence, adapter/out/airport, adapter/out/messaging,
                    # adapter/out/outbox, adapter/out/inbox, adapter/out/audit,
                    # cache, config, jdbc, logging, security
```

**The format is already set** in [`docs/adr/README.md`](../adr/README.md): Michael Nygard's, with the file name `NNNN-descriptive-slug.md`, sequential four-digit numbering, and the sections **Title**, **Context**, **Decision** and **Consequences**, plus the status and date metadata. The convention also says that an ADR is **never deleted or rewritten**: if a decision changes, a new one is created that supersedes it and the status of the previous one is updated; and when an ADR came from a prompt, the file in [`docs/prompts/`](README.md) is linked.

**What is already written:**

| ADR | Decision | Source prompt |
|---|---|---|
| [0003](../adr/0003-authentication-authorization-and-sensitive-data.md) | Authentication, per-resource authorization and sensitive data | [12](12-security-remediation.md) |
| [0004](../adr/0004-asynchronous-messaging-and-broker.md) | Asynchronous messaging: events over RabbitMQ with an outbox in PostgreSQL | [13](13-events-and-queues-topology.md) |
| [0005](../adr/0005-messaging-delivery-guarantees-and-remediation.md) | Delivery guarantees: idempotency, two dead letters and classified retries | [15](15-messaging-implementation.md) |

**What is decided in the code but has no ADR.** The index starts at 0003: **numbers 0001 and 0002 are free and the decisions that belong to them are not documented**. The full path of the project, prompt by prompt, is the input material:

- **Architecture**: hexagonal instead of layers, in a single module separated by packages ([02](02-layers-vs-hexagonal-comparison.md), [03](03-hexagonal-project-skeleton.md)). The rule is guarded by `HexagonalArchitectureTest` with ArchUnit.
- **Data model**: 3NF on PostgreSQL with Flyway, `ddl-auto: validate`, optimistic locking exposed as `ETag`/`If-Match` ([04](04-3nf-data-model.md), [05](05-persistence-and-domain.md)).
- **API contract**: OpenAPI 3.0 generated from the code with springdoc and versioned in `docs/api/openapi.yaml`, guarded by `OpenApiContractTest`; Swagger UI and the document turned off by default ([06](06-openapi-contract.md), [07](07-inbound-rest-adapter.md)).
- **Integration with the external catalog**: timeouts per provider, retries only on the idempotent `GET`, explicit classification of transient and permanent failures ([08](08-external-service-rest-adapter.md)).
- **Cache**: Redis as an optional distributed cache with an in-memory fallback, two TTLs (positive and negative) and *stale-while-error* ([09](09-cache-bottlenecks.md), [10](10-cache-implementation.md)).
- **Resilience**: circuit breaker, bounded retries and fallback per dependency ([16](16-resilience-design.md), [18](18-resilience-implementation.md)).
- **Observability**: structured logging, metrics catalog, traceability through `correlationId` and alerts ([19](19-observability-design.md), [21](21-observability-implementation.md)).
- **Deployment**: multi-stage image with an unprivileged user and a CI/CD pipeline with versioned deployment ([22](22-multi-stage-dockerfile.md), [24](24-ci-cd-pipeline.md)).

There are also working documents that are **input** for the ADRs and do not replace them: [`docs/security/threat-model.md`](../security/threat-model.md), [`docs/performance/cache-bottlenecks.md`](../performance/cache-bottlenecks.md), [`docs/messaging/topology.md`](../messaging/topology.md) and [`docs/messaging/audit.md`](../messaging/audit.md).

## Task

Write an ADR for each relevant decision of the project that does not have one yet.

1. **Inventory the decisions** by going through the prompts, the design documents and the code. Separate the ones that are **architectural decisions** —they change the shape of the system, they are expensive to reverse, someone is going to ask why— from the ones that are **implementation details**, which do not get an ADR.
2. **Assign the numbering**: use the free numbers `0001` and `0002` for the earliest decisions (the architecture and the data model) and continue sequentially from `0006` for the rest, respecting the real chronological order in which they were made.
3. **Write each ADR** with the four sections of the format. In the **Context**, the problem and the forces at play at that moment, not the solution. In the **Decision**, what was done, in the present tense and without conditionals.
4. **Record the discarded alternatives** in each ADR: which ones were evaluated, why they were set aside and under which condition they would be back on the table. A decision without discarded alternatives cannot be revisited later.
5. **Write the consequences in both directions**: what got better and what got worse. Technical debt and accepted risks are explicit, by name. Each consequence must be **concrete and verifiable**: say where it shows, in which file, in which metric or in which test.
6. **Link the traceability** of each ADR: the source prompt, the design or audit documents that fed it, the ADRs it relates to, and the test or file that guards the decision, when there is one.
7. **Review the ADRs already written** (0003, 0004 and 0005) to verify that the new ones do not contradict them, and update the status of any that has been superseded by a later decision.
8. **Update the index** in [`docs/adr/README.md`](../adr/README.md) with all the new rows.

## Constraints

- **Standard format, no exceptions**: Title, Context, Decision and Consequences, plus the status, date and source prompt metadata that the existing ADRs already use.
- **One ADR, one decision.** If a document needs the word "also" to hook in a new topic, it is two ADRs.
- **Short**: an ADR can be read in a few minutes. The long detail lives in the design documents and is linked from here.
- **Document what was really decided**, not what would have been right to decide. If a decision was made because of a constraint of the context —the free tier, time, a provider limitation—, that is part of the context and gets written down.
- **No vague consequences.** "Improves maintainability" is not a consequence: you have to say what can be done now that could not be done before, or what becomes more expensive from now on.
- **No contradictions between ADRs.** If a new decision changes an earlier one, say explicitly which one and update the status of the superseded one; the old one is not rewritten.
- **Immutability**: ADRs already published are not edited retroactively, except to correct their status or add the link to the one that supersedes them.
- **No sensitive data**: no ADR carries credentials, keys or real secret values. Development placeholders are named as such.
- **In English**, with the same tone as the existing ADRs.

## Output format

1. **Decision inventory table**: decision | does it get an ADR? | assigned number | source prompt and documents | reason if it does not.
2. **A complete ADR document per decision**, in Markdown, with its file name, ready to save in `docs/adr/`.
3. **Consolidated discarded alternatives table**: ADR | alternative | why it was discarded | what would put it back on the table.
4. **Updated index** of `docs/adr/README.md`.
5. **Relationships between ADRs**: which ones complement each other, which ones supersede another and which ones had their status changed.
