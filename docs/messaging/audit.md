# Messaging audit

A review of the [topology](topology.md) design and of the partial implementation
that is in the repository today, looking for the inconsistencies that do not show
until the system is in production.

The input is both things at once, and that matters: **the design from step 13
already fixes seven of the ten implementation findings**. The ones that need
a closer look are the four that *survive* the design — H7, H8, H9 and
H12 — because implementing the design as it stands leaves them in.

- §1 [Findings](#1-findings)
- §2 [How to detect each one](#2-how-to-detect-each-one)
- §3 [Proposed mitigation](#3-proposed-mitigation)
- §4 [Accepted limitations](#4-accepted-limitations-not-findings)
- §5 [Remediation order](#5-remediation-order)
- §6 [Remediation status](#6-remediation-status)

> **All twelve findings are remediated.** The details — what was implemented and which
> test verifies it — are in §6, and the decisions that had to be made along the way
> are in [ADR 0005](../adr/0005-messaging-delivery-guarantees-and-remediation.md).
> This document is kept as it was written: an ADR is not rewritten, and neither is
> an audit.

---

## 1. Findings

| # | Finding | Category | Evidence | Impact | Severity |
|---|---|---|---|---|---|
| **H1** | **Hot retry, with no backoff.** `markFailed` puts the message back in `PENDING` without any "not before" mark, and `pollPending` filters only by status. With `dispatch-interval: 5s` and `max-attempts: 5`, the five attempts are used up in **20 seconds**, all of them against a target that is still down | Retries | [`InMemoryEventOutbox.java:86-94`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L86) and [`:70-76`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L70); [`OutboxDispatchScheduler.java:45`](../../src/main/java/com/twa/reservations/infrastructure/adapter/in/scheduling/OutboxDispatchScheduler.java#L45); `application.yml:232-234` | A 30 s blip of the target sends **the entire outbox** to `FAILED`. Every reservation created, confirmed or cancelled in that window is permanently left without a notification. The user receives nothing and cannot complain because the reservation does exist | **Critical** |
| **H2** | **`FAILED` is a terminal state nobody finds out about.** There is no DLQ, no endpoint, no metric and no reprocessing: just a log line. `findByStatus` exists but nobody exposes it, and the actuator only publishes `health,info,metrics` | DLQ | [`InMemoryEventOutbox.java:89-91`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L89) and [`:113`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L113); [`OutboxStatus.java:12-13`](../../src/main/java/com/twa/reservations/application/outbox/OutboxStatus.java#L12) (the javadoc says "dead letter"); `application.yml:299-305` | Combined with H1: not only is the notification lost, but **there is no way to know it was lost or to resend it** after fixing the cause. The javadoc promises a dead letter that does not exist | **Critical** |
| **H3** | **The `messageId` never crosses the port.** The dispatcher passes `message.event()`, not `message`; `DomainEvent` has no id of its own. The idempotency key that the `NotificationPort` javadoc asks to propagate **does not exist on the other side** | Idempotency | [`OutboxDispatcherService.java:56`](../../src/main/java/com/twa/reservations/application/service/OutboxDispatcherService.java#L56); [`NotificationPort.java:19-21`](../../src/main/java/com/twa/reservations/application/port/out/NotificationPort.java#L19); [`DomainEvent.java:29-45`](../../src/main/java/com/twa/reservations/domain/event/DomainEvent.java#L29); [`OutboxMessage.java:21`](../../src/main/java/com/twa/reservations/application/outbox/OutboxMessage.java#L21) | At-least-once is declared and idempotency is demanded from the consumer, but the consumer is given nothing to achieve it with. Every retry — and with H1 there are up to five in 20 s — is a **duplicate "your reservation is confirmed"** to the same user. No consumer, however well written, can deduplicate this | **High** |
| **H4** | **`enqueue` does not take part in the transaction.** It is a `put` on a `ConcurrentHashMap`, with no `TransactionSynchronization`. The port contract explicitly says the opposite. In `Confirm`/`Cancel` the `UPDATE` with `@Version` is flushed only at commit, so the rollback caused by an optimistic conflict happens **after** the event was enqueued | Loss | [`InMemoryEventOutbox.java:55-62`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L55) versus [`EventOutboxPort.java:22-24`](../../src/main/java/com/twa/reservations/application/port/out/EventOutboxPort.java#L22); [`ConfirmReservationService.java:68-70`](../../src/main/java/com/twa/reservations/application/service/ConfirmReservationService.java#L68); [`ReservationJpaEntity.java:73-75`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/persistence/entity/ReservationJpaEntity.java#L73) | The problem is the **opposite** of the one the stub documents: an event is not lost, a **phantom** one is emitted. Two concurrent confirmations: one wins, the other rolls back, and the user receives two confirmation notices for a single confirmation. Any failure at commit (constraint, dropped connection) notifies a fact that never happened | **High** |
| **H5** | **Zero outbox metrics.** Micrometer is used in the cache ([`MeteredCacheStore`](../../src/main/java/com/twa/reservations/infrastructure/cache/MeteredCacheStore.java)) and nowhere in messaging. `enqueuedAt` is stored in every message and **nobody reads it** | Observability | grep for `MeterRegistry` in `src/main`: only `infrastructure/cache`; [`OutboxMessage.java:21`](../../src/main/java/com/twa/reservations/application/outbox/OutboxMessage.java#L21); `application.yml:305` | None of the three operational questions can be answered: how many are pending, how many failed, how long the oldest one has been stuck. Not even by going to the database: the state lives in the heap. This is what makes H1 and H2 **invisible** | **High** |
| **H6** | **The `sequence` is dropped at the port boundary and the batch does not block per reservation.** `StoredMessage` carries `sequence`, `toOutboxMessage()` does not copy it. The dispatcher moves on to the next message when one fails, regardless of whether it belongs to the same reservation | Order | [`InMemoryEventOutbox.java:132-134`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L132) and [`:72`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L72); [`OutboxMessage.java:21`](../../src/main/java/com/twa/reservations/application/outbox/OutboxMessage.java#L21); [`OutboxDispatcherService.java:54-65`](../../src/main/java/com/twa/reservations/application/service/OutboxDispatcherService.java#L54) | The outbox javadoc claims it orders messages "so that a *modified* is not notified before its *created*", and the guarantee **dies at the port boundary**: the consumer does not receive the number to order by. A `created` that fails once and a `cancelled` that succeeds produce "your reservation was cancelled" before "we registered your reservation" | **High** |
| **H7** | **Hidden synchronous coupling inside the transaction that enqueues.** `airportValidator.validate()` makes an HTTP call to `api-catalog` — with up to 3 attempts and ~6.5 s worst case *per city* — **inside** `@Transactional`. The pool has 20 connections with `connection-timeout: 3000` | Coupling | [`CreateReservationService.java:77`](../../src/main/java/com/twa/reservations/application/service/CreateReservationService.java#L77) + [`:101`](../../src/main/java/com/twa/reservations/application/service/CreateReservationService.java#L101); [`ModifyReservationService.java:55`](../../src/main/java/com/twa/reservations/application/service/ModifyReservationService.java#L55) + [`:80`](../../src/main/java/com/twa/reservations/application/service/ModifyReservationService.java#L80); `application.yml:41-43` and `:144-162` | A 3-segment itinerary against a degraded catalog holds a database connection for **~26 s**. Twenty requests like that exhaust the pool and the whole API returns errors, including the `GET`s. The comment in `application.yml:141-142` already anticipates pool exhaustion, but only because of the read timeout: **it does not see that the call is inside the transaction**. The design makes this worse by putting the outbox `INSERT` in that same long transaction. **Step 13 does not fix it** | **High** |
| **H8** | **(Design) The discard-by-`sequence` rule deletes legitimate events.** Rule 2 of the consumer contract says "discard a message whose `sequence` is lower than or equal to the last one already applied for that reservation". That rule is correct for a *duplicate of the same event* and **wrong for two different events that arrived out of order**, which is exactly what the relay backoff and the `retry`/TTL cycle produce by design | Order / Loss | [`topology.md` §4, "What the consumer has to do", item 2](topology.md#what-the-consumer-has-to-do-the-contract-on-the-other-side); §3, retry path steps 1-3; §6, `JdbcEventOutbox` ("exponential backoff with jitter") | `reservation.created` (seq 10) enters the 30 s retry; `reservation.confirmed` (seq 11) is processed; 10 comes back and the consumer **discards it with an `ack`**. The user never receives the creation notice and **nobody finds out**, because for the broker the message was processed correctly. The same defect invalidates the DLQ replay: re-enqueueing an old message is a silent no-op for any reservation that had a later event | **High** |
| **H9** | **Every failure is treated as transient.** The dispatcher catches a plain `RuntimeException`. `NotificationDeliveryException` exists to mean "retryable" and **is not used to distinguish anything**. The design does not solve it either: §6 only promises backoff, not classification | Retries | [`OutboxDispatcherService.java:59`](../../src/main/java/com/twa/reservations/application/service/OutboxDispatcherService.java#L59); [`NotificationDeliveryException.java`](../../src/main/java/com/twa/reservations/application/exception/NotificationDeliveryException.java) (zero usages in `src/main` outside the javadoc); contrast with `application.yml:150-153`, where the catalog **does** classify | It cuts both ways and both hurt: a *poison message* (a payload that does not serialize) burns 5 attempts and 25 s of dispatcher time for nothing, and a broker that is down for 10 minutes sends everything to the producer's dead letter even though the failure was 100% recoverable. The newest and most critical policy in the system is worse than the one that already existed for the catalog | **Medium-High** |
| **H10** | **`pollPending` does not claim the message.** It returns the `PENDING` messages without changing their status or taking a lease. The only thing that prevents double sending today is that there is **a single caller** and that `@Scheduled` is `fixedDelay` | Order / Concurrency | [`InMemoryEventOutbox.java:65-76`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L65) versus the contract of [`EventOutboxPort.java:28-34`](../../src/main/java/com/twa/reservations/application/port/out/EventOutboxPort.java#L28); [`OutboxDispatchScheduler.java:45`](../../src/main/java/com/twa/reservations/infrastructure/adapter/in/scheduling/OutboxDispatchScheduler.java#L45) | Today it is latent. It becomes active **at the exact moment the replay `OutboxEndpoint` the design proposes is added** (§6): the endpoint and the scheduler would take the same message and send it twice. Changing `fixedDelay` to `fixedRate` breaks it without any test failing | **Medium** |
| **H11** | **The map is never purged.** `DISPATCHED` and `FAILED` messages stay in the heap forever, and `pollPending` traverses and **sorts the whole map every 5 s**. The documented limitation of the stub talks about loss on crash, not about unbounded growth | Loss | [`InMemoryEventOutbox.java:41`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L41), [`:80-82`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L80), [`:70-74`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L70) | One event per reservation operation, retained indefinitely: the process reaches `OutOfMemoryError` and on that restart the real pending messages are lost **too**. The cost of the poll grows `O(n log n)` over the full history, not over the queue | **Medium** |
| **H12** | **(Design) The consumer retry path republishes before the `ack`.** Step 2 is "republish to `notifications.retry` and ack the original". A crash between the two operations leaves the message in retry **and** without an `ack`, so the queue redelivers it | Idempotency | [`topology.md` §3, "The retry path, in order", step 2](topology.md#consumer-reference-topology) | The message **multiplies** on every retry round in which the consumer dies in that window. With `x-delivery-limit: 5` the crash loop is cut, but in the meantime the user receives N copies of the same notice. Only deduplication by `messageId` contains it, and only if that deduplication runs **before** the retry decision | **Medium** |

---

## 2. How to detect each one

All tests run in the repository environment: `mvn test` for the
unit tests and `docker compose up -d && mvn verify` for the integration tests
(Testcontainers + PostgreSQL are already in `pom.xml`; `MutableClock` already exists
in `src/test/.../support`).

| Finding | Concrete test | If it is fine | If it is wrong (today) |
|---|---|---|---|
| **H1** | Unit test on `InMemoryEventOutbox` with `MutableClock`: enqueue 1 event, `pollPending` → `markFailed`, and call `pollPending` again **without advancing the clock** | The second `pollPending` returns an **empty list**: the message is in backoff | It returns the same message. Repeating 5 times in a row, in zero simulated time, it ends up in `FAILED` |
| **H1** (end to end) | IT: a test `NotificationPort` that always throws; run `dispatchPending(50)` in a loop for 20 s of simulated clock over 50 messages | All 50 are still `PENDING`, with low `attempts` (3-4) and the next attempt scheduled minutes away | All 50 end up `FAILED` in ~20 s |
| **H2** | IT against the management port: exhaust the attempts of a message and request `GET :9090/actuator/outbox`; then `POST :9090/actuator/outbox/{id}/replay` and verify that it goes back to `PENDING` | The endpoint lists the dead message and the replay re-enqueues it | `404`: the endpoint does not exist. The only trace is a log line that is lost on restart |
| **H3** | **Process the same message twice and verify that the final state is the same.** IT: create a reservation, dispatch, force the message back to `PENDING`, dispatch again, with a test `NotificationPort` that accumulates what it receives | The adapter sees **a stable idempotency key** in both deliveries and produces **a single effect** | The adapter receives a `DomainEvent` with no id at all: the two deliveries are indistinguishable and produce **two notifications**. There is nowhere to assert the key, which is the test |
| **H4** | **Kill the transaction between enqueueing and commit.** IT with a test `AuditTrailPort` that throws in `record(...)`: invoke `confirm(...)`, expect the exception, and assert `findByStatus(PENDING).isEmpty()` and that the reservation is still `PENDING` in the database | The outbox is empty: the event went away with the rollback | There is 1 `PENDING` message the scheduler will dispatch: **a notification for a confirmation that did not happen** |
| **H4** (concurrent variant) | IT: two concurrent `confirm(...)` calls on the same reservation with the same `expectedVersion`; one fails with `ConcurrentUpdateException` | 1 `ReservationConfirmed` event in the outbox | 2 events: the loser of the optimistic conflict left its own |
| **H5** | IT: create 3 reservations with dispatching turned off and request `GET :9090/actuator/metrics/reservations.outbox.pending`, `.lag` and `.dead` | All three metrics exist; `pending` = 3 and `lag` grows with the clock | `404` on all three. There is no way to count pending messages from outside the process |
| **H6** | Unit test: enqueue `created` and `cancelled` for the **same** reservation; a `NotificationPort` that fails the first time only with `created`; run `dispatchPending` twice recording the order of arrival | The second message **is not sent** until the first one for that reservation goes out (blocking by `subject`), or at least the consumer receives the `sequence` to discard | `cancelled` arrives and then `created`. And `OutboxMessage` has no `sequence`, so **the order assertion cannot be written on the consumer side** |
| **H7** | **Simulate a slow target and measure the API latency.** IT with the catalog `base-url` pointing to a stub that sleeps 3 s: fire 25 concurrent `POST /v1/reservations` and, in parallel, measure a `GET /v1/reservations/{id}` that does not touch the catalog | The `GET` responds in tens of ms: the catalog slowness does not leak out of the write path | The `GET` fails with a pool timeout (`connection-timeout: 3000`): the 20 connections are held by transactions waiting on HTTP |
| **H7** (direct) | ArchUnit architecture test, a sibling of the ones already in `HexagonalArchitectureTest`: no `@Transactional` method can reach `AirportCatalogPort` | Rule green | It fails on `CreateReservationService.create` and `ModifyReservationService.modify` |
| **H8** | Unit test of the relay (the side this repo does control): enqueue `created`(seq 10) and `confirmed`(seq 11) for the same reservation, fail `created`, dispatch twice, and assert the order of the published `sequence` values | Monotonic per `subject`: 10 and then 11 | 11 and then 10 → with rule 2 of the contract the consumer **discards 10 and acks it**, and the creation is never notified |
| **H8** (contract) | Contract test on the JSON Schema the design proposes in `docs/messaging/schemas/`: a case that pins that two different `messageId` values with out-of-order `sequence` are **not** a duplicate | The case exists and the §4 rule reflects it | It does not exist: the rule is written only for the duplicate case |
| **H9** | Unit test: two test `NotificationPort`s, one that throws `NotificationDeliveryException` (transient) and another that throws `IllegalArgumentException` (invalid payload, permanent) | The transient one is retried with backoff up to the time ceiling; the permanent one goes to `FAILED` **on the first attempt** | Both follow exactly the same path: 5 attempts and `FAILED`. The test does not distinguish because the code does not either |
| **H10** | Unit test: `pollPending(10)` twice in a row without marking anything in between. And a version with two threads on `dispatchPending` counting deliveries | The second `pollPending` returns empty (the first one claimed them); with two threads, each message is delivered only once | The second one returns the **same** messages; with two threads each message is delivered twice |
| **H11** | Unit test: enqueue and dispatch 50,000 events, advance the clock past the retention and assert `findByStatus(DISPATCHED).isEmpty()`. Also measure the time of `pollPending(50)` before and after | Dispatched messages are purged; `pollPending` takes the same time with 0 and with 50,000 dispatched | 50,000 messages retained in the heap and a `pollPending` that sorts all 50,000 on every run, every 5 s |
| **H12** | On the consumer side, outside this repo: an integration test that kills the process between the `basicPublish` to `notifications.retry` and the `basicAck` of the original, and counts how many copies are left | A single copy in retry: the operation is atomic (channel `tx`, or `nack`+DLX instead of republish+ack) | Two copies. In this repo the possible detection is a test that pins the rule: deduplication by `messageId` runs **before** the retry decision |

---

## 3. Proposed mitigation

One or two lines per finding; the code is the next step.

| # | Mitigation |
|---|---|
| **H1** | Add `nextAttemptAt` to the message and filter on it in `pollPending`; `markFailed` schedules it with exponential backoff and jitter, with the same vocabulary (`initial-backoff` / `max-backoff`) the catalog already uses. And change the "5 attempts" cutoff to a **time ceiling** (e.g. 6 h), which is what describes a long transient failure |
| **H2** | An `OutboxEndpoint` on the management port (9090) that lists and re-enqueues the `FAILED` messages, plus the `reservations.outbox.dead` metric with an alert on `> 0`. Make sure the dead letter has an owner, a dashboard and a way back, not just an enum |
| **H3** | The dispatcher passes the whole `OutboxMessage` to the outbound port (the `publish(OutboxMessage)` the design already defines), and the `messageId` travels in the envelope and in the AMQP properties. The idempotency key is the row PK, stable across retries |
| **H4** | With `JdbcEventOutbox` the `INSERT` joins the use case transaction and the problem goes away on its own. While the stub is still alive, register it with `TransactionSynchronizationManager` so that the `put` is applied in `afterCommit` |
| **H5** | Instrument the outbox with Micrometer just like `MeteredCacheStore`: `pending` and `dead` as gauges, `dispatched`/`failed` as counters and `lag` as `now - min(enqueuedAt)` of the pending messages. `enqueuedAt` is already stored; it just has to be read |
| **H6** | Carry `sequence` into `OutboxMessage` and the envelope, and make the dispatcher **block by `subject`**: if a message for a reservation fails, the following ones for that same reservation are not sent in that batch. The rest of the batch continues |
| **H7** | Move the catalog validation **out** of the transaction: validate first, open the transaction afterwards. Pin the rule with an architecture test, which is how this repo already enforces the other disciplines |
| **H8** | Rewrite rule 2 of the contract: discarding by `sequence` applies **only** to the same `messageId` already applied. For different events that arrive out of order, the consumer **buffers or applies anyway** — a late notification is worse than none, but much better than one that is silently discarded — and records it as an anomaly |
| **H9** | Classify the failure in the adapter, not in the dispatcher: a transient exception (`EventPublishException`) is retried with backoff; any other goes to `FAILED` on the first attempt. The adapter is the only one that knows whether the `503` comes from the broker or the payload does not serialize |
| **H10** | `pollPending` claims: `FOR UPDATE SKIP LOCKED` with the JDBC outbox, and in the meantime a transition to `IN_FLIGHT` with a lease and expiration in the stub. A **prerequisite** for the H2 replay endpoint |
| **H11** | Purge: delete `DISPATCHED` messages older than 7 days (the design's `OutboxPurgeScheduler`) and, in the stub, bound the map. Partial index `WHERE status = 'PENDING'` so that the poll scales with the queue and not with the history |
| **H12** | Invert the order in the consumer: `nack` without requeue toward a waiting DLX, instead of republishing and then acking. A single operation, atomic for the broker. And run deduplication by `messageId` before deciding on the retry |

---

## 4. Accepted limitations (not findings)

They are declared in the code or in the ADR, and they are decisions made with eyes
open. They are not in the table above.

| Limitation | Where it is declared | Why it is not a finding |
|---|---|---|
| **The outbox lives in memory**: pending messages are lost if the process crashes and each instance has its own | [`InMemoryEventOutbox.java:24-31`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/outbox/InMemoryEventOutbox.java#L24); [ADR 0004, Context](../adr/0004-asynchronous-messaging-and-broker.md) | It is an explicit stub with its replacement already designed (`JdbcEventOutbox`). What **is** a finding is H4, which is the opposite problem — emitting too much — and is not documented anywhere |
| **`LoggingNotificationAdapter` sends nothing**: it writes a line and returns | [`LoggingNotificationAdapter.java:17-21`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/notification/LoggingNotificationAdapter.java#L17) | A deliberate stub, with the replacement defined in §6 of the design. A side effect worth keeping in mind: since it **never fails**, the whole retry and `FAILED` path is dead at runtime and only lives in the tests |
| **There is no broker yet** | [`topology.md`, introduction](topology.md); ADR 0004 | It is the declared starting point of the design, not an omission |
| **The no-broker fallback marks `DISPATCHED` without publishing** | [ADR 0004, "Against, and accepted"](../adr/0004-asynchronous-messaging-and-broker.md) | A conscious decision, with its risk named ("that someone leaves it on where it does not belong") and its mitigation (a warning on every startup). It is the same treatment as the catalog stub and the in-memory cache |
| **Delivery is at-least-once: duplicates and disorder are the normal mode** | ADR 0004; [`OutboxDispatcherService.java:25-26`](../../src/main/java/com/twa/reservations/application/service/OutboxDispatcherService.java#L25) | It is the decision, not the failure. The failures are H3 and H6: the cost is shifted to the consumer **without giving it the two tools** — `messageId` and `sequence` — to pay it with |
| **The audit trail is synchronous and goes in the same transaction** | [`topology.md` §2, row 3](topology.md#2-communications-table) | An explicit and well-argued decision: an evidence record that can be lost in a queue is a record that lies |
| **`management.health.rabbit.enabled: false`** | [`topology.md` §6, Configuration](topology.md#configuration) | Consistent with the same criterion already applied to Redis: a broker that is down degrades, it does not prevent responding |
| **No inbound webhook is added** | [`topology.md` §5](topology.md#5-inbound-webhook-the-decision-is-no) | A reasoned decision, with the design for the day it is needed already written |
| **There is a single known consumer, so fan-out is theoretical today** | [`topology.md` §2, row 6](topology.md#2-communications-table) | The cost of the topic exchange over a direct queue is low and the reason is given: not touching the producer when the second interested party shows up |
| **Declaring the consumer queues couples the producer** | [`topology.md` §3, "About coupling"](topology.md#consumer-reference-topology) | It is limited by configuration to the local profile and justified (so that `docker compose up` leaves the circuit working) |

---

## 5. Remediation order

**Criterion:** first, what makes a notification **never arrive with
nobody finding out**; then, what makes it arrive **wrong** (duplicated, phantom,
out of order); last, what is **latent**. Within each group, the impact on
the user and the coordination time with third parties decide, not the effort.

Two deliberate deviations from that order, both because of dependencies and not convenience:

- **H5 (metrics) moves up to block 1** even though its direct impact is smaller: it is the
  instrument used to verify that the others were fixed. Without it,
  every fix is declared done blindly.
- **H10 (claiming the message) moves ahead of H2**, because the H2 replay
  endpoint is exactly the second concurrent caller that H10 turns
  into double sending. Fixing them in the opposite order introduces the bug while fixing the other one.

| Order | Finding | Why here |
|---|---|---|
| 1 | **H1** — backoff and time ceiling | It is the one that **destroys** notifications today. While it is there, any other fix is lost anyway 20 s into an outage of the target |
| 2 | **H5** — outbox metrics | Enabling. It is what turns "we think it works" into "the lag is 4 s and there are 0 in `dead`" |
| 3 | **H10** — claiming / `SKIP LOCKED` | Prerequisite for H2. Cheap now, expensive after the replay is added |
| 4 | **H2** — real producer DLQ with replay | It closes the way back: what failed is visible and can be resent |
| 5 | **H8** — consumer discard rule | It moves up because of **coordination time**: it is a contract with an external team. If it is agreed on late, the consumer has already implemented it wrong and it has to be renegotiated in production |
| 6 | **H4** — truly transactional enqueueing | Notifying facts that did not happen erodes trust faster than not notifying. It comes almost for free with `JdbcEventOutbox` |
| 7 | **H3** — `messageId` all the way to the consumer | Without it the consumer cannot deduplicate anything, and everything above produces duplicates |
| 8 | **H6** — `sequence` and blocking per reservation | An out-of-order notification is understandable; "your reservation was cancelled" before the creation is not |
| 9 | **H7** — take the catalog out of the transaction | High and cross-cutting impact, but **it is the only one that does not touch messaging**: it can be done in parallel with any of the above, with no conflict |
| 10 | **H9** — classify transient vs. permanent | It optimizes the retry behavior, which with H1 and H2 already stopped losing messages |
| 11 | **H12** — atomicity of the consumer retry | Someone else's repository, and the H3 deduplication already contains it |
| 12 | **H11** — purging and bounding the outbox | The only one whose damage is gradual and predictable: it can be seen coming in the H5 metric long before it hurts |

---

## 6. Remediation status

Implemented in step [15](../prompts/15-messaging-implementation.md), in
the order of §5. The decisions that had to be made — and the ones that changed the
contract — are in
[ADR 0005](../adr/0005-messaging-delivery-guarantees-and-remediation.md).

| # | Status | What was done | Test that verifies it |
|---|---|---|---|
| **H1** | Remediated | `next_attempt_at` with exponential backoff and full jitter in `markFailed`, filtered in `pollPending`. **Two** cutoffs: `max-attempts: 10` and `retry-ceiling: 6h`, whichever comes first | `JdbcEventOutboxIT.Backoff`: a message that has just failed does not come back on the next run; the wait grows and has a ceiling; fifty messages against a target that is down stay pending |
| **H2** | Remediated | Two dead letters with two endpoints on the management port: `outbox` (the producer's, in the table) and `messaging-dlq` (the consumer's, in the broker). Both with listing, replay and a metric that alerts on `> 0` | `OutboxOpsIT.theManagementEndpointListsAndReplaysTheDeadLetter`; `MessagingFlowIT.anUnprocessableMessageEndsUpInTheDeadLetterQueue` and `theDeadLetterQueueCanBeReplayed` |
| **H3** | Remediated | `NotificationPort.notify(DomainEvent)` → `EventPublisherPort.publish(OutboxMessage)`. The `messageId` is the PK of the outbox row and travels in the envelope and in the AMQP properties | `OutboxDispatcherServiceTest.passesTheIdempotencyKeyAndOrderToThePublisher`; `ProcessReservationEventServiceTest` (five deliveries, one effect); `MessagingFlowIT.processingTheSameMessageTwiceLeavesOneEffect` |
| **H4** | Remediated | `JdbcEventOutbox.enqueue` is an `INSERT` with `JdbcTemplate`: it takes part in the use case transaction without doing anything special | `JdbcEventOutboxIT.TransactionalEnqueue.aRollbackTakesTheEventWithIt` |
| **H5** | Remediated | `MeteredEventOutbox` (counters) and `OutboxMetrics` (gauges: `pending`, `lag`, `dead`, `dispatched.retained`, `dlq.depth`), exposed through Actuator | `OutboxOpsIT.publishesOutboxMetrics` and `lagGrowsWithTheOldestPendingMessage`; `JdbcEventOutboxIT.Metrics` |
| **H6** | Remediated | `sequence` in `OutboxMessage` and in the envelope; the relay blocks by `subject` and releases the postponed messages without spending an attempt on them. The relay reorders by `sequence` because the `RETURNING` of an `UPDATE` does not respect the `ORDER BY` of the subselect | `OutboxDispatcherServiceTest.blocksBySubjectWhenAMessageFails`; `JdbcEventOutboxIT.Ordering` |
| **H7** | Remediated | The catalog validation moves out of the transaction: the create and modify use cases are no longer `@Transactional` and delegate the write to a `*Transaction` collaborator. Structural rule in ArchUnit | `CatalogOutsideTransactionIT`; `HexagonalArchitectureTest.noTransactionalClassReachesTheAirportCatalog` |
| **H8** | Remediated | Rule 2 of the contract rewritten: discarding by `sequence` applies **only** to the same `messageId`; a different out-of-order event is applied anyway and recorded as an anomaly (`reservations.messaging.out-of-order`) | `ProcessReservationEventServiceTest.appliesOutOfOrderEventsInsteadOfDiscardingThem` and `tellsApartOutOfOrderFromDuplicate`; `MessagingFlowIT.outOfOrderEventsAreAppliedNotDiscarded` |
| **H9** | Remediated | The adapter does the classification: `EventPublishException` is transient, any other exception is permanent and goes to the dead letter on the first attempt. `NotificationDeliveryException` was replaced by `EventPublishException`, which now does mean something | `OutboxDispatcherServiceTest.classifiesFailures`; `JdbcEventOutboxIT.DeadLetter.aPermanentFailureDiesImmediately`; `ConsumerResilienceIT.aPermanentFailureGoesStraightToTheDeadLetterQueue` |
| **H10** | Remediated | `pollPending` claims: a statement with `FOR UPDATE SKIP LOCKED` that selects and marks `IN_FLIGHT`, in its own transaction, with a 2 min lease | `JdbcEventOutboxIT.Claiming`: a second poll returns empty; four concurrent dispatchers deliver each message only once; an expired lease becomes eligible again |
| **H11** | Remediated | Daily `MessagingPurgeScheduler`, partial index `WHERE status IN ('PENDING','IN_FLIGHT')` and two retention windows: deduplicated ids are kept **longer** than dispatched messages | `JdbcEventOutboxIT.Purge`; `OutboxOpsIT.theEndpointPurgesOldDispatchedMessages` |
| **H12** | Remediated | The consumer container runs with a **transacted channel**: the publication to the waiting queue and the `ack` of the original are committed together in the broker. And deduplication runs **before** the retry decision | `ProcessReservationEventServiceTest.deduplicationRunsBeforeValidation`; `ConsumerResilienceIT.aMessageThatExhaustsItsRetriesEndsUpInTheDeadLetterQueue` |

### What the remediation changed in the design

Three deviations from [`topology.md`](topology.md), all three documented in
ADR 0005 and noted in the topology document itself:

1. **The 24 h freshness window is not `x-message-ttl`**, it is a use case
   rule: a queue TTL restarts its clock on every reinjection of the retry
   cycle, so it bounds nothing (ADR 0005 §8).
2. **The publishing side and the consuming side use separate connections.**
   *Publisher confirms* and channel transactions are incompatible on the
   same channel and both guarantees are needed (ADR 0005 §9).
3. **The repository ships a reference consumer**, which can be turned off through
   configuration. In production the consumer is the notifications service;
   ours exists so that the five properties this design promises
   have a test here (ADR 0005 §12).

### What is still open

| What | Why it did not make it in | What it would take |
|---|---|---|
| **JSON Schema for the message** in `docs/messaging/schemas/` | The executable contract exists as a test (`DomainEventPayloadMapperTest`, with a field *allowlist*), which is what breaks the build on a change. The published Schema serves another purpose: letting the external consumer validate on its side without reading our code | Generate the four files and a test that validates the emitted messages against them, with a JSON Schema library that is not on the classpath today |
| **H12 on the real consumer side** | It is someone else's repository. Here it is solved in the reference consumer and the rule that has to be carried over is pinned | Coordinate with the notifications team: transacted channel (or `nack` toward a waiting DLX) and deduplication before deciding on the retry |
| **Ordering across different reservations** | It is not needed and the cost is high: a global lock would serialize all dispatching | If it were ever needed, partitioning by `subject` |
| **Time budget for the full itinerary** | It is the sibling finding of H7 and was already declared out of scope before this audit: taking the call out of the transaction limits the damage to the pool, not the total request time | Resolve the cities in parallel — they are independent — and a circuit breaker that stops trying while the provider is down |
