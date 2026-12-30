# 0004 — Asynchronous messaging: events over RabbitMQ with an outbox in PostgreSQL

- **Status:** Accepted
- **Date:** 2026-09-23
- **Source prompt:** [13 — Events and queues topology](../prompts/13-events-and-queues-topology.md)
- **Full design:** [`docs/messaging/topology.md`](../messaging/topology.md)
- **Audit:** [`docs/messaging/audit.md`](../messaging/audit.md)
- **Shown in:** [C4 context and container diagrams](../architecture/c4.md)

## Context

All communication in the system is synchronous HTTP except for one half-built
piece: the outbox toward the external notification system. Today the outbox
lives in the heap (`InMemoryEventOutbox`), so pending entries are lost if the
process goes down and each instance has its own; sending is a log line
(`LoggingNotificationAdapter`); and `OutboxStatus.FAILED` documents a
dead-letter queue that does not exist: a message that exhausts its retries
simply stops moving and nobody finds out.

There is no broker in `compose.yaml`. We have to choose one —or decide to have
none— knowing that any option has to start in the repository
without a paid plan, that `domain` and `application` cannot import its client, and
that the application has to keep starting when it is not available.

## Decision

**The four business facts are published as events to a RabbitMQ *topic exchange*,
with the transactional outbox moved to a PostgreSQL table.**

1. **Mechanism: event, not queue.** The relay publishes to `reservations.events`
   (topic exchange) with `eventType()` as the routing key. The producer does not
   name any recipient: it does not know whether there is one consumer, three or none. A
   direct queue to notifications would do exactly the same today and would force us
   to touch our code the day a second interested party shows up.
2. **Broker: RabbitMQ.** OSS image in `compose.yaml`, free tier on
   CloudAMQP. It provides the declarative routing that pub/sub needs and, as
   broker primitives, the DLQ, the TTL and the queue limits that would otherwise
   have to be written. Kafka/Redpanda was discarded: it brings per-partition ordering and
   *replay*, which this system does not use, at a high operational cost. Redis Streams
   was discarded even though it is already running: that Redis is declared as a
   disposable cache (`--save ""`, `allkeys-lru`) and using it as a broker would mean
   that a traffic burst evicts notifications through the LRU policy.
3. **The outbox moves to PostgreSQL** (`outbox_message`, written in the use case
   transaction, read with `FOR UPDATE SKIP LOCKED`). The broker does not replace
   the outbox: it is what comes **after** the outbox. That separation is what
   lets the application start and respond with the broker down.
4. **Two dead letters, not one.** What could not be **published** stays in the
   table (`status = FAILED`, with a replay endpoint on the management port); what
   could not be **processed** stays in the consumer's DLQ in the broker. If
   what is down is the broker, a dead letter inside the broker is
   unreachable exactly when it is needed.
5. **The payload is serialized when enqueued**, inside the transaction. What is
   published is exactly what happened even if the code changes between enqueueing
   and dispatch, and the relay forwards bytes without knowing the event types.
6. **No inbound webhook.** Neither notification delivery acknowledgment —no
   business rule reacts to it, and it would couple the consumer to the
   producer again— nor payments, because that integration does not exist. The design of the first
   one that becomes justified is written in advance in §5 of the topology document.
7. **The port is renamed.** `NotificationPort` → `EventPublisherPort`: the
   name named a consumer that the producer should not know about.

The domain events **do not change**. The envelope —`messageId`, `sequence`,
`correlationId`, schema version— is built in infrastructure from the
outbox row, not inside the event.

## Consequences

**Pros**

- A notification is no longer lost because of a restart or a consumer
  outage: the row is committed together with the reservation.
- Several instances dispatch in parallel without duplicating or needing a
  distributed lock, thanks to `SKIP LOCKED`.
- A new consumer subscribes without a single line of the producer changing.
- `FAILED` is no longer a dead end: there is a metric, an alert and replay.
- `OutboxDispatcherService`, the use cases and the domain events are not
  touched. It is hexagonal paying off: the transport of the whole system changes and the
  dispatch logic changes one line.

**Cons, and accepted**

- **One more infrastructure component**, with its own credential, TLS,
  monitoring and failure mode.
- **Delivery is at-least-once**: duplicates and out-of-order messages are the normal mode, not
  an anomaly. The cost moves to the consumer, which must deduplicate by
  `messageId` and ignore old `sequence` values. It is explicit in the contract.
- **Without a broker, events do not go out.** The fallback logs and marks
  `DISPATCHED`: the same treatment as the catalog stub and the in-memory cache, and
  with the same risk of someone leaving it on where it does not belong. It is
  mitigated by warning on every startup.
- **The notification text** that `LoggingNotificationAdapter` composed **is lost**.
  Composing it was never our job; the exhaustive `switch` over the sealed
  interface is kept in the payload mapper.
- **Messages carry route and travel date** tied to a `userId`: without that the
  consumer cannot compose anything. The broker becomes a personal data
  processing system, with everything that implies (TLS, limited
  retention, bodies kept out of the logs, DLQ treated as production data). Email,
  name and document still do not travel.
- **There is one more table to maintain**: without the purge of `DISPATCHED`, it grows
  forever.
