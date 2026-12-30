# 15 — Implementing messaging: durable outbox, broker and idempotent consumer

**Stage:** Implementation

**Expected output:** Messaging adapters in the code, with idempotency, dead-letter queue, bounded retries and tests

---

## Role

Act as a Java/Spring Boot backend developer with experience in event-driven systems, implementing the topology already designed and fixing the findings of the previous audit.

## Context

There is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in, port/out, service, query, outbox, audit, exception
└── infrastructure  # adapter/in/rest, adapter/in/scheduling,
                    # adapter/out/persistence, adapter/out/airport,
                    # adapter/out/notification, adapter/out/outbox, adapter/out/audit,
                    # cache, config, security, logging
```

The REST API (`/v1/reservations`) is authenticated with JWT, uses optimistic locking with `ETag`/`If-Match`, persists to PostgreSQL with Flyway and caches in Redis with an in-memory fallback. The external city catalog is consumed over REST with its own timeouts, retries only on the `GET`, and *stale-while-error*. The `compose.yaml` starts PostgreSQL 17, Redis 7 and the `api-catalog`.

**The asynchronous path that already exists**, which this step takes to its final form:

- `domain/event`: sealed `DomainEvent` with `reservation.created`, `reservation.confirmed`, `reservation.modified`, `reservation.cancelled`. They identify the recipient by internal `userId`, never by email.
- `application/port/out/EventOutboxPort` (transactional `enqueue`, `pollPending`, `markDispatched`, `markFailed`) and `application/port/out/NotificationPort` (`notify`, documented as at-least-once).
- `application/service/OutboxDispatcherService`: dispatches in batches; an isolated failure does not stop the batch.
- `infrastructure/adapter/in/scheduling/OutboxDispatchScheduler`: `@Scheduled` every 5s, batch of 50, `max-attempts: 5`, can be turned off with `reservations.outbox.dispatch-enabled=false` (which is what the tests do).
- `infrastructure/adapter/out/outbox/InMemoryEventOutbox`: **in-memory stub**; it is lost on restart and each instance has its own.
- `infrastructure/adapter/out/notification/LoggingNotificationAdapter`: a **stub** that only writes to the log.
- `OutboxStatus.FAILED` is described as a dead letter, but **there is no real DLQ**.

The inputs of this prompt are the **topology designed** in [13](13-events-and-queues-topology.md) and the **prioritized findings table** from [14](14-messaging-audit.md). That material says *what* has to be built and *what* is wrong today; this step takes it to the code.

## Task

1. **Durable outbox**: replace `InMemoryEventOutbox` with an implementation on PostgreSQL with its Flyway migration (`outbox_message`), written in the same transaction as the reservation. `pollPending` must allow several instances to dispatch in parallel without delivering the same message twice (`SELECT ... FOR UPDATE SKIP LOCKED`).
2. **Outbound adapter to the broker**: implement the publisher of the chosen topology as an adapter in `infrastructure/adapter/out`, behind a port. Add the broker to `compose.yaml` with its configuration through environment variables.
3. **Inbound consumer adapter**: implement the consumption as an adapter in `infrastructure/adapter/in`, delegating to a use case in `application`. The consumer must not contain business logic.
4. **Idempotency**: implement deduplication on the consumer side with the key defined in the contract (message id or business key), with its storage and its retention window. Processing the same message twice must leave exactly the same state.
5. **Real dead-letter queue**: a message that exhausts its attempts goes to a DLQ, not to a state that nobody finds out about. Define and implement how it is inspected and how it is reprocessed after the cause is fixed.
6. **Bounded retries with backoff**: a limit on attempts, exponential wait with jitter, and an explicit distinction between a transient failure (it is retried) and a permanent one (it goes straight to the DLQ and is not retried).
7. **Observability**: expose through Actuator/Micrometer the pending messages, the age of the oldest one, the dispatched ones, the failed ones and the size of the DLQ. Without this there is no way to find out that the queue got stuck.
8. **Tests**, one per audit finding: the same message processed twice does not duplicate effects; a message that exhausts its attempts ends up in the DLQ; a consumer outage does not affect the API latency; a process that dies between the commit and the send does not lose the notification; two concurrent dispatchers do not deliver the same message.

## Constraints

- **Respect the priority order of the findings table**: first what impacts the user most, not what is easiest to implement.
- **Free tier**: the broker runs in `compose.yaml` or in a free tier. Nothing that requires a paid plan to run the project.
- **Messaging is infrastructure**: `domain` and `application` do not import the broker client or its annotations. The ports do not change their signatures because of the chosen transport, and the domain events are not polluted with the message envelope.
- `HexagonalArchitectureTest` (ArchUnit) must stay green; if needed, add the rule that prevents the broker from leaking inward.
- **The application must keep starting and the tests must keep running without the broker available**, just as it starts today without Redis and without the external catalog: the real publisher is enabled by configuration and there is a local fallback.
- **A broker that is down must not take down the service**: events pile up in the outbox and are dispatched when it comes back; the API responds just the same.
- **The producer does not wait for the consumer.** If some part of the flow needs the response, say so and justify why that communication is not asynchronous.
- **No sensitive data in the messages or in the DLQ**: no passenger document, no email, no payment data. The same applies to the consumer's logs, which today go through PII masking.
- Consistency with what was already decided: timeouts declared per provider, retries only on idempotent operations, and degradation instead of propagating the error.
- The existing tests must keep passing; if any of them no longer makes sense under the new scheme, adapt it and justify the change.

## Output format

1. **Traceability table**: audit finding | implemented mitigation | affected files | test that verifies it.
2. **List of files to create or modify**, grouped by package, with the full content of each one (Flyway migration, outbox adapter, publisher, consumer, deduplication, configuration, properties, `compose.yaml`, tests, ADR).
3. **Final topology table**: queue/topic | publisher | consumer | guarantee | associated DLQ | idempotency key.
4. **Findings not remediated in this step**, with the reason and what would be needed to revisit them.
5. **Verification commands**: how to start the broker, how to run the build and the tests, and how to reproduce by hand the double-processing test and the consumer outage test.
