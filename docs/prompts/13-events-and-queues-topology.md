# 13 — Designing the topology of events, queues and webhooks

**Stage:** Architectural decision

**Expected output:** Messaging topology: list of queues/topics with their publisher, their consumer and the contract of each message

---

## Role

Act as a distributed systems architect.

## Context

The flight reservation system is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in (use cases + commands), port/out, service, query, outbox, audit
└── infrastructure  # adapter/in/rest, adapter/in/scheduling,
                    # adapter/out/persistence, adapter/out/airport,
                    # adapter/out/notification, adapter/out/outbox, adapter/out/audit,
                    # cache, config, security, logging
```

Up to this point **all of the system's communication is synchronous over HTTP**, with a single partial exception:

- **Inbound:** a REST API (`/v1/reservations`: creation, reads, modification, confirmation and cancellation) consumed by several frontends with many concurrent users. Authenticated with JWT, with optimistic locking exposed as `ETag`/`If-Match`.
- **Outbound to PostgreSQL** (Flyway, JPA) and to **Redis** as an optional distributed cache.
- **Outbound to an external city catalog** (`api-catalog`) over REST, with timeouts, retries only on the idempotent `GET`, and a cache with *stale-while-error*.
- **Outbound to an external notification system**, which is the part that is already asynchronous: there is an early **transactional outbox**.

The current state of that asynchronous piece, which is the starting point of this design:

- `domain/event` defines a sealed interface `DomainEvent` with four business facts: `reservation.created`, `reservation.confirmed`, `reservation.modified`, `reservation.cancelled`. Each event carries `reservationId`, `userId`, `occurredAt`, `eventType` and an `ItinerarySummary`; it identifies the recipient by internal id and **not** by their email, which is data owned by the notification system.
- `application/port/out/EventOutboxPort` stores the events (`enqueue`) in the same transaction as the reservation and picks them up for dispatch (`pollPending`, `markDispatched`, `markFailed`).
- `application/port/out/NotificationPort` sends them out. No use case calls it directly.
- `application/service/OutboxDispatcherService` is the dispatcher: it takes a batch and sends the messages one by one; an isolated failure does not stop the batch. Delivery is declared **at-least-once**.
- `infrastructure/adapter/in/scheduling/OutboxDispatchScheduler` triggers it every 5s (`reservations.outbox.dispatch-interval`, `batch-size: 50`, `max-attempts: 5`).
- `infrastructure/adapter/out/outbox/InMemoryEventOutbox` is an **in-memory stub**: pending messages are lost if the process goes down, and each instance has its own.
- `infrastructure/adapter/out/notification/LoggingNotificationAdapter` is another **stub**: it only writes to the log.
- `OutboxStatus` already includes `FAILED` as "retries exhausted, requires intervention (dead letter)", but **there is no real dead-letter queue**: a message in `FAILED` simply stops moving.

The local infrastructure is `compose.yaml`: PostgreSQL 17, Redis 7 and the `api-catalog` with its MySQL. **There is no messaging broker.**

## Task

Design the system's messaging topology: what is communicated asynchronously, with which mechanism and under which contract.

1. List the **participants** in the communication —the reservation service, the notification service, the catalog, and any other that the design justifies— and what each one needs to know about the other.
2. For each communication, choose the **mechanism** and justify why that one and not another:
   - **event** (something happened and it is published for whoever is interested, without knowing who is listening),
   - **queue** (work assigned to a known consumer, which waits even if the consumer is down),
   - **webhook** (a third party calls one of our URLs when something happens on their side),
   - or a **synchronous call**, when the response is part of the user's operation.
3. Define the **queues and topics**: name, who publishes, who consumes, what delivery guarantee it has and what happens to message ordering.
4. Define the **contract of each message**: envelope (message id, type, version, `occurredAt`, correlation key), payload, and how the schema evolves without breaking existing consumers.
5. Decide whether an **inbound webhook** has a place in this system (for example, a payment provider or the notification system itself confirming delivery). If it does, design it as an inbound adapter with its authentication; if it does not, say so explicitly and explain why.
6. Define how the **current outbound path** changes: what happens to the in-memory outbox, to the scheduler-based dispatcher and to the `NotificationPort`; what is kept and what is replaced.

## Constraints

- **Free tier**: the broker must exist in a free tier or run in the repository's `compose.yaml`. Nothing that requires a paid plan to run the project locally.
- **Minimize coupling**: the producer does not wait for a response from the consumer and does not know it exists. If the design needs the producer to know who consumes, it has to be justified.
- Messaging is **infrastructure**: `domain` and `application` cannot import the broker client. The domain events already exist and do not change shape because of the chosen transport.
- **The application must keep starting and the tests must keep running without the broker available**, just as it starts today without Redis and without the external catalog.
- **No sensitive data in the messages**: no passenger document, no email, no payment data. The event identifies by internal id.
- Delivery is **at-least-once**: the design has to assume duplicate and out-of-order messages, not assume that the broker prevents them.
- Consistency with what was already decided: non-idempotent operations are not retried, timeouts are declared per provider, and a dependency that is down degrades the service instead of taking it down.

## Output format

1. **Communications table**: source | target | what is communicated | chosen mechanism | why that one.
2. **List of queues and topics created**: name | publisher | consumer(s) | delivery guarantee | ordering | retention.
3. **Message contract** per event type: envelope and payload, with a JSON example.
4. **What changes in the current code**: pieces that are kept, replaced or added, by package.
