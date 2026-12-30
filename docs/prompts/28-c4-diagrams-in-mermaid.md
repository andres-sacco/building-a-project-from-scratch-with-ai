# 28 — C4 Context and Container diagrams in Mermaid

**Stage:** Documentation

**Expected output:** Two Mermaid code blocks, one per diagram, ready to paste into a viewer

---

## Role

Act as a software architect generating C4 diagrams in Mermaid syntax.

## Context

Simon Brown's **C4 model** describes a system in hierarchical levels of abstraction —Context, Containers, Components and Code—, designed to communicate without ambiguity. Its standardized structure is easy to write in a markup language like Mermaid, so the diagram can live versioned next to the code instead of in a separate tool.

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

**The actors and systems around the reservation system:**

- **End users** (passengers) through several **frontends**, with many concurrent users, who consume the REST API `/v1/reservations` authenticated with **JWT** (creation, reads, listing, modification, confirmation and cancellation, with optimistic locking exposed as `ETag`/`If-Match`).
- **Identity provider (IdP)**: issues the tokens and publishes the JWKS that this service queries to validate them (`JWT_JWK_SET_URI`, `JWT_ISSUER`, `JWT_AUDIENCE`). Locally it is replaced by development HMAC tokens.
- **City catalog** (`api-catalog`): an external system queried over REST on every `POST` and `PUT` to validate the itinerary codes, with its own timeouts, retries on the `GET` and *stale-while-error*.
- **Notification system**: the consumer of the business facts this system publishes. Nobody calls it synchronously.
- **Operations**: consumes Actuator on its own port (`9090`, not published to the outside) for probes, metrics and the `outbox` and `messaging-dlq` endpoints.

**The system's containers, as they are today:**

- The **reservation application** (Spring Boot, port `8080`): a single process that contains the REST API, the use cases, the outbox relay through `@Scheduled` and the reference messaging consumer.
- **PostgreSQL 17**: reservations, users, audit, the `outbox_message` table and the deduplication inbox. The schema is governed by **Flyway**.
- **Redis 7**: **optional** distributed cache, with an in-memory fallback inside the process. Its outage degrades to the origin.
- **RabbitMQ 4**: the `reservations.events` topic exchange to which the relay publishes the four business facts (`reservation.created`, `confirmed`, `modified`, `cancelled`), with a wait queue and two dead letters.
- The `compose.yaml` starts those three plus the `api-catalog` with its own **MySQL**.

**The decisions the diagram has to reflect** are recorded in [`docs/adr/`](../adr/README.md) —[0003](../adr/0003-authentication-authorization-and-sensitive-data.md), [0004](../adr/0004-asynchronous-messaging-and-broker.md), [0005](../adr/0005-messaging-delivery-guarantees-and-remediation.md) and the ones written in [26](26-adrs-for-the-decisions.md)— and in the topology in [`docs/messaging/topology.md`](../messaging/topology.md).

**Today there is no diagram in the repository**: there is not a single Mermaid block or architecture image in `docs/`.

## Task

1. **List first, draw later**: build the table of elements —people, external systems and containers— and the table of relationships, with their description and their technology. That table is the source of the diagram and what later lets you verify it.
2. **Context diagram (C1)**: the reservation system as a box, with the people and the external systems that interact with it, and what it exchanges with each one. No internal detail.
3. **Container diagram (C2)**: the deployable units of the system —the application, PostgreSQL, Redis, RabbitMQ— with the technology of each one and the protocols of each relationship. The external systems from C1 are kept, with the same names.
4. **Label each relationship** with what travels and over which protocol: `HTTPS/JSON`, `JDBC`, `RESP`, `AMQP`. An arrow without a label communicates nothing.
5. **Mark what is optional and what degrades**: Redis and the broker are dependencies the system does not need in order to respond, and that has to be visible or stated in the diagram, because it is one of the central decisions of the system.
6. **Show the real direction of each relationship**: the outbox relay **publishes** to the broker and the consumer **receives** from it; this system calls the catalog and not the other way around; the IdP calls nobody, its JWKS is queried.
7. **Verify the syntax**: both blocks must render without errors in a Mermaid viewer before they are considered valid.
8. **Keep them versioned** in `docs/` as Markdown with the Mermaid blocks embedded, linked from the repository's `README.md` and from the ADRs that document the decisions the diagram shows.

## Constraints

- **Valid Mermaid syntax**, using `C4Context` for the first one and `C4Container` for the second. It must render as is, with no touch-ups.
- **Consistent names between the two diagrams and with the rest of the documentation**: an element that has one name in C1 cannot have a different name in C2, or a different name from the one used by the ADRs, the messaging topology and the code.
- **C2 cannot contradict C1**: every external system from the context appears in the containers diagram with the same name and the same role, and no new outward relationships appear that C1 does not show.
- **Only what exists.** No planned containers, no services that will be split out in the future, and no pieces the code does not have. If something is an intention, it stays out of the diagram.
- **One level per diagram**: the context diagram does not show databases or brokers, and the container diagram does not go down to classes or packages.
- **Readable without extra context**: someone who does not know the project must be able to understand what the system does and who it talks to by reading only the diagram and its labels.
- **No sensitive data**: no real production URL, no internal host name, no credentials.
- **In English**, with the same vocabulary as the ADRs and the existing documentation.

## Output format

1. **Elements table**: name | type (person / external system / container) | technology | responsibility | level where it appears (C1, C2 or both).
2. **Relationships table**: source | target | what travels | protocol | is it optional or does it degrade? | level where it appears.
3. **Mermaid block for the Context diagram (C1)**, ready to paste into a viewer.
4. **Mermaid block for the Container diagram (C2)**, ready to paste into a viewer.
5. **Diagram notes**: what the drawing cannot say and is needed to read it (what degrades, what is optional, what guarantee the messaging has).
6. **Where they are stored**: path of the files in `docs/` and where they are linked from.
