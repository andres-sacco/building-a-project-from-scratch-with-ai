# 14 — Messaging audit: idempotency, dead letter and retries

**Stage:** Review

**Expected output:** Table of findings with risk, evidence, how to detect it and mitigation

---

## Role

Act as a reviewer of event-driven systems, focused on the failures that stay invisible until the system is in production.

## Context

The flight reservation system (Java 21 + Spring Boot 3.5, hexagonal architecture, PostgreSQL + Redis) has a newly designed messaging topology and a partial implementation already in the repository.

**What is in the code today:**

- `domain/event`: sealed interface `DomainEvent` with `reservation.created`, `reservation.confirmed`, `reservation.modified` and `reservation.cancelled`.
- `application/port/out/EventOutboxPort`: `enqueue` in the same transaction as the reservation; `pollPending`, `markDispatched`, `markFailed`.
- `application/service/OutboxDispatcherService`: takes a batch, sends the messages one by one, catches the exception of each message so the batch is not interrupted, and declares **at-least-once** delivery.
- `infrastructure/adapter/in/scheduling/OutboxDispatchScheduler`: `@Scheduled` every 5s, batch of 50, can be turned off by a property.
- `infrastructure/adapter/out/outbox/InMemoryEventOutbox`: **in-memory** outbox, with `maxAttempts = 5` and a `FAILED` state that is described as a dead letter.
- `infrastructure/adapter/out/notification/LoggingNotificationAdapter`: a stub that only writes to the log; the `NotificationPort` documents that the same event can arrive more than once and suggests propagating the id as an idempotency key.

**What the previous step provides:** the topology designed in [13 — Events and queues topology](13-events-and-queues-topology.md): queues and topics, publishers, consumers and message contracts.

The input of this prompt is **both things**: the design and the code that only half implements it today.

## Task

Audit the design and the implementation looking for the inconsistencies that go unnoticed in a normal review. At a minimum:

1. **Idempotency**: what happens if the same message is processed twice? Identify each consumer that is not idempotent and what exactly it breaks (duplicate notification, double business effect, inflated counter).
2. **Dead-letter queue**: is there a real DLQ, or only a terminal state that nobody finds out about? Who looks at the messages that exhausted their attempts, and how are they reprocessed after the cause is fixed?
3. **Retries**: is there a limit? Is there a backoff, or are retries fired immediately against a target that is already down? What distinguishes a transient failure from a permanent one, and is a message that can never be processed (*poison message*) retried?
4. **Hidden synchronous coupling**: is there any point where the producer ends up waiting for the consumer's response, or where a consumer outage affects the latency or availability of the API?
5. **Message loss**: at what exact point of the path can a message disappear without anyone noticing (a process that goes down, a transaction that does not include the enqueue, an ack before processing)?
6. **Ordering and concurrency**: what happens if `reservation.modified` arrives before `reservation.created`, or if two dispatcher instances take the same message?
7. **Observability**: can you tell, without going into the database, how many messages are pending, how many failed and how long the oldest one has been stuck?

For **each finding**, in addition to the problem, define **how to detect it concretely** —a test that can be run, not a visual inspection—. For example, and without being limited to this:

- reprocess the same message twice and verify that the final state is the same,
- verify that a dead-letter queue is configured and that a message that exhausts its attempts actually ends up there,
- simulate a consumer outage and observe what happens to the queue, to the API latency and to memory consumption,
- kill the process between the reservation commit and the send, and verify that the notification still goes out.

## Constraints

- **Only findings with evidence**: each one must point to a file and a line of the repository, or to a concrete point of the design. No generic textbook risks.
- Distinguish **a real failure** from **an accepted and documented limitation** (the in-memory outbox, for example, is declared as a deliberate stub): the latter is listed separately, not as a finding.
- Prioritize by **impact on the user and the business**, not by how easy it is to fix.
- Do not propose the solution code yet: this step identifies and orders; the remediation is the next step.
- The detection tests must be able to run in the repository's environment (`compose.yaml` + `mvn verify`), without paid infrastructure.

## Output format

1. **Findings table**: # | finding | category (idempotency / DLQ / retries / coupling / loss / ordering / observability) | evidence (file:line or design point) | impact | severity.
2. **Detection table**: finding | concrete test that exposes it | expected result if it is right | expected result if it is wrong.
3. **Proposed mitigation** per finding, in one or two lines, without writing the code.
4. **Accepted limitations**, listed separately with the reason why they are not findings.
5. **Suggested remediation order**, with the criterion used to order it.
