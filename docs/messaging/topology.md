# Messaging topology

How the reservations system communicates with what surrounds it: what travels
synchronously, what travels asynchronously, over which mechanism and under which
contract.

The starting point is the current state. Today **all** communication is synchronous
HTTP except for one piece: the transactional outbox toward the notifications
system, which is half built. The outbox lives in memory
(`InMemoryEventOutbox`), sending is a log line (`LoggingNotificationAdapter`) and the
`FAILED` state promises a dead-letter queue that does not exist. There is no broker.

This document decides the three things that are missing — where the events are stored,
where they go out through and what shape they have — without touching the domain.

- §1 [Participants](#1-participants)
- §2 [Communications table](#2-communications-table)
- §3 [Queues and topics](#3-queues-and-topics)
- §4 [Message contract](#4-message-contract)
- §5 [Inbound webhook](#5-inbound-webhook-the-decision-is-no)
- §6 [What changes in the code](#6-what-changes-in-the-code)

---

## 1. Participants

| Participant | Role | What it needs to know about the other side |
|---|---|---|
| **Frontends** (web, mobile) | API clients | The URL, the OpenAPI contract and how to get a JWT. They do not know messaging exists. |
| **Reservations service** (this one) | Owner of the reservation. **Producer** of the four business facts | Nothing about the consumer: only the name of the exchange it publishes to. It does not know about queues, bindings or how many subscribers there are. |
| **Notifications service** (external) | **Consumer**. Owner of the contact data, the templates and the channel | The message contract (envelope + payload), the name of the exchange to bind to and the routing key it cares about. It resolves the email from the `userId`: that data is its own and does not travel in the message. |
| **api-catalog** (external) | City master data | Nothing. It is a passive provider: it does not publish events or know who queries it. |
| **Broker** (RabbitMQ) | Transport infrastructure | Nothing about the business. It routes by routing key. |
| **Operations** | Drains the dead letter, replays stuck messages | Two places: the `outbox_message` table in `FAILED` state (what could not be published) and the `notifications.reservation-events.dlq` queue (what could not be processed). |
| **Future subscriber** (analytics, anti-fraud, data platform) | Hypothetical consumer | Only the contract. It binds to the same exchange with its own queue and **the producer does not find out**. It does not exist today: it is the reason the mechanism is an event and not a direct queue. |

Two participants that are **not** on the list, on purpose:

- **A payment provider.** There is no payment integration in the system: the
  confirmation is `POST /v1/reservations/{id}/confirmation`, an authenticated
  call from the owner of the reservation. See §5.
- **An orchestrator / saga.** The four facts are notifications of something that
  already happened and was committed to the database. There is no distributed transaction
  to compensate, so no coordination is needed.

---

## 2. Communications table

| # | Source | Target | What is communicated | Mechanism | Why this one and not another |
|---|---|---|---|---|---|
| 1 | Frontends | Reservations API | Create, read, modify, confirm, cancel | **Synchronous HTTP** (JWT, `ETag`/`If-Match`) | The response *is* the operation: the user needs the id, the version and the validation error now. A queue here would only add a "pending" state the user would have to poll. |
| 2 | Use case | PostgreSQL (`reservation` + `outbox_message`) | The reservation and the fact that occurred | **Local transactional write** (not messaging) | It is the handover point between synchronous and asynchronous. Writing the event in the same transaction is the only thing that prevents notifying something that was later rolled back, or losing a notification for something that was saved. |
| 3 | Use case | Audit (`AuditTrailPort`) | Who did what on which reservation | **Synchronous, in the same transaction** | The audit trail is evidence. A record that can be lost in a queue is a record that lies. It is not made asynchronous. |
| 4 | Reservations | `api-catalog` `GET /city/{code}` | Validation of the itinerary airports | **Synchronous** + cache + retries on the GET | The `201` depends on the response: it cannot be deferred. Already decided: per-provider timeouts and *stale-while-error*. |
| 5 | Reservations | Redis | Distributed cache | **Synchronous, optional, degradable** | If it does not answer within 200 ms the call goes to the origin. It is never the source of truth. |
| 6 | **Outbox relay** | **Exchange `reservations.events`** | The four facts: `reservation.created`, `.confirmed`, `.modified`, `.cancelled` | **Event** (publish/subscribe over a *topic exchange*) | The fact already happened, it is immutable and it does not expect a response. The producer publishes to an exchange and **does not name any recipient**: it does not know whether there is one, three or none. A direct queue to notifications would do the same today and would force us to touch our code the day a second interested party shows up. |
| 7 | Exchange | Queue `notifications.reservation-events` | The same facts, already routed | **Queue** (from the consumer's point of view) | On the consumer side, the work has to wait for it even when it is down. That is provided by the durable queue, not by the exchange: an exchange with no bound queues discards what it receives. The same message is an *event* for whoever publishes it and a *work queue* for whoever processes it; it is not a contradiction, it is where each one stands. |
| 8 | Main queue | `notifications.retry` → `notifications.dlq` | Messages the consumer could not process | **Queue** (retry with backoff + DLQ) | A poison message cannot block the rest or be retried forever. It is the real DLQ that `OutboxStatus.FAILED` promised. |
| 9 | Relay | `outbox_message` in `FAILED` state | Messages that could not be **published** | **Dead letter in the database, not in the broker** | If what is down is the broker, a dead letter *inside* the broker is unreachable exactly when it is needed. The producer's dead letter has to live on the producer side. They are two different failures and they need two different places. |
| 10 | Payment provider | Reservations | Payment result | **Webhook — not adopted** | There is no payment integration. See §5. |
| 11 | Notifications | Reservations | Email delivery receipt | **Webhook — discarded** | There is no business rule that reacts to "the email bounced". Accepting it would couple the producer to the consumer again — exactly what this design removes — in exchange for a piece of data we were only going to log. Channel observability belongs to the owner of the channel. |
| 12 | `api-catalog` | Reservations | Additions and removals in the city master data | **Event — not available** | It would be the right mechanism and we do not control it: the provider publishes nothing. The 30 min cache TTL is the substitute, and the 5 min negative TTL is what limits the damage of a new city. |

### Why RabbitMQ

| Option | Free tier / local | Fit | Verdict |
|---|---|---|---|
| **RabbitMQ** | OSS image in `compose.yaml` (~100 MB of RAM). Hosted: CloudAMQP free plan | *Topic exchange* = pub/sub with declarative routing: the producer publishes to an exchange and the consumers declare their queues. DLQ, TTL and queue limits are broker primitives, not our code. Replicated *quorum* queues for durability | **Chosen** |
| Kafka / Redpanda | OSS in compose, but heavy (~1 GB). The managed "free tiers" are trial credits, not a free tier | It gives per-partition ordering and log *replay*. We need none of that: the volume is one per reservation operation, there is one consumer and the design already assumes disorder. What we do need — DLQ, retry with backoff — has to be written by hand | Discarded: it pays a high operational cost for guarantees we do not use |
| Redis Streams | **Already in `compose.yaml`**. Zero incremental cost | Tempting and wrong: that Redis is declared as a disposable cache (`--save ""`, `maxmemory 30mb`, `allkeys-lru`). Using it as a broker means a traffic burst evicts pending notifications through the LRU policy. It contradicts a decision already made | Discarded |
| PostgreSQL only (`LISTEN/NOTIFY` or *polling*) | Zero new infrastructure | It is exactly what the outbox already does, and it is enough as long as there is a single known consumer. What it does not give is fan-out to a consumer that does not exist yet without the producer writing code for it | Discarded as the final destination, **kept as a buffer**: the outbox in Postgres is still the first stop |

The resulting combination — outbox in Postgres, exchange in RabbitMQ — is the one that
meets the hard constraint: **the application starts and the tests run without the
broker**. Without RabbitMQ the events pile up in the table and the relay retries;
reservations do not notice. It is the same criterion by which it starts today without
Redis and without the external catalog.

---

## 3. Queues and topics

### What reservations publishes

| Name | Type | Publisher | Consumers | Owner | Guarantee | Order | Retention |
|---|---|---|---|---|---|---|---|
| `reservations.events` | Topic exchange, durable | Outbox relay | None directly: it routes to the bound queues | **Reservations** | — (an exchange does not store) | — | None. A message with no bound queue is discarded; that is why it is published with `mandatory=true` and a *return callback*, so that a missing binding is a visible error and not a silent loss |
| `outbox_message` | PostgreSQL table | Use cases, in their transaction | Outbox relay | **Reservations** | Atomic commit with the reservation | Monotonic `sequence` (`BIGSERIAL`) | `DISPATCHED` is purged after 7 days; `FAILED` is kept until it is resolved |

Routing keys: `reservation.created`, `reservation.confirmed`,
`reservation.modified`, `reservation.cancelled` — identical to the domain event's
`eventType()`. There is no translation to maintain.

### Consumer reference topology

These queues **belong to the notifications service**, not to us. They are documented
here because they are part of the operational contract and because `compose.yaml`
declares them so that the repository works end to end locally (see the coupling note
below).

| Name | Type | Publisher | Consumer | Guarantee | Order | Retention |
|---|---|---|---|---|---|---|
| `notifications.reservation-events` | Quorum queue, durable. Binding: `reservations.events` with `reservation.*` | The exchange | Notifications service | **At-least-once**: the `ack` happens only after processing | *Best effort* FIFO. It breaks with any redelivery, with more than one consumer and with the *prefetch*. **It is not a guarantee**: order is resolved with `sequence` (§4) | Until the `ack`. **No `x-message-ttl`**: the 24 h freshness window is enforced by the consumer (see the note below). `x-max-length: 100000` with `x-overflow: reject-publish`, `x-delivery-limit: 5` |
| `notifications.reservation-events.retry` | Queue with no consumer. `x-message-ttl: 30s`, DLX → `notifications.requeue` | The consumer, when it fails transiently | Nobody: the TTL sends it back on its own | At-least-once | — | 30 s per round, up to 5 rounds |
| `notifications.reservation-events.dlq` | Durable queue, no TTL | The consumer when it runs out of retries; the main queue on expired TTL or `x-delivery-limit` | Operations (by hand or with a replay tool) | Persistent | — | Indefinite. Alert on depth > 0 |

Auxiliary consumer exchanges: `notifications.retry` (fanout, toward the
waiting queue), `notifications.requeue` (fanout, bound to the main queue as a
second binding) and `notifications.dlq` (fanout).

**The retry path, in order:**

1. The consumer fails with a transient error (its email provider returned 503).
2. It republishes the message **as is** to `notifications.retry` with the
   `x-attempt` header incremented, and acks the original — **both in the
   same channel transaction**, so for the broker it is a single operation.

   > **Correction (see [ADR 0005 §9](../adr/0005-messaging-delivery-guarantees-and-remediation.md)).**
   > With two separate operations there is a window: a crash in between leaves the
   > message in the waiting queue *and* without an `ack`, so the queue redelivers it and
   > the message **multiplies** on every round. The transacted channel
   > closes it, and deduplication by `messageId` — which runs **before** the
   > retry decision — would contain it anyway.
3. After 30 s the TTL of the waiting queue expires and the message goes out through its DLX to
   `notifications.requeue`, which is bound to the main queue. It is delivered again.
4. With `x-attempt >= 5`, or on a non-transient error (payload that does not match
   the schema, unknown type), it goes straight to `notifications.dlq`.
5. If the consumer dies before the `ack`, the queue redelivers; the
   `x-delivery-limit: 5` of the *quorum* queue cuts the crash loop and sends the
   message to the DLQ.

The backoff lives in the TTL of the waiting queue and not in a `sleep` in the
consumer: sleeping inside the handler holds the channel and stops the healthy messages
that came behind the poison one.

**The main queue dead-letters only to the DLQ, never to the retry queue.** If expired TTL
and rejection pointed to the same place, an expired message would enter an
infinite loop: expires → retry → reinjected → expires.

**The freshness window lives in the consumer, not in the queue TTL** (see
[ADR 0005 §8](../adr/0005-messaging-delivery-guarantees-and-remediation.md)).
A queue `x-message-ttl` is counted from the moment the message *enters* the queue, so
a message reinjected by the retry cycle starts a new clock and the
24 h window bounds nothing. Making it dead-letter toward the waiting queue
would be the loop described above. As a use case rule — a fact older than 24 h is not
notified and goes to the DLQ with its reason — it is visible, it has a test and it does not depend on
a subtle interaction between two broker primitives.

**Backpressure instead of loss.** With `reject-publish`, a full queue makes
our publication fail; the relay marks the message as failed, retries it
with backoff and the row piles up in Postgres, which is where it can be seen, measured and
drained. The alternative (`drop-head`) silently discards notifications.

**About this repository's reference consumer.** The repository also ships
its own consumer
(`infrastructure/adapter/in/messaging/ReservationEventListener`), behind
`reservations.messaging.consumer-enabled` and turned off outside local. It is a
deviation from §1, where the consumer is exclusively external, and it is accepted
because without it the five properties this design promises — idempotency, DLQ,
bounded retries, isolation of the poison message and independence from the
API latency — would have no test here, and a guarantee without a test is an
intention. It has no business logic: it parses the envelope, delegates to a use
case and translates the result into a transport decision.

**About coupling.** Declaring the consumer queues is, technically,
knowing who consumes. It is accepted with two limits: (a) the declaration lives behind
`reservations.messaging.declare-consumer-topology`, turned on only in the
local profile, so that `docker compose up` leaves the whole circuit working end
to end; (b) in any other environment the application declares **only the
exchange**, and each consumer declares and binds its own queue. The business code
does not mention any queue in any case.

---

## 4. Message contract

### Where the contract lives

The message is **self-describing JSON**: the full envelope goes in the body. The
AMQP properties (`message_id`, `type`, `timestamp`, `correlation_id`,
`content_type`, headers `x-schema-version` and `x-sequence`) are a **mirror** of
the same values, so that the broker tools and the consumer's deduplicator
do not have to parse the body.

The body is the contract; the properties are a transport convenience. That is
what allows moving to another broker tomorrow without changing a single line of the
contract, and what meets the constraint that domain events do not
change shape depending on where they go out through.

### Envelope

| Field | Type | Where it comes from | What it is for |
|---|---|---|---|
| `messageId` | UUID (string) | PK of the outbox row | **Idempotency key.** The consumer deduplicates by this value. Stable across retries: republishing the same message does not change the id |
| `type` | string | `DomainEvent.eventType()` | What happened. It is also the routing key |
| `version` | integer | Constant per type | **Major** version of the `data` schema. It only changes on a breaking change (§evolution) |
| `source` | URN | Configuration | Who emitted it. It distinguishes environments and prevents a staging message from being processed as production |
| `subject` | string | `reservationId` | The entity it refers to. It is the **ordering scope** and the partition key if the transport ever needs one |
| `sequence` | long integer | `BIGSERIAL` of the outbox row | **Order.** Monotonically increasing. Per reservation it is strict: optimistic locking serializes the writes on the same row, so two facts of the same reservation cannot take inverted sequences |
| `occurredAt` | RFC 3339 UTC | `DomainEvent.occurredAt()` | When the fact happened. **Not** when it was sent |
| `publishedAt` | RFC 3339 UTC | Relay clock | When it went out. The difference with `occurredAt` is the outbox lag: it is the metric that says whether dispatching is behind |
| `correlationId` | string | MDC of the request that originated it | It links the event to the log lines of the `POST` that produced it and to the `X-Correlation-Id` header the client received |
| `data` | object | The domain event | The payload |

`occurredAt` and `sequence` coexist because they measure different things. `occurredAt`
is a wall clock and can go backwards across instances; `sequence` comes from
the database and cannot. `sequence` is used for ordering; `occurredAt` is for the text of the
message and for analysis.

### Payload

The four types share `reservationId`, `userId` and `itinerary`. The
`itinerary` is the domain `ItinerarySummary`, not the full itinerary:
the consumer needs to know what was booked, not the list of segments.

`origin` / `destination` are IATA codes; `price.amount` travels as a **string**
so as not to lose precision in consumers that parse JSON into `double` — the same
reason `Money` uses `BigDecimal` —; ids travel as strings even though
they are `BIGSERIAL` in the database, so that a future change of the id type does not break
the contract.

**What does not travel, and this is not negotiable:** the passenger's email, name and document,
payment data. The recipient is identified by the internal `userId` and the notifications
system resolves the contact, which is its own data. An email change does not
require re-emitting anything.

What does travel is the route and travel date, because without them the consumer cannot
write the message. Tied to a `userId` that **is** personal data, so the
broker is a processing system and not a pipe: TLS in transit, dedicated
credentials per service, message bodies kept out of the logs (INFO records
`type`, `subject` and `messageId`; the payload goes to DEBUG, just as it does today in
`LoggingNotificationAdapter`), bounded retention and DLQ content treated
as production data.

### `reservation.created`

```json
{
  "messageId": "0f7a6f2e-6b77-4a3a-9a5f-3c4a6b2f10d1",
  "type": "reservation.created",
  "version": 1,
  "source": "urn:twa:flight-reservations",
  "subject": "8421",
  "sequence": 10493,
  "occurredAt": "2026-09-23T14:05:12.481Z",
  "publishedAt": "2026-09-23T14:05:14.902Z",
  "correlationId": "3f7c2b81-5a4e-4d62-9f31-2b0c8d5e7a14",
  "data": {
    "reservationId": "8421",
    "userId": "317",
    "passengerCount": 2,
    "itinerary": {
      "origin": "EZE",
      "destination": "MAD",
      "firstDeparture": "2026-11-12T23:40:00Z",
      "segmentCount": 2,
      "price": { "amount": "1843.75", "currency": "USD" }
    }
  }
}
```

### `reservation.confirmed`

```json
{
  "messageId": "b1c9d0a4-2f18-4f7b-8a0e-9d2c5e6f7a31",
  "type": "reservation.confirmed",
  "version": 1,
  "source": "urn:twa:flight-reservations",
  "subject": "8421",
  "sequence": 10688,
  "occurredAt": "2026-09-23T14:31:07.115Z",
  "publishedAt": "2026-09-23T14:31:09.402Z",
  "correlationId": "7d1e9a02-4c6b-4a18-9e53-8f0b1d2c3e45",
  "data": {
    "reservationId": "8421",
    "userId": "317",
    "itinerary": {
      "origin": "EZE",
      "destination": "MAD",
      "firstDeparture": "2026-11-12T23:40:00Z",
      "segmentCount": 2,
      "price": { "amount": "1843.75", "currency": "USD" }
    }
  }
}
```

### `reservation.modified`

It carries the previous itinerary in addition to the new one: without it the consumer can only
say "your reservation changed" and not "your flight moved from the 12th to the 14th". Rebuilding it
by asking us for the previous state would be impossible — it no longer exists — and would couple
the consumer to us again.

```json
{
  "messageId": "5e2a7c31-9b04-4d6a-b3f8-1c7e0a9d4b62",
  "type": "reservation.modified",
  "version": 1,
  "source": "urn:twa:flight-reservations",
  "subject": "8421",
  "sequence": 11204,
  "occurredAt": "2026-09-25T09:12:44.008Z",
  "publishedAt": "2026-09-25T09:12:46.331Z",
  "correlationId": "c48b7e10-6d3a-4f92-8b15-0e7a2c9d3f68",
  "data": {
    "reservationId": "8421",
    "userId": "317",
    "previousItinerary": {
      "origin": "EZE",
      "destination": "MAD",
      "firstDeparture": "2026-11-12T23:40:00Z",
      "segmentCount": 2,
      "price": { "amount": "1843.75", "currency": "USD" }
    },
    "itinerary": {
      "origin": "EZE",
      "destination": "MAD",
      "firstDeparture": "2026-11-14T22:10:00Z",
      "segmentCount": 1,
      "price": { "amount": "2110.00", "currency": "USD" }
    }
  }
}
```

### `reservation.cancelled`

```json
{
  "messageId": "9a3f1b58-7c20-4e6d-8f14-2b5c9e0a7d36",
  "type": "reservation.cancelled",
  "version": 1,
  "source": "urn:twa:flight-reservations",
  "subject": "8421",
  "sequence": 11890,
  "occurredAt": "2026-09-26T18:02:55.740Z",
  "publishedAt": "2026-09-26T18:02:57.119Z",
  "correlationId": "af0c5d93-1e74-4b28-9c60-3d8a1f2b5e97",
  "data": {
    "reservationId": "8421",
    "userId": "317",
    "itinerary": {
      "origin": "EZE",
      "destination": "MAD",
      "firstDeparture": "2026-11-14T22:10:00Z",
      "segmentCount": 1,
      "price": { "amount": "2110.00", "currency": "USD" }
    }
  }
}
```

### What the consumer has to do (the contract on the other side)

Delivery is **at-least-once**: duplicates and disorder are not broker
failures, they are the normal mode of operation.

1. **Deduplicate by `messageId`.** Store the ids seen with a TTL longer than the
   outbox retention window (7 days). A repeated `messageId` is acked
   without being processed again.
2. **Use `(subject, sequence)` to detect disorder, never to
   discard.** Discarding by `sequence` applies **only to the same `messageId`**
   already applied: that is a duplicate. A **different event** that arrives with a
   `sequence` lower than the last one applied is **applied anyway** and recorded as an
   anomaly.

   > **Contract correction (see [ADR 0005 §7](../adr/0005-messaging-delivery-guarantees-and-remediation.md)).**
   > The original rule said "discard a message whose `sequence` is lower than or
   > equal to the last one already applied". It is correct for a duplicate and **wrong for
   > two different events that arrived out of order**, which is exactly what the
   > relay backoff and the retry cycle produce by design: `created`
   > (seq 10) enters the retry, `confirmed` (seq 11) is processed, 10 comes back and the
   > consumer discards it with an `ack`. The user never receives the creation notice and nobody
   > finds out, because for the broker the message was processed correctly. The same defect
   > invalidated the DLQ replay. A late notification is worse than a
   > timely one and much better than one that is silently discarded.
3. **Tolerant reader.** Ignore unknown fields, do not fail because of a
   missing optional field.
4. **Unknown type with a binding that brought it:** log it and ack it. The
   binding is too broad; it is not a poison message.
5. **Bind with `reservation.*`**, never with `reservation.#`. In a topic
   exchange `*` matches exactly one word: that is what makes a
   future major version (`reservation.created.v2`) **not** reach the
   old consumers. A binding with `#` would receive v1 and v2 and duplicate everything.

### Schema evolution

**Compatible changes** (made without notice, within the same `version`):
adding an optional field to `data`, adding a field to the envelope, adding a
**new type** of event with its new routing key. A tolerant consumer does not
notice.

**Incompatible changes** (they need a major version): renaming or removing a
field, changing its type, changing its meaning without changing its name
— the worst of the three, because it breaks nothing until it breaks something —, or making
a field that was optional mandatory.

**Procedure for a major version**, relying on topic exchange
routing:

1. Publish in parallel: the same fact goes out with routing key
   `reservation.created` (v1, `"version": 1`) and `reservation.created.v2`
   (`"version": 2`). The existing bindings (`reservation.*`) keep receiving
   only v1: there is nothing to coordinate with the consumer.
2. Each consumer migrates when it can, by changing its binding to
   `reservation.*.v2`.
3. When nobody is bound to v1 anymore — it can be seen in the broker console, without
   asking anyone — v1 publishing is turned off.

The executable contract exists, and today it is a test and not a JSON Schema:
`DomainEventPayloadMapperTest` pins the fields of the four types, that the
amount travels as a string, that the ids travel as strings and — with an
*allowlist*, not a *denylist* — that no new field appears without
someone deciding whether it is personal data. A field that disappears from the payload breaks the
build, not the consumer in production, which is the property we were after. The
`docs/messaging/schemas/<type>.v<n>.schema.json` is still pending: it is needed so
that the external consumer can validate on its side without reading our code.

---

## 5. Inbound webhook: the decision is no

**No inbound webhook is added in this iteration.** The three
candidates, and why none of them makes it in:

| Candidate | Why not |
|---|---|
| **Delivery receipt from the notifications system** | There is no business rule that reacts to "the email bounced": we do not retry through another channel, we do not change the reservation state, we do not notify anyone. The data would end up in a log. In exchange we would have to expose a public endpoint, and — more expensive still — the consumer would call the producer again, which is exactly the coupling this design removes. Who received what is observability for the owner of the channel. |
| **Payment provider** | The integration does not exist. Today's confirmation is `POST /v1/reservations/{id}/confirmation`, authenticated, made by the owner of the reservation. Designing the webhook now would mean inventing a business context and its contract with a provider that has not been chosen yet. |
| **`api-catalog`** | It offers no callbacks and we do not control it. The cache TTL already covers staleness. |

A webhook is not free: it is a public endpoint, with its own authentication
scheme, its own attack surface and its own idempotency
problem. It pays off when there is a fact that happens on a third party's side and
changes our state. Today there is none.

### When there is one (the design is decided in advance)

The first one to justify itself will be payments; the second, an itinerary
change reported by the airline, which would produce a `reservation.modified`
without anyone having called the API. When it comes:

- **Inbound adapter**, sibling of the REST one:
  `infrastructure/adapter/in/webhook/PaymentWebhookController`. It calls an
  inbound port (`RegisterPaymentOutcomeUseCase`), never a service, and does not
  let a provider type cross into `application`. It is the same place
  `OutboxDispatchScheduler` already occupies: one more trigger.
- **Authentication: HMAC-SHA256 signature over the raw body**, not JWT. The caller
  is a machine with no credentials from our identity provider.
  Header `X-Signature: t=<epoch>,v1=<hmac>`, constant-time
  comparison, per-provider secret from the secrets manager, and two secrets
  accepted at the same time so they can be rotated without a downtime window.
- **Replay window:** reject if `|now - t| > 5 min`. The timestamp goes
  into the HMAC; otherwise it can be stripped and an old signature reused.
- **Raw body before parsing:** the signature covers the exact bytes. With the
  JSON already deserialized and serialized again, the signature does not validate.
- **Idempotency:** the provider's event id goes into a
  `webhook_event` table with `UNIQUE`. A duplicate returns `200` without reprocessing. The
  providers retry: the inbound side is at-least-once too.
- **Respond fast and process later:** persist the raw event and
  return `2xx`; the work is done by our own consumer. Otherwise, the provider's
  timeout becomes a correctness problem of ours.
- **Do not trust the body on what matters:** the amount and the status are read again
  from the provider's API before moving money.
- **Outside the JWT chain, inside the rate limit.** The route is added to
  `SecurityConfiguration` as an exception of the resource server, and it is **not**
  exempted from the `RateLimitFilter`.

---

## 6. What changes in the code

### Kept

| Package | Piece | Comment |
|---|---|---|
| `domain/event` | `DomainEvent` and the four records | **Not a single change.** The broker, the envelope and the schema version do not show up. The transport does not reach this far |
| `domain/model` | `ItinerarySummary`, `Money`, ids | No changes |
| `application/port/out` | `EventOutboxPort` | Same signature. The javadoc already anticipated `FOR UPDATE SKIP LOCKED`: now it comes true |
| `application/port/in` | `DispatchPendingNotificationsUseCase` | No changes |
| `application/service` | `OutboxDispatcherService` | The logic — batch, isolated failure that does not stop the batch, at-least-once — stays the same. One line changes: instead of `notify(message.event())` it calls `publish(message)`. That is the payoff of hexagonal architecture: the transport of the whole system changes and the dispatcher barely notices |
| `application/service/*` (use cases) | `CreateReservationService`, `ConfirmReservationService`, `ModifyReservationService`, `CancelReservationService` | No changes. They still call `eventOutbox.enqueue(...)` inside the transaction |
| `infrastructure/adapter/in/scheduling` | `OutboxDispatchScheduler` | Kept as the relay trigger. With the outbox in the database and `SKIP LOCKED`, several instances can run it in parallel without duplicating: the distributed lock the javadoc mentioned is no longer needed. Jitter is added to the interval so that N instances do not wake up together |
| `infrastructure/config` | `SchedulingConfiguration` | The dedicated pool for dispatching is still correct, all the more so now that there is I/O against the broker |

### Replaced

| Package | Out | In | Why |
|---|---|---|---|
| `infrastructure/adapter/out/outbox` | `InMemoryEventOutbox` | `JdbcEventOutbox` over the `outbox_message` table | This is the change that matters: pending messages are no longer lost if the process crashes and they are no longer one set per instance. The stub **survives as a test fixture** (it moves to `src/test/.../support`), which is where it always should have been |
| `infrastructure/adapter/out/notification` | `LoggingNotificationAdapter` as the only path | `RabbitEventPublisher` when a broker is configured; `LoggingEventPublisher` when it is not | The fallback is not a concession: it is the same pattern as `StaticAirportCatalog` and the in-memory cache, and it is what makes `mvn test` and `spring-boot:run` not depend on a container. It starts by warning in the log that events are not going anywhere |
| `application/port/out` | `NotificationPort.notify(DomainEvent)` | `EventPublisherPort.publish(OutboxMessage)` | The port survives as a concept — an outbound port to dispatch facts — but the name lies as soon as the destination is an exchange: it names a consumer the producer should not know. There are three usages in the whole codebase |
| `application/exception` | `NotificationDeliveryException` | `EventPublishException` | Same reason |
| `application/outbox` | `OutboxMessage(id, event, attempts, status, enqueuedAt)` | `OutboxMessage(id, type, schemaVersion, subject, sequence, payload, correlationId, occurredAt, enqueuedAt, attempts, status)` | The payload is serialized **at enqueue time**, inside the use case transaction. Three consequences: what is published is exactly what happened even if the code changes between enqueueing and dispatching; the relay forwards bytes and does not need to know the event types (adding a fifth one does not touch it); and there is no need to deserialize a sealed hierarchy back. `payload` is a JSON `String` opaque to the application: it does not drag in any broker class |
| `application/outbox` | `OutboxStatus.FAILED` as a silent terminal state | The same value, with a way out: metric, alert and replay endpoint | It stops being a broken promise |
| `src/test` | `LoggingNotificationAdapterTest`, `InMemoryEventOutboxTest` | Tests for the publisher, the JDBC outbox and the mapper | The exhaustive `switch` that wrote the notification text is lost. It is not a real loss: writing the message was never our job, it belongs to the owner of the templates. The exhaustive `switch` **is kept** in the payload mapper, so the compiler still warns if a new event type appears |

### Added

| Package / file | What | What for |
|---|---|---|
| `infrastructure/adapter/out/messaging/RabbitEventPublisher` | AMQP publisher | It builds the envelope, publishes with `mandatory=true` and waits for the *publisher confirm*. It marks `DISPATCHED` **only** with the broker ack; an unroutable message (no binding) is a failure, not a silent discard |
| `infrastructure/adapter/out/messaging/EventEnvelope` | Envelope DTO | The serialized contract, with its test against the JSON Schema |
| `infrastructure/adapter/out/messaging/DomainEventPayloadMapper` | Domain event → `data` JSON | This is where the exhaustive `switch` over the sealed interface lives. It is the only place that knows the four types, and it is in infrastructure: the domain does not know how to serialize itself |
| `infrastructure/adapter/out/messaging/RabbitTopologyConfiguration` | Exchange declaration | In any environment, only `reservations.events`. The consumer queues only under `declare-consumer-topology`, for the local compose. The declaration is lazy and retried: a broker that is down at startup cannot prevent startup |
| `infrastructure/adapter/out/outbox/JdbcEventOutbox` | Durable outbox | `enqueue` in the use case transaction; `pollPending` with `FOR UPDATE SKIP LOCKED` and `next_attempt_at <= now()`; exponential backoff with jitter in `markFailed`, with the same vocabulary as the catalog retry policy. It takes the `correlationId` from the MDC when enqueueing and the relay restores it when publishing, so the trace is not broken |
| `infrastructure/adapter/in/scheduling/OutboxPurgeScheduler` | Daily purge | It deletes `DISPATCHED` messages older than 7 days. Without it the table grows forever and the pending index degrades |
| `infrastructure/adapter/in/ops/OutboxEndpoint` | `outbox` Actuator endpoint | It lists and re-enqueues the `FAILED` messages. It goes on the management port (9090), which is no longer published externally: it is the tool for the producer's dead letter |
| `infrastructure/config/MessagingProperties` | Configuration | Exchange, enabled flag, **per-provider** timeouts — `connect-timeout: 2s`, `confirm-timeout: 5s` — following the decision already made not to declare global timeouts |
| `db/migration/V3__outbox.sql` | `outbox_message` table | With `sequence BIGSERIAL`, a partial index `WHERE status = 'PENDING'` on `(next_attempt_at, sequence)` and another one on the `FAILED` rows |
| `docs/messaging/schemas/*.schema.json` | JSON Schema per type and version | The executable contract |
| `compose.yaml` | `rabbitmq:4-management-alpine` service | With a healthcheck, credentials through `${VAR:-default}` and the ports published **only on loopback**, for the same reason Redis is: a broker reachable from the network is a broker where anyone can publish `reservation.cancelled` |
| `pom.xml` | `spring-boot-starter-amqp`, `org.testcontainers:rabbitmq` (test) | Client and integration test with a real broker, in the `verify` phase like the Postgres one |
| `src/test/.../architecture` | New ArchUnit rule | `domain` and `application` cannot depend on `org.springframework.amqp..`, `com.rabbitmq..` or `infrastructure.adapter.out.messaging..`. The same rule that already exists for the cache and for security: the discipline that fails in the build |

### Configuration

```yaml
spring:
  rabbitmq:
    host: ${RABBIT_HOST:localhost}
    port: ${RABBIT_PORT:5672}
    username: ${RABBIT_USERNAME:reservations}
    password: ${RABBIT_PASSWORD:}
    connection-timeout: 2s
    publisher-confirm-type: correlated   # DISPATCHED only with the broker ack
    publisher-returns: true              # a message with no binding is an error
    template:
      mandatory: true

reservations:
  messaging:
    # Turning it off leaves the publisher that only logs: the application starts and the
    # tests run without a broker, just as they start without Redis and without the catalog.
    enabled: ${MESSAGING_ENABLED:true}
    exchange: reservations.events
    confirm-timeout: 5s
    # Local only: also declares the consumer queues so that
    # 'docker compose up' leaves the whole circuit working.
    declare-consumer-topology: ${MESSAGING_DECLARE_CONSUMER_TOPOLOGY:false}

  outbox:
    dispatch-enabled: true
    dispatch-interval: 5s
    batch-size: 50
    max-attempts: 5
    initial-backoff: 5s
    max-backoff: 5m
    retention: 7d

management:
  health:
    rabbit:
      # Off, for the same reason as the Redis one: a broker that is down degrades
      # (events pile up in the outbox) and does not prevent answering requests.
      # Marking ourselves DOWN would take us out of rotation for something that does not affect the client.
      enabled: false
```

### Metrics

| Metric | What it says | When it alerts |
|---|---|---|
| `reservations.outbox.pending` (gauge) | How many are waiting | Sustained growth: the broker does not accept or the relay does not run |
| `reservations.outbox.lag` (gauge) | `now - min(enqueued_at)` of the pending messages | The number that matters: how long a notification takes from the moment the fact occurred |
| `reservations.outbox.dispatched` / `.failed` (counters) | Dispatch and failure rate | — |
| `reservations.outbox.dead` (gauge) | Rows in `FAILED` | **> 0**: the producer's dead letter, someone has to look at it |
| Depth of `notifications.reservation-events.dlq` | The consumer's dead letter | **> 0** |

The last two are different on purpose and that is why they are measured separately: one
says "we could not publish", the other says "they could not process". They are resolved
in different places and by different people.
