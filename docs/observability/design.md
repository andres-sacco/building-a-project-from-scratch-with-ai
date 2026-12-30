# Observability design

> Output of [step 19 — Observability design](../prompts/19-observability-design.md).
> Input of [step 20 — Observability audit](../prompts/20-observability-audit.md).

A design built on the code in this repository and not on the problem statement: the levels come
from reading the 97 calls to `log.*` that exist today in `src/main/java`, the metrics inventory
from the 28 names declared as constants, and the correlation gaps from following the MDC
through the three threads that lose it.

- §0 [Real starting point](#0-real-starting-point)
- §1 [Log field schema](#1-log-field-schema)
- §2 [Severity levels](#2-severity-levels)
- §3 [What gets logged, what does not, and what never](#3-what-gets-logged-what-does-not-and-what-never)
- §4 [Metrics catalog](#4-metrics-catalog)
- §5 [Traces](#5-traces)
- §6 [Alerts](#6-alerts)
- §7 [What changes in the code and in the compose](#7-what-changes-in-the-code-and-in-the-compose)
- §8 [The cost of the schema](#8-the-cost-of-the-schema)

---

## 0. Real starting point

The problem statement describes the state of the system with three inaccuracies that change the
design, and it omits three gaps that shape it. It is worth pinning them down before deciding anything.

| What the statement says | What is in the code | Consequence |
|---|---|---|
| "There is no Prometheus registry" | `micrometer-registry-prometheus` **is** in the `pom.xml` and `prometheus` **is** in `management.endpoints.web.exposure.include` | There is no need to add the registry: what has to be added is **who scrapes** and the histograms, which are indeed missing |
| "There are no metrics for the request path" | `reservations.catalog.{fanout,errors,retries,budget_exhausted}`, `reservations.degraded.{responses,stale.age,exhausted}`, `reservations.outbox.dispatch.{skipped,probes}`, `reservations.messaging.{out-of-order,dead-lettered}` exist | Less is missing than it seems: latency **per call** (today only the whole itinerary is measured), the error rate **per business endpoint**, and the count **per degraded response** |
| "There is no observability backend in `compose.yaml`" | True | §7 |
| "The logs are not structured" | True: there is no `logback-spring.xml` and the only control is `logging.level.com.twa.reservations: INFO` | §1 |

And the three gaps that the statement does not mention:

1. **The correlation id does not reach everywhere.** Logback's MDC is a non-inheritable
   `ThreadLocal`. `BudgetedCityCatalogFanout` hands each city to a virtual thread with
   `CompletableFuture.supplyAsync(..., workers)`, and **no log written inside that thread
   has a `correlationId`**: that includes the five `WARN`/`ERROR` in `RestCityCatalogClient`,
   which are exactly the ones you go looking for when a `POST` comes out degraded. The same
   happens with the two tasks in `adapter/in/scheduling`, which are not born from an HTTP request
   and have no id at all today.
2. **The correlation id does not leave the process toward the catalog.** `RestCityCatalogClient` does not
   propagate the header. If tomorrow the catalog is a service of ours, the trace is cut at the
   edge.
3. **The 401 leaves no trace.** `ProblemDetailAuthenticationHandlers.entryPoint` writes the
   `problem+json` and logs nothing; the only log of a rejected token is a `DEBUG` in
   `JwtActorConverter`, turned off in production. Today a stolen-credentials campaign against
   the API is invisible in the logs, and the statement asks for it as a mandatory event (§3).

What is already right and is not touched: `CorrelationIdFilter` (strict validation of the client's
id, cleanup in the `finally`), `PiiMasker`, `LogSanitizer`, the audit trail in the
database as a separate piece, Actuator on an unpublished port, and the `redis` and `rabbit`
health indicators turned off.

---

## 1. Log field schema

### 1.1 The format decision

**A single format, JSON, in every environment**, written to `stdout` by
`logstash-logback-encoder` configured in `src/main/resources/logback-spring.xml`. There is no
"pretty" variant for local: a different format in development is a schema that is only
tested in production, and the day a field is missing nobody notices until it is needed. In the
terminal it is read with `./mvnw spring-boot:run | jq -r '...'`; in the browser, with the Grafana
from §7.

The piece that makes this compatible with the hexagonal architecture is the **SLF4J 2 fluent API**:

```java
// application/service/ConfirmReservationService.java
log.atInfo()
   .addKeyValue("event", "reservation.confirmed")
   .addKeyValue("reservationId", saved.requireId())
   .addKeyValue("reservationVersion", saved.version())
   .log("Reservation confirmed");
```

`addKeyValue` is `org.slf4j`, not `net.logstash`. The application layer declares **what data
comes with the fact**; whether that pair ends up being a JSON field, a field in a binary
format or nothing is decided by the encoder, which lives in `infrastructure` and is configured in an XML.
`HexagonalArchitectureTest` gains a rule that enforces it (§7.1). It is also what meets
the "one field per piece of data" constraint: the `message` stays as fixed human text, not
interpolated, and stops being the carrier of information.

### 1.2 Mandatory fields in every record

| Field | Type | Mand./Ctx. | Source | Example |
|---|---|---|---|---|
| `@timestamp` | ISO-8601 UTC string, ms | mandatory | Logback (`LogstashEncoder`) | `2026-09-24T14:03:11.482Z` |
| `level` | enum string | mandatory | Logback | `INFO` |
| `logger` | string | mandatory | Logback, abbreviated to 40 chars | `c.t.r.a.service.CreateReservationTransaction` |
| `message` | string **fixed, not interpolated** | mandatory | literal in the `log(...)` | `Reservation created` |
| `thread` | string | mandatory | Logback | `http-nio-8080-exec-3` |
| `service` | string | mandatory | `<customFields>` from `spring.application.name` | `flight-reservations` |
| `env` | enum string | mandatory | `<customFields>` from `reservations.environment` (new, `APP_ENV`) | `local` |
| `version` | string | mandatory | `<customFields>` from `build.version` (Maven `build-info`) | `0.0.1-SNAPSHOT` |
| `instance` | string | mandatory | `<customFields>` from `HOSTNAME` | `reservations-7d9c4-fjx2q` |
| `correlationId` | string `[A-Za-z0-9_-]{8,64}` | mandatory | **MDC**, set by `CorrelationIdFilter`, restored by `OutboxDispatcherService` and `ReservationEventListener`, generated by the task decorator (§7.1) | `9f1c2e8a-5b11-4f0d-9a3e-77c0c1d4e210` |
| `traceId` / `spanId` | hex string | mandatory **when the trace is sampled** | MDC, set by Micrometer Tracing (§5) | `4bf92f3577b34da6a3ce929d0e0e4736` |
| `stack_trace` | string | contextual: only if there is an exception | `Throwable` from `log.*(..., e)`, with `ShortenedThrowableConverter` (30 lines, causes collapsed) | `java.net.SocketTimeoutException: …` |

`clientIp` is also in the MDC today, but it is **not** mandatory in every record: it only
appears in the access log (§1.3) and in the audit row. A cache `DEBUG` does not need
the client's IP, and writing it on every line multiplies a piece of personal data by the log
volume without buying anything.

### 1.3 Contextual fields per event type

Every record that describes a fact —and not a loose diagnostic line— carries an `event`
field with a stable name from a closed vocabulary. It is the field you filter on,
and the one that lets the `message` change its wording without breaking a query.

**A. HTTP request** (`event=http.request`) — one line per request, written by the new
`RequestLogFilter` in `infrastructure/logging`.

| Field | Type | Source | Example |
|---|---|---|---|
| `http.method` | string | `HttpServletRequest` | `POST` |
| `http.route` | string **template** | `HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE` attribute | `/v1/reservations/{reservationId}` |
| `http.status` | int | `HttpServletResponse` | `201` |
| `duration_ms` | long | filter clock | `842` |
| `clientIp` | string | MDC (`CorrelationIdFilter`) | `172.18.0.1` |
| `actorId` | long | MDC, set by `JwtActorConverter` — **internal id, never the email** | `4471` |
| `degraded` | array of string | `Degradation.sources()` | `["api-catalog"]` |
| `errorCode` | string | `ApiErrorCode` of the response, if any | `VERSION_CONFLICT` |

**B. Outgoing call** (`event=catalog.call`) — `RestCityCatalogClient`. `DEBUG` level on the
happy path (see §8), `WARN`/`ERROR` when it fails.

| Field | Type | Source | Example |
|---|---|---|---|
| `dependency` | enum string | adapter constant | `api-catalog` |
| `operation` | template string | constant | `GET /city/{code}` |
| `cityCode` | string | parameter, already validated as IATA | `EZE` |
| `attempt` | int | `RetryingCityCatalogClient` | `2` |
| `duration_ms` | long | client clock | `2003` |
| `outcome` | enum string | existing classification: `found`, `absent`, `unavailable`, `throttled`, `integration`, `circuit_open`, `bulkhead_full`, `budget_exhausted` | `unavailable` |
| `http.status` | int | response, if there was one | `503` |
| `reason` | string | `e.getMessage()` **run through `LogSanitizer`** | `Read timed out` |

**C. Domain event** (`event=reservation.created|confirmed|modified|cancelled`,
`event=outbox.dispatched`, `event=consumer.applied`).

| Field | Type | Source | Example |
|---|---|---|---|
| `reservationId` | long | aggregate | `10241` |
| `userId` | long | aggregate — **internal id** | `4471` |
| `reservationVersion` | int | aggregate | `3` |
| `itinerary.origin` / `.destination` | IATA string | aggregate, only on creation and modification | `EZE` / `MAD` |
| `passengers` | int (**count**, not the passengers) | aggregate | `2` |
| `eventType` | enum string | `OutboxMessage.type()` | `reservation.created` |
| `messageId` | uuid | `OutboxMessage.id()` | `0b4f…` |
| `sequence` | long | `OutboxMessage.sequence()` | `7` |
| `attempts` | int | outbox, on failures | `4` |

**D. Scheduled task** (`event=outbox.relay.tick`, `event=messaging.purge`).

| Field | Type | Source | Example |
|---|---|---|---|
| `job` | enum string | class constant | `outbox-relay` |
| `job.runId` | string | the same value as the run's synthetic `correlationId` | `job-outbox-relay-3f2a…` |
| `dispatched` / `failed` / `deferred` | int | `OutboxDispatchResult` | `12` / `0` / `3` |
| `duration_ms` | long | scheduler clock | `310` |
| `skipReason` | enum string | `circuit_open`, `probe`, if applicable | `circuit_open` |

The `correlationId` of a scheduled task is **synthetic and per run**:
`job-<name>-<uuid>`. It is not a request id and does not pretend to be one; its job is to let the N
lines of the same relay round be grouped, and to make the "every record
carries a correlation identifier" constraint have no exceptions. When the relay dispatches a specific
message, `OutboxDispatcherService` already **overwrites** that id with the one from the request that originated the fact
(`message.correlationId()`), which is the correct behavior and is already implemented.

### 1.4 One example record per type

**A. HTTP request** — a `POST` that came out degraded because the catalog did not respond:

```json
{
  "@timestamp": "2026-09-24T14:03:11.482Z",
  "level": "INFO",
  "logger": "c.t.r.infrastructure.logging.RequestLogFilter",
  "message": "Request served",
  "thread": "http-nio-8080-exec-3",
  "service": "flight-reservations",
  "env": "prod",
  "version": "1.4.2",
  "instance": "reservations-7d9c4-fjx2q",
  "correlationId": "9f1c2e8a-5b11-4f0d-9a3e-77c0c1d4e210",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "spanId": "00f067aa0ba902b7",
  "event": "http.request",
  "http.method": "POST",
  "http.route": "/v1/reservations",
  "http.status": 201,
  "duration_ms": 842,
  "clientIp": "172.18.0.1",
  "actorId": 4471,
  "degraded": ["api-catalog"]
}
```

**B. Outgoing call** — the catalog returned 503 on the second attempt:

```json
{
  "@timestamp": "2026-09-24T14:03:10.910Z",
  "level": "WARN",
  "logger": "c.t.r.a.o.airport.catalog.RestCityCatalogClient",
  "message": "The catalog responded with an error",
  "thread": "VirtualThread[#142]/runnable@ForkJoinPool-1-worker-4",
  "service": "flight-reservations",
  "env": "prod",
  "version": "1.4.2",
  "instance": "reservations-7d9c4-fjx2q",
  "correlationId": "9f1c2e8a-5b11-4f0d-9a3e-77c0c1d4e210",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "spanId": "b7ad6b7169203331",
  "event": "catalog.call",
  "dependency": "api-catalog",
  "operation": "GET /city/{code}",
  "cityCode": "MAD",
  "attempt": 2,
  "duration_ms": 2003,
  "outcome": "unavailable",
  "http.status": 503,
  "reason": "Service Unavailable"
}
```

The `correlationId` in that record is what fixing gap 1 from §0 contributes: today that line
comes out without it, because the fan-out's virtual thread did not inherit the MDC.

**C. Domain event** — the creation that originated the previous request:

```json
{
  "@timestamp": "2026-09-24T14:03:11.402Z",
  "level": "INFO",
  "logger": "c.t.r.a.service.CreateReservationTransaction",
  "message": "Reservation created",
  "thread": "http-nio-8080-exec-3",
  "service": "flight-reservations",
  "env": "prod",
  "version": "1.4.2",
  "instance": "reservations-7d9c4-fjx2q",
  "correlationId": "9f1c2e8a-5b11-4f0d-9a3e-77c0c1d4e210",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "spanId": "00f067aa0ba902b7",
  "event": "reservation.created",
  "reservationId": 10241,
  "userId": 4471,
  "reservationVersion": 0,
  "itinerary.origin": "EZE",
  "itinerary.destination": "MAD",
  "passengers": 2
}
```

Not the requester's email, nor the name, nor the document, nor the travel date. The
`userId` is the internal identifier: outside our database it identifies nobody, and inside
it is resolved with a `SELECT`, which is exactly the property we want (§3.3).

**D. Scheduled task** — one round of the outbox relay:

```json
{
  "@timestamp": "2026-09-24T14:03:15.001Z",
  "level": "INFO",
  "logger": "c.t.r.a.in.scheduling.OutboxDispatchScheduler",
  "message": "Outbox dispatched",
  "thread": "reservations-sched-1",
  "service": "flight-reservations",
  "env": "prod",
  "version": "1.4.2",
  "instance": "reservations-7d9c4-fjx2q",
  "correlationId": "job-outbox-relay-3f2a91c4",
  "event": "outbox.relay.tick",
  "job": "outbox-relay",
  "job.runId": "job-outbox-relay-3f2a91c4",
  "dispatched": 12,
  "failed": 0,
  "deferred": 3,
  "duration_ms": 310
}
```

No `traceId`: a scheduled task is not born from a trace, and fabricating one with no parent
fills Tempo with single-span traces that nobody will look at. The individual publications
made during the round **do** carry the original request's trace, because the envelope propagates it
(§5.3).

---

## 2. Severity levels

The criterion that separates the levels is **a single question: who has to do something, and
when?** It is not the technical seriousness of the event, nor whether there was an exception.

> A dependency that degrades and recovers is `WARN`, even if it threw a
> `SocketTimeoutException`: the system absorbed it, the user got a response and nobody
> has to get up. A request the user lost is `ERROR`, even if the stack
> trace is boring: there is an effect that did not happen and someone has to decide what to do with
> it.

| Level | What it means here | Real example from the code | Who looks at it and when |
|---|---|---|---|
| **ERROR** | An effect the system promised was lost, or a state was left that no automatic mechanism will resolve. **There is always a pending human action.** Every `ERROR` has to be able to answer "and now what do I do?" | `OutboxDispatcherService:184` — permanent failure while publishing: the message goes to the producer's dead letter with no retries. The notification for that reservation **will not go out** until someone requeues it through `/actuator/outbox`.<br>`ReservationEventListener:108` — unreadable message to the DLQ.<br>`RestCityCatalogClient:179` — the catalog rejects with a 4xx: expired credential or broken contract, no retry will fix it.<br>`ReservationExceptionHandler:252` — unhandled error: the user got a 500. | On-call, right away: each of these is behind an alert in §6. The `ERROR` rate is the simplest signal that something has started |
| **WARN** | The system strayed from the happy path and **compensated on its own**. Nobody acts on one line; people act on the **rate**. It is the level of all resilience | `DegradationRecorder:72` — `[degraded] api-catalog answered with fallback (retries_exhausted)`: the user got their reservation, with stale catalog data.<br>`Circuit:93` — a circuit's state transition.<br>`RetryingCityCatalogClient:142` — retrying in 300 ms.<br>`RateLimitFilter:155` — quota exceeded: the rejection is the correct behavior.<br>`JdbcEventOutbox:242` — the relay's claim expired and another instance took it: the design anticipated it | Whoever investigates, afterwards. A single `WARN` is not looked at; a panel of `WARN`s per minute per `event` is one of the first things opened when something seems off |
| **INFO** | A **business fact** or a process state change happened that has to be reconstructable months later. Bounded and predictable volume: one per operation, not one per step | `CreateReservationTransaction:125` — reservation created.<br>`ConfirmReservationService:74` — reservation confirmed.<br>`CancelReservationService:83` — reservation cancelled.<br>`OutboxDispatchScheduler:81` — result of the relay round (and **only if there was work**: the `if (result.total() > 0)` is already written).<br>`MessagingConfiguration:87` and the other startup ones — which wiring ended up active | Everyone, always. It is the level that is on in production (`logging.level.com.twa.reservations: INFO`) and the one that supports the investigation of a complaint, together with the audit table |
| **DEBUG** | Why the system made a decision that from the outside looks like it happened on its own. **Off in production**; it is turned on per package and for a while | `JwtActorConverter:80` — token rejected because of an invalid requester.<br>`CachingAirportCatalog:156` — the city was served from the grace window.<br>`OutboxDispatchScheduler:103` — tick skipped because of an open circuit (**and the code comment explains why it is not `WARN`: 720 identical lines in a one-hour outage**).<br>`RestCityCatalogClient:153` — the catalog does not know the code | Whoever is debugging a specific case, with the package turned on by hand for a few minutes |
| **TRACE** | Per-operation detail of a high-volume component. **Never in production, not even for a minute**: it is the level that multiplies the cost of the log by ten | `CircuitBreakingCacheStore:182` — `Degraded cache on get: 'rsv:city:EZE' served from memory`: in a `POST` this is up to 16 lines.<br>`CachingReservationSearchQuery:102` — list total resolved against the database | Nobody outside a local run reproducing a cache bug |

### 2.1 Reclassifications this design proposes

Four calls in the current code do not meet the criterion and are moved:

| Where | Today | Should be | Why |
|---|---|---|---|
| `RestCityCatalogClient:131` (`RestClientException`) | `ERROR` | `ERROR` — confirmed | It is a broken integration, not the network. It stays as is |
| `RestCityCatalogClient:126` (`ResourceAccessException`) | `WARN` | `WARN` — confirmed | There is a fallback and the circuit counts it |
| `JdbcNotificationDeliveryLog:53` (`[notifications] emitted`) | `INFO` | `DEBUG` | It duplicates exactly what `ProcessReservationEventService:115` (`[consumer] applied`) already says about the same `messageId`. That is 10,500 lines per day that add no data the other one does not have (§8) |
| `OutboxDispatcherService:133` (`N messages released without spending an attempt`) | `INFO` | `DEBUG`, and the data moves up to the tick summary | The tick already reports `deferred` in its `INFO` line. Two lines per round for the same number |
| `ProblemDetailAuthenticationHandlers.entryPoint` | **does not log** | `WARN` with `event=auth.failed` | Gap 3 from §0. Without this there is no way to see a credentials attack. It goes with a `reason` from a closed enum (`no_token`, `invalid_token`), **never with the token or any part of it** |

### 2.2 What a level is not

`ERROR` is not "there was an exception". `ReservationExceptionHandler` handles
`ReservationNotFoundException`, `ConcurrentUpdateException` and the validation ones: they are all
exceptions, they all produce a 4xx, and **none is logged at `ERROR` level** —several are not
logged at all—. A 404 and a 409 are correct responses of the system to incorrect
requests; their volume is a metric (`http.server.requests` with `status`), not a log line
per occurrence. The exception is `ReservationExceptionHandler:153`
(`ScopeViolationException`, `INFO` today), which **does** leave a line because besides the 404 there is a
`DENIED` audit row that goes with it: it is evidence, not diagnosis.

---

## 3. What gets logged, what does not, and what never

### 3.1 Events that must always leave a record

Each one with its `event`, its level and its metric counterpart. None is optional: if the
line is not there, the system has a declared blind spot.

| Event | `event` | Level | Where | Why it is mandatory |
|---|---|---|---|---|
| Reservation creation | `reservation.created` | INFO | `CreateReservationTransaction` | It is the fact the business sells. Without it there is no way to reconstruct a complaint |
| Confirmation | `reservation.confirmed` | INFO | `ConfirmReservationService` | A state change with a money effect |
| Modification | `reservation.modified` | INFO | `ModifyReservationTransaction` | Changes an itinerary that was already sold |
| Cancellation | `reservation.cancelled` | INFO | `CancelReservationService` | The most frequent complaint is "I did not cancel". Log + audit row + event |
| Authentication failure | `auth.failed` | WARN | `ProblemDetailAuthenticationHandlers` (**new**) | Credential stuffing detection. It does not exist today |
| Permission rejection | `auth.denied` | WARN | `ProblemDetailAuthenticationHandlers` / `ScopeViolationException` | Attempt to access someone else's resource |
| Quota exceeded | `rate.limited` | WARN | `RateLimitFilter:155` | Already exists. The counter is added (§4) |
| Circuit opening | `circuit.state` | WARN | `Circuit:93` | Already exists. One transition, not a log per blocked call |
| Degraded response | `degraded.served` | WARN | `DegradationRecorder:72` | Already exists, and it is the only path through which a fallback goes out |
| No fallback possible | `degraded.exhausted` | WARN | `DegradationRecorder:90` | Already exists |
| Message to dead letter (producer) | `outbox.dead_lettered` | ERROR | `JdbcEventOutbox:269` / `OutboxDispatcherService:184` | Notification lost until manual intervention |
| Message to dead letter (consumer) | `consumer.dead_lettered` | ERROR | `ReservationEventListener:108,124` | Same |
| Manual requeue | `outbox.requeued` | INFO | `JdbcEventOutbox:361,370`, `RabbitDeadLetterQueue:131` | It is a human action on production data: it has to be written down |
| Unhandled error | `unhandled.error` | ERROR | `ReservationExceptionHandler:252` | The user got a 500 |
| Startup wiring | `startup.wiring` | INFO / WARN | `MessagingConfiguration`, `CacheConfiguration`, `AdapterConfiguration`, `JwtDecoderFactory`, `PiiCipher` | Half a dozen lines once per process that say whether the broker is off, whether the cache is the in-memory one or whether the encryption key is the development one. It is the first place you look when "it does not work in this environment" |

### 3.2 What is noise and is not written

| What | Why not | What replaces it |
|---|---|---|
| One `INFO` per catalog query | 8 per `POST` on a round trip with a stopover: **more lines for the detail than for the fact** | `DEBUG` per call (`event=catalog.call`), a fan-out summary at `DEBUG`, and the `reservations.catalog.*` metrics from §4, which answer the same thing in aggregate |
| Cache hit/miss | Up to 16 per `POST` | `reservations.cache.gets{result}`, which already exists |
| Relay tick with no work | 17,280 lines/day saying "I did nothing" | The `if (result.total() > 0)` already written, plus the `reservations.outbox.pending` gauge |
| `WARN` per tick during a broker outage | 720 identical lines in one hour | `DEBUG` (it already is, with the comment explaining it) + the circuit transition, which is logged once |
| Method entry/exit, `"entering create()"` | The time between spans is told by the trace, and the access log already gives the total duration | §5 |
| Request and response bodies | It is where the passengers live. It also drives up the cost | The contract is in OpenAPI; what the request did is in the domain event |
| Business 404s and 409s | They are correct responses | `http.server.requests{status}` |
| Orchestrator health checks | Every 10 s per instance | They are excluded by path in `RequestLogFilter`, and they come in through port 9090 anyway |

### 3.3 Sensitive data policy

The floor is `PiiMasker` and `LogSanitizer`, which already exist. What this design adds is that the
rule is **per field and not up to the judgment of whoever writes the line**.

| Field | Treatment | Why |
|---|---|---|
| Passenger document | **omitted** | There is no operations problem that is solved by seeing a document in a log. `PiiMasker.redact()` already says so |
| Passenger first and last name | **omitted** | Same. What is written is the **count** of passengers |
| Passenger date of birth | **omitted** | Special-category data combined with the name; on its own it is useless |
| Requester email | **omitted from the logs**; masked as `an***@example.com` only where it already is (`UserPersistenceAdapter:80`, at `DEBUG`) | The log carries `actorId`/`userId`, which is the internal id. The masked email can still be correlated across records and is not needed to operate |
| Email in the audit table | **written in clear text** | The audit trail is another piece: it lives in our database, under the same treatment as the rest of the user's data, and its reason for being is to identify unambiguously who did what. It does not leave the perimeter the way the logs do |
| `Authorization`, any JWT or fragment | **never** | A token in a log is a valid credential replicated to an indexed system. Not even the first characters: the `kid` and the `sub` are enough to identify the session if needed |
| `reservations.security.pii.key` | **never** | It is the key the documents are encrypted with. `PiiCipher:85` already warns about the use of the development one **without printing it** |
| Database, Redis and broker passwords | **never** | They come from the environment; no log reads them |
| `clientIp` | **written**, only in `event=http.request` and in the audit trail, with 30-day retention | It is personal data, and it is the only identifier with which abuse is investigated and a rejection is defended. The cost is bounded by restricting where it appears and for how long, not by masking it: half an IP is useless |
| `correlationId` | **written** | The system generates it or validates it against `[A-Za-z0-9_-]{8,64}` before accepting it. It is not personal data and it is the seam of everything |
| Idempotency key | **masked**: `sha256(key)` truncated to 12 hex | Today it is written in clear text (`CreateReservationTransaction:109`, `ReservationController:349`) and **it is a value chosen by the client**: nothing prevents an integrator from putting an email or a card number there. The hash keeps the only thing that is useful —being able to say "it is the same key"— no matter what the client put inside |
| Itinerary origin, destination and dates | **written**, but never on the same line as a passenger identifier | On its own it is operational data. Tied to a person it is their trip: it is exactly the distinction that `LoggingEventPublisher:51` vs `:53` already makes, where the full payload goes to `DEBUG` |
| Event `payload` | **`DEBUG`**, never `INFO` | It carries route and date tied to the user. It is already like that in `RabbitEventPublisher:107` and `LoggingEventPublisher:53`. The design ratifies it and adds that `DEBUG` is off in production by configuration, not by habit |
| Third-party error bodies | **written after going through `LogSanitizer`**, truncated to 256–512 | It is data of external origin: it can carry line breaks that fabricate fake records. `DegradationRecorder` and `RestCityCatalogClient` already do it |
| `http.route` | **the template is written**, not the URI | `/v1/reservations/{reservationId}`, not `/v1/reservations/10241`. In the log the concrete URI is tolerable; in a metric label it is one series per reservation (§4.4) |

With JSON, also, the vector that `LogSanitizer` mitigates stops existing structurally: a
`\n` inside a value is an escaped character inside a field, not a record
separator. The sanitizing **stays the same**, because the class `javadoc` already explains that the
log viewer is not the only one that reads these lines, and because truncation is still a
cost defense.

---

## 4. Metrics catalog

The catalog has to be able to answer six questions, ordered from the outside
in: **how many reservations per minute**, **what percentage fails**, **how long the
`POST` takes**, **how long the catalog takes**, **how many responses came out degraded**, **how much
lag the outbox has**. Three already have a partial answer in the code; the other three do not.

### 4.1 What already exists and is kept

| Name | Type | Labels | What question it answers | Status |
|---|---|---|---|---|
| `reservations.cache.gets` | counter | `cache`, `result`∈{hit,miss} | Is the cache useful? When did it stop being useful? | exists |
| `reservations.cache.puts` / `.evictions` | counter | `cache` | Is it filling up and evicting? (the compose's `maxmemory 30mb`) | exists |
| `reservations.cache.errors` | counter | `cache`, `operation` | Is Redis failing even though its health is turned off on purpose? | exists |
| `reservations.cache.size` | gauge | `cache` | Size of the in-memory fallback | exists |
| `reservations.outbox.enqueued` / `.claimed` / `.dispatched` | counter | — | Relay throughput | exists |
| `reservations.outbox.failed` | counter | `failure`∈{transient,permanent} | Is the retry budget being spent? | exists |
| `reservations.outbox.deferred` | counter | — | Messages released without spending an attempt | exists |
| `reservations.outbox.pending` | gauge | — | How many facts are waiting to go out | exists |
| **`reservations.outbox.lag`** | gauge (seconds) | — | **How much lag the outbox has** — question 6 | exists |
| `reservations.outbox.dead` | gauge | — | Lost notifications waiting for intervention | exists |
| `reservations.outbox.dispatched.retained` | gauge | — | Whether the daily purge is running | exists |
| `reservations.outbox.dispatch.skipped` / `.probes` | counter | — | How long the relay was gated by the circuit | exists |
| `reservations.messaging.consumed` | counter | `type`, `outcome` | Consumer throughput and result | exists |
| `reservations.messaging.out-of-order` / `.dead-lettered` | counter | `type`, … | Health of the idempotent consumer | exists |
| `reservations.messaging.dlq.depth` | gauge | — | Depth of the consumer's DLQ | exists |
| `reservations.messaging.enabled` | gauge 0/1 | — | Whether the real publisher is wired (`LoggingEventPublisher` is a silent loss outside local) | exists |
| `reservations.catalog.errors` | counter | `kind`∈{circuit_open,bulkhead_full,throttled,retries_exhausted,integration} | What is happening to the catalog, and in particular `kind=integration`, which is the one that needs a person | exists |
| `reservations.catalog.retries` | counter | — | How much retrying is going on | exists |
| `reservations.catalog.budget_exhausted` | counter | — | Cities abandoned because of the itinerary budget | exists |
| `reservations.catalog.fanout` | **timer** | — | How long it takes to resolve the **whole** itinerary | exists |
| `reservations.degraded.responses` | counter | `dependency`, `reason` | How many degradation **events** there were | exists |
| `reservations.degraded.stale.age` | timer | `dependency` | How old the data we serve is | exists |
| `reservations.degraded.exhausted` | counter | `dependency`, `reason` | How many requests had no fallback and failed outright | exists |
| `resilience4j.circuitbreaker.*` | gauge/timer | `name`, `state`, `kind` | State and transitions of each circuit | exists (via `resilience4j-micrometer`) |
| `jvm.*`, `hikaricp.*`, `process.*` | various | — | Memory, GC, and **the 20-connection pool**, which is the resource the resilience design identifies as the one that runs out | exists (autoconfigured by Actuator) |

### 4.2 What is missing and has to be added

| Name | Type | Labels | What question it answers and what decision it enables | Status |
|---|---|---|---|---|
| `http.server.requests` **with histogram** | histogram | `method`, `uri` (template), `status`, `outcome`, `exception` | **Questions 2 and 3.** Actuator creates the meter on its own, but today it only publishes `count`/`sum`/`max`: without `percentiles-histogram` **an aggregated p95 across instances cannot be calculated**, and therefore you cannot alert on latency. Decision: if the `POST` p95 goes over the SLO, look at `reservations.catalog.call` to know whether it is the catalog or us | **add** (configuration only) |
| `reservations.operations` | counter | `operation`∈{create,confirm,modify,cancel,get,list}, `outcome`∈{ok,duplicate,conflict,not_found,denied,rejected,degraded,unavailable} | **Questions 1 and 2**, in business language. `http.server.requests` does not distinguish a 409 from a stale `If-Match` —which is the system working— from a 503 because the catalog is down. Decision: if `conflict` goes up, the problem is the contract with the frontend; if `unavailable` goes up, it is a dependency | **add** |
| `reservations.catalog.call` | **timer** | `outcome`∈{found,absent,unavailable,throttled,integration,circuit_open,bulkhead_full} | **Question 4.** Today only the whole itinerary is measured (`fanout`), which with 8 cities in parallel hides whether one took 6 s or all eight took 700 ms. Decision: separate "the catalog is slow" from "our budget is short" | **add** |
| `reservations.requests.degraded` | counter | `dependency`, `route` (template) | **Question 5**, and it is not the one that already exists. `reservations.degraded.responses` counts **events**: a `POST` with three cities served from *stale* increments it three times. This one counts **responses**, once per request, from `DegradationHeaderFilter`, which already has the deduplicated list in `Degradation.sources()`. Decision: "4 % of responses came out degraded" is a sentence you can say to a product team; "there were 1,200 degradations" is not | **add** |
| `reservations.security.auth.failures` | counter | `reason`∈{no_token,invalid_token,forbidden} | Is there a credentials campaign? Today the 401 leaves neither log nor metric. Decision: if it crosses the threshold, look at `clientIp` in the logs and block at the edge | **add** |
| `reservations.security.rate_limited` | counter | `method`, `route` (template) | Is the rate limiter holding back legitimate traffic or abuse? `RateLimitFilter:155` only logs. Decision: raise or lower the quota | **add** |
| `reservations.outbox.dispatch.duration` | timer | — | Does the relay round fit comfortably in the 5 s interval? Decision: lower the `batchSize` before the rounds overlap | **add** |
| `reservations.catalog.inflight` | gauge | — | Bulkhead occupancy. Decision: size it | **add** |

### 4.3 Common labels

A `MeterRegistryCustomizer` in `infrastructure/config` adds to **every** meter:
`application=flight-reservations`, `env=${reservations.environment}`,
`instance=${HOSTNAME}`. They are the three that let two environments write to the same
Prometheus without mixing and let a panel say "this instance is the bad one".

`instance` is the only common label whose cardinality depends on the deployment: it is bounded
by the size of the fleet, but in an environment with aggressive autoscaling and ephemeral pods it
turns into series churn. It is noted: if the fleet goes past ~50 instances, `instance`
is removed from the common labels and the scraper is left to set it as `pod`, where
the retention of dead series is handled by Prometheus.

### 4.4 Cardinality: the rule and the forbidden values

**Rule:** a label can only take values from a set enumerated in the code. If
you have to look at the database to know what values it can take, it is not a label.

| Value | Label? | Why |
|---|---|---|
| `reservationId`, `userId`, `messageId`, `correlationId` | **forbidden** | One series per reservation. With 5,000 reservations/day and 30 days of retention, a single counter turns into 150,000 series |
| Email, document, client IP | **forbidden** | Unbounded, and also personal data replicated to a system with its own retention |
| City IATA code | **forbidden** | ~9,000 possible values and the client chooses them in the request body: it is cardinality controlled by a third party. Today the code is **not** a label in any metric (`reservations.catalog.errors` uses `kind`) and it stays that way. Which city failed is answered with the log, which does carry it |
| Concrete URI (`/v1/reservations/10241`) | **forbidden** | Same as the id. That is why `route` is always the `HandlerMapping` template, which has 6 values |
| Exception message | **forbidden** | Free text, often with the value that caused the error inside |
| `operation`, `outcome`, `kind`, `reason`, `dependency`, `cache`, `type`, `failure`, `state` | allowed | Enums in the code. The largest is the `outcome` of `reservations.operations`, with 8 values |
| HTTP `status` | allowed | Bounded by the set of responses the API knows how to produce (~10) |
| `route` (template) | allowed | 6 business routes |

**Resulting budget**, per instance: `http.server.requests` dominates, with ~7 method and route
combinations × ~10 statuses × ~35 histogram buckets ≈ **2,500 series**. All the rest
of the catalog —including the 8 new metrics— adds up to less than 300. Total **~2,800 series per
instance**, which a local Prometheus absorbs without special configuration and which leaves room
to grow without revisiting the decision.

What has to be watched is the histogram: it is the only meter whose cost multiplies by the
number of buckets. That is why it is defined with **explicit SLOs** and not with plain
`percentiles-histogram`: 200 ms, 500 ms, 1 s, 2 s, **4 s**, **4.5 s** and 8 s. The two
in the middle are not odd numbers by accident —they are the `POST` and `PUT` targets set by
`docs/resilience/design.md` §6 and that `LatencyBudgetTest` holds as constants—, and having
a bucket right at the target is what makes the percentage of requests within the SLO
a direct reading and not an interpolation. Seven buckets, not Micrometer's ~70 by
default.

---

## 5. Traces

### 5.1 The decision: yes, with a small and explicit scope

**The system needs distributed traces.** The obvious objection —"it is a single service, the
`correlationId` is enough"— is correct for five of the six paths and false for the one that hurts
the most.

The case that justifies it is in `BudgetedCityCatalogFanout`: a `POST` with a stopover resolves
up to 8 cities **in parallel, on virtual threads, against a shared time
budget**, and each city goes through three decorators (`Retrying` → circuit + bulkhead →
`RestClient`) plus a cache with a grace window. When that `POST` takes 3.2 s, the operational
question is *which of the eight used up the budget and in which decorator the time went*.
With logs, that is eight `DEBUG` lines with no guaranteed order among them and no individual
duration; you have to reconstruct the parallelism by hand reading timestamps. With a trace it is
a bar chart. It is exactly the kind of problem traces exist for, and
this system has it by design, not by accident.

The other two arguments, smaller but real: the asynchronous hop
`request → outbox → relay → broker → consumer` is followed today by `correlationId`, which says
*that* it happened but not *how long each leg took* —and the outbox lag is an aggregated metric that
is useless for a single case—; and the system is one step away from no longer being a single service
(the catalog is already a separate process).

What does **not** justify traces, and that is why the scope is small: the `GET` by id, the list,
and any path that only touches the database. There `http.server.requests` + the Hikari gauges
answer everything, and a span per JDBC statement would multiply the trace volume by ten
to say what the pool already says.

### 5.2 What a span is, and where each one starts and ends

| Span | Kind | Starts | Ends | Attributes |
|---|---|---|---|---|
| `POST /v1/reservations` | SERVER | Spring MVC observation filter, when the request comes in | When the response is committed | `http.route`, `http.status_code`, `actor.id`, `degraded` |
| `catalog.fanout` | INTERNAL | `BudgetedCityCatalogFanout.resolve`, before handing out the work | In the `finally`, next to the `fanout.record(...)` that is already there | `catalog.cities` (count), `catalog.budget_ms`, `catalog.out_of_budget` |
| `GET /city/{code}` | CLIENT | `RestCityCatalogClient.findByCode`, per city and **per attempt** | When the response is classified or the exception is thrown | `city.code`, `attempt`, `http.status_code`, `outcome` |
| `db.transaction` | INTERNAL | When the use case's transaction is opened | On commit or rollback | `db.operation`, `reservation.id` |
| `outbox.publish` | PRODUCER | `OutboxDispatcherService.publish`, per message | When the publisher confirm is acknowledged | `messaging.message_id`, `messaging.type`, `attempt` |
| `reservation-events process` | CONSUMER | `ReservationEventListener.onMessage` | When the message's destination is decided | `messaging.message_id`, `outcome`, `round` |

A span is **not** a method: it is a stretch with a duration that someone may want to explain.
Instrumenting every class in `application` would produce 40-span traces where 36 are
nanosecond calls, and the chart becomes unreadable exactly when it is needed.

The technical piece that has to be solved —and that is already a bug today, without traces— is
**propagation to the virtual thread**. `CompletableFuture.supplyAsync(..., workers)` carries neither the
MDC nor the trace context. With `io.micrometer:context-propagation` (which the Spring
Boot BOM already manages) it is captured once on the calling thread and restored in each task:

```java
ContextSnapshot snapshot = ContextSnapshotFactory.builder().build().captureAll();
futures.add(CompletableFuture.supplyAsync(snapshot.wrap(() -> …), workers));
```

A single `wrap` fixes both things: the missing `correlationId` in the catalog `WARN`s
(gap 1 from §0) and the parent of the client span.

### 5.3 Outward propagation

**Toward the catalog, over HTTP.** **W3C Trace Context** format (`traceparent`,
`tracestate`), which is the default of Micrometer Tracing with the OpenTelemetry bridge. It is
injected with a `ClientHttpRequestInterceptor` on the `RestClient` in
`AdapterConfiguration`, together with **`X-Correlation-Id`**, which is not propagated today either. Today's
`api-catalog` is a third-party container that ignores both headers: the trace
ends at our client span and that already solves the §5.1 case. The day the catalog
is ours, the trace continues on its own without touching this code.

**Toward the consumer, through the broker.** The `EventEnvelope` already carries `correlationId`;
**`traceparent`** is added as one more envelope field —not as an AMQP header— for the
same reason the `correlationId` travels there: the envelope is the message contract and
survives a change of broker. The relay writes it when dispatching and `ReservationEventListener`
reads it and opens the consumer span as a **remote child** of the producer span.

There is a nuance worth writing down: between the `POST` and the dispatch up to 5
seconds go by, and the server span has already closed. The `outbox.publish` span is not a child of the HTTP span
—it would be a span that starts after its parent ended—: it hangs from the relay round's
span and carries a **span link** to the context of the original request. It is the construct that
OpenTelemetry defines for exactly this case and it is what makes the request's trace
show "a message that was dispatched later came out of here" without lying about the durations.

### 5.4 Relationship with the `correlationId`: they coexist, and neither replaces the other

| | `correlationId` | `traceId` |
|---|---|---|
| Who generates it | `CorrelationIdFilter`, or the client if it sends one with a valid format | Micrometer Tracing |
| Coverage | **100 % of requests, always** | Only sampled requests |
| Where it lives besides the log | Response header, `correlation_id` column of the `audit_log` table, `EventEnvelope` field | Only in the tracing backend and in the MDC |
| What it is for | Going from a passenger's complaint —who has the header— to their log lines and their audit row | Seeing the timing chart of a request |
| Lifetime | That of the log and the audit trail (years) | That of the trace (days) |

**The `correlationId` is not replaced by the `traceId`.** The reason is concrete: sampling.
With 10 % sampling, 90 % of `traceId`s do not exist in any backend, and the
`correlation_id` column of the audit table —which is a compliance artifact with a retention
of years— would end up pointing to traces that were never stored. An identifier that sometimes does not
resolve is useless for what the audit trail needs.

Both fields are in the MDC and on every log line, so the pivot is direct: from the
complaint's `correlationId` you get to the log, from the log you read the `traceId`, and if that trace was
sampled you open it in Tempo from the same Grafana.

**Sampling:** `1.0` locally (everything, to be able to see what is being built) and `0.1` in
production. 10 % is enough to characterize latency; for the individual cases there is
the log, which is 100 %. Sampling by error —always keeping the traces that
failed— is *tail sampling* and is not done in the application: it is a collector decision, and
it is noted as the next step when there is volume that justifies it.

### 5.5 What not doing it yet would cost

If the decision were to postpone —and it is defensible, because it is the most expensive leg of the three—, the
trigger to discuss it again would be any of these three, and they are worth writing
down: **(a)** the catalog becoming a service of our own, **(b)** a
second service appearing that consumes `reservations.events` and takes part in the same business flow,
or **(c)** the `POST` p95 violating its SLO more than once with a cause that cannot be attributed
with `reservations.catalog.call`. This design chooses not to wait for (c), because the budgeted fan-out
already exists today and (c) is a matter of time.

---

## 6. Alerts

Six alerts. The criterion for one to exist is that it can answer **what is broken for
the user** and **what whoever receives it does**; if either answer is "we have to
investigate", it is not an alert, it is a panel.

Two severities: **P1 wakes someone up** (page, at any hour) and **P2 opens a
ticket** (seen during working hours).

| # | Alert | Metric and threshold | Window | Sev. | What is broken for the user | Expected action |
|---|---|---|---|---|---|---|
| 1 | **Catalog integration broken** | `rate(reservations_catalog_errors_total{kind="integration"}[5m]) > 0` | 5 min | **P1** | No `POST` or `PUT` can complete: it is the only catalog failure that **has no fallback** and it is propagated as a 502. Nobody can create or modify a reservation | Check the catalog's credential and contract. It is a provider change or an expired credential: it does not fix itself and no retry improves it |
| 2 | **Writes are failing** | `sum(rate(http_server_requests_seconds_count{uri=~"/v1/reservations.*",method=~"POST\|PUT\|DELETE",status=~"5.."}[10m])) / sum(rate(http_server_requests_seconds_count{uri=~"/v1/reservations.*",method=~"POST\|PUT\|DELETE"}[10m])) > 0.02` | 10 min | **P1** | More than 1 in 50 attempts to book, modify or cancel ends in an error. The user sees a form that fails and retries, multiplying the load | Look at `reservations.operations{outcome}` to separate database, catalog and our own defect. If it is the database, look at `hikaricp.connections.pending` |
| 3 | **The `POST` went over budget** | `histogram_quantile(0.95, rate(http_server_requests_seconds_bucket{uri="/v1/reservations",method="POST"}[10m])) > 4` | 15 min | **P1** | Creating a reservation takes longer than the ceiling the design set for 1 in 20 users. At that point people abandon the form or submit it twice | Compare with `reservations.catalog.call` and `reservations.catalog.fanout`: if the catalog is slow, lower the itinerary budget to fall back to *stale* sooner; if not, it is the database |
| 4 | **Notifications are not going out** | `reservations_outbox_lag > 300` | 10 min | **P1** | A passenger booked and has not received the confirmation email for more than 5 minutes. The reservation exists and is correct: what is missing is for the user to find out | Look at the broker circuit state and `reservations.outbox.dispatch.skipped`. If the broker is down, there is nothing to do but confirm it: the outbox drains on its own when it comes back. If the broker is healthy and the lag keeps rising, the relay is stuck |
| 5 | **There are dead notifications** | `increase(reservations_outbox_dead[30m]) > 0` or `reservations_messaging_dlq_depth > 0` | 30 min | P2 | One or more passengers will **never** receive their notification without manual intervention. There is no pending retry: the message used up its budget | Inspect with `/actuator/outbox` and `/actuator/messaging-dlq`, understand why it died and requeue. It is the flip side of these two endpoints, which exist for this |
| 6 | **Credential pressure** | `rate(reservations_security_auth_failures_total{reason="invalid_token"}[10m]) > 5` and `> 20×` the previous day's baseline | 15 min | P2 | Nothing yet. It is the alert that arrives **before** something breaks: someone is trying tokens against the API | Look up the `clientIp` of the `event=auth.failed` entries in the logs, block at the edge or lower the rate limiter quota. If `auth.denied` entries with valid tokens show up, escalate to P1 |

There is no alert equivalent to number 3 for the `PUT`, and the omission is deliberate: the design's
target is 4.5 s and the worst case measured today is **7.1 s** (partial finding 12 in
`docs/resilience/implementation.md`). An alert against a ceiling the system does not meet yet
is an alert that always fires, and an alert that always fires stops being read. The
`PUT` goes on the panel from day one, and the alert is written the day the 2.6 s of the
previous read are cut down. The histogram with the bucket at 4.5 s is what will make it possible to
verify that cut.

### 6.1 What is **not** alerted on, on purpose

This list is part of the design, not an omission:

- **Redis down.** The cache is optional by design and its health indicator is turned off precisely
  so that it does not take the instance out of rotation. A Redis outage shows up in
  `reservations.cache.errors` and in the circuit, and reaches the user as latency, which is what
  alert 3 measures. Alerting on Redis would mean waking someone up for a component whose
  only contribution is saving time.
- **RabbitMQ down.** Same reasoning, and it is explicit in `application.yml`: the real
  damage is measured by `reservations.outbox.lag`, which is alert 4. The broker can be down
  for ten minutes with no consequence for anyone.
- **Open circuit.** An open circuit is the system **working**: it decided to stop
  paying for timeouts. What matters is whether the degradation reached the user, and that is measured by
  alerts 1 and 3. A circuit that stays open for hours does deserve a review, but as a panel, not
  as a page.
- **4xx rate.** A 409 from a stale `If-Match` or a 404 for someone else's reservation are the API
  doing its job. They are looked at in `reservations.operations{outcome}` when they change
  shape, not when they exist.
- **Degraded responses.** `reservations.requests.degraded` is the panel that is opened when
  any of the previous alerts arrives, and it is what is shown to the product team to
  decide whether the fallback is acceptable. It does not trigger anything on its own: a degraded response
  is a response.
- **Cache hit rate.** It is an efficiency metric, not a health metric.

Process availability (liveness/readiness) does not appear in the table because Prometheus does not
handle it: it is handled by the `/actuator/health/{liveness,readiness}` probes that
are already enabled, and by the orchestrator, which restarts and takes out of rotation before an
alert gets a chance to be evaluated.

---

## 7. What changes in the code and in the `compose`

### 7.1 Per package

| Package / file | What happens | Detail |
|---|---|---|
| `pom.xml` | **added** | `net.logstash.logback:logstash-logback-encoder` (Apache 2.0, pinned version: the Boot BOM does not manage it), `micrometer-tracing-bridge-otel` and `io.opentelemetry:opentelemetry-exporter-otlp` (both managed by the BOM), `io.micrometer:context-propagation` (same). The `build-info` goal of the Spring Boot plugin is added, so that the `version` field of the log comes from the build and not from a constant |
| `src/main/resources/logback-spring.xml` | **added** | The file that does not exist today. Composite encoder with explicit providers —`timestamp`, `logLevel`, `loggerName` (abbreviated), `message`, `threadName`, `mdc`, `keyValuePairs`, `stackTrace` with `ShortenedThrowableConverter`— and `<customFields>` with `service`, `env`, `version`, `instance`. Explicit providers and not the encoder defaults: the defaults change between library versions and the log schema is a contract |
| `application.yml` | **modified** | `reservations.environment: ${APP_ENV:local}`; `management.metrics.distribution.percentiles-histogram.http.server.requests: true` with explicit `slo` (200 ms, 500 ms, 1 s, 2 s, **4 s**, **4.5 s**, 8 s); `management.tracing.sampling.probability: ${TRACING_SAMPLING:1.0}`; `management.otlp.tracing.endpoint`. `logging.level.com.twa.reservations: INFO` **is kept as is** |
| `infrastructure/logging/PiiMasker` | **kept** | No changes |
| `infrastructure/logging/LogSanitizer` | **kept** | No changes. The javadoc that says "this does not replace the real solution, which is logging in JSON" now describes something that has been done; the paragraph is updated and the class is kept |
| `infrastructure/logging/IdempotencyKeyDigest` | **added** | `sha256(key)` truncated to 12 hex, for the two calls that write the key in clear text today |
| `infrastructure/logging/RequestLogFilter` | **added** | The `event=http.request` line. It goes after `CorrelationIdFilter` and **wraps** `DegradationHeaderFilter`, so that the `degraded` list is complete when it writes. It excludes `/actuator/**` |
| `infrastructure/logging/MdcTaskDecorator` | **added** | `TaskDecorator` on the `ThreadPoolTaskScheduler` in `SchedulingConfiguration`: it sets `correlationId=job-<name>-<uuid>` and `job=<name>` on entry and removes them in the `finally`. Centralized there and not in each `@Scheduled`, so that a new task cannot be born without an id |
| `infrastructure/security/CorrelationIdFilter` | **kept** | No changes. It is the piece that was already right |
| `infrastructure/security/ProblemDetailAuthenticationHandlers` | **modified** | It gains the `WARN` with `event=auth.failed` / `auth.denied` and the `reservations.security.auth.failures` counter. It still tells the client nothing about the reason: the reason goes to the log, which is what its own javadoc already promises and does not deliver today |
| `infrastructure/security/RateLimitFilter` | **modified** | The `reservations.security.rate_limited` counter is added. The `WARN` is kept as is, including the decision not to write the identity |
| `infrastructure/adapter/out/airport/BudgetedCityCatalogFanout` | **modified** | `ContextSnapshot.wrap()` around each task. It is the fix for gap 1 from §0, and it is worth it on its own even if traces were not added |
| `infrastructure/adapter/out/airport/catalog/RestCityCatalogClient` | **modified** | The 10 `log.*` move to the fluent form with `event=catalog.call` and its fields; the `reservations.catalog.call` timer is registered here; the `RestClient` interceptor injects `traceparent` and `X-Correlation-Id` |
| `infrastructure/adapter/in/rest/DegradationHeaderFilter` | **modified** | In the `finally` it already has, it increments `reservations.requests.degraded` once per dependency and per **response** |
| `infrastructure/adapter/in/scheduling/*` | **modified** | Only the shape of the logs (`event=outbox.relay.tick`, `messaging.purge`) and the duration timer. The circuit gate logic and the `if (result.total() > 0)` are not touched |
| `infrastructure/adapter/out/messaging` + `out/outbox` | **modified** | `traceparent` as a field of the `EventEnvelope`; producer span. The envelope's `correlationId` and its restoration in the MDC are already there and are not touched |
| `infrastructure/adapter/in/messaging/ReservationEventListener` | **modified** | It opens the consumer span from the envelope's `traceparent`. The existing MDC handling is kept |
| `infrastructure/adapter/out/audit/JdbcAuditTrailAdapter` | **kept** | The audit trail is still a piece separate from the logs, in the database, with its own transactional semantics. It is not touched |
| `infrastructure/config/ObservabilityConfiguration` | **added** | The `MeterRegistryCustomizer` with the common labels and the registration of the new meters that have no natural owner |
| `application/service/*` | **modified** | The 14 `log.*` move to `log.atInfo().addKeyValue(...)`. **Only `org.slf4j`**: no Logback, no logstash, no Micrometer. The layer does not know that the log is JSON |
| `domain/**` | **kept** | The domain still does not log: today it does not have a single `Logger` and that becomes verified |
| `HexagonalArchitectureTest` | **modified** | Two new rules: `domain` cannot depend on `org.slf4j` (observability is infrastructure, and the domain does not even know it exists), and `domain`+`application` cannot depend on `ch.qos.logback..`, `net.logstash..`, `io.micrometer..`, `io.opentelemetry..` or `infrastructure.logging..`. Both pass with today's code: they are locks, not fixes |

The new ArchUnit rule is what makes the hexagonal constraint verifiable
and not a convention. Without it, the most convenient way to write a structured field from an
application service is to import `net.logstash.logback.argument.StructuredArguments.kv`, and
from then on the use case knows the log format.

### 7.2 What is added to `compose.yaml`

Four containers, all OSS and free, all behind a **profile** so that the usual
`docker compose up -d` keeps starting only what is needed to run the
application:

```bash
docker compose --profile observability up -d
```

| Service | Image | Port (loopback) | What for |
|---|---|---|---|
| `prometheus` | `prom/prometheus:v3.1.0` | `127.0.0.1:9091` | Scrapes `/actuator/prometheus` every 15 s and evaluates the rules from §6 |
| `grafana` | `grafana/grafana-oss:11.5.1` | `127.0.0.1:3000` | The panels. Datasources and dashboards **provisioned from files** in `docker/grafana/provisioning/`: nobody uses a Grafana that has to be configured by hand after every `down -v` |
| `loki` | `grafana/loki:3.3.2` | `127.0.0.1:3100` | Log index. With the JSON from §1, `correlationId` and `event` are direct query labels |
| `tempo` | `grafana/tempo:2.7.0` | `127.0.0.1:4318` (OTLP/HTTP) | Traces from §5 |

Details that are not decorative:

- **All four are published only on loopback**, just like Redis and RabbitMQ and for the same
  reason that `compose.yaml` already explains for those two. A Grafana without a password reachable
  from the network is a console with read access to everything.
- **Prometheus has to be able to reach port 9090 of the application, which runs outside
  Docker** (`mvn spring-boot:run`). That is solved with
  `extra_hosts: ["host.docker.internal:host-gateway"]` and a
  `host.docker.internal:9090` target in `prometheus.yml`. It is the detail that makes this work
  on Linux and not only on Docker Desktop.
- **The management port is still not published to the outside.** What changes is that now a
  container on the local network can reach it; the API surface on 8080 is not touched. It is the
  same decision that `application.yml` already justifies for the `prometheus` endpoint.
- **Logs reach Loki through a file**, not through a network appender in the application: the
  application writes JSON to `stdout` and that is it. An appender that sends logs over TCP adds a
  new failure mode —what happens when the log backend does not respond— inside the process that
  you are trying to observe. Locally, `grafana/alloy` reads the redirected file; in a
  real deployment the node agent does it.
- **No Alertmanager locally.** The rules from §6 live in
  `docker/prometheus/rules/reservations.yml` and you can see them fire in Prometheus's *Alerts*
  tab, which is what you need to write and test them. Who gets the
  page is a decision of the environment, not of the repository, and adding a fifth container for
  that buys nothing.
- **Resource cost**: the four containers at rest are ~600 MB of RAM. That is why there is a
  profile: the everyday `compose.yaml` keeps starting four services, not eight.

None of this requires an account. Prometheus, Grafana OSS, Loki and Tempo are Apache 2.0 /
AGPLv3 and run entirely locally. The Grafana Cloud free tier alternative is noted
as the destination for a real environment —50 GB of logs and 100 k series fit comfortably in the
volume from §8— but it is not needed to run the project.

---

## 8. The cost of the schema

The constraint asks for it explicitly, and it is the part of the design that is most easily left out: **a
logging schema is a cost decision as much as an observability one.**

### 8.1 How many lines per operation

| Operation | Lines at `INFO` | Which ones |
|---|---|---|
| `POST /v1/reservations` (happy, 8 cities) | **2** | `http.request` + `reservation.created` |
| `POST` that came out degraded | 3–4 | the two above + `degraded.served` per dependency |
| `GET` by id / list | **1** | `http.request` |
| `PUT` / confirmation / cancellation | **2** | `http.request` + the domain event |
| Relay round with work | **1** | `outbox.relay.tick` |
| Relay round with no work | **0** | the `if (result.total() > 0)` already written |
| Consumed message | **1** | `consumer.applied` (the `JdbcNotificationDeliveryLog` line goes down to `DEBUG`, §2.1) |
| Daily purge | 1/day | |

The **8 catalog queries of a `POST` produce no `INFO` line**. It is the decision
the constraint points to: `event=catalog.call` lives in `DEBUG`, and what stays on in
production is `reservations.catalog.call` (the timer) and `reservations.catalog.errors`, which
answer "how long it takes" and "how many fail" without writing 40,000 lines per day to say it.
When one fails, the line is written: `WARN` or `ERROR`, which are exceptional by
definition.

### 8.2 The volume

With a scenario of **5,000 reservations and 100,000 HTTP requests per day** —a ratio of 20
reads per write, which is typical of a reservations API with a frontend that
lists and queries:

| Source | Lines/day |
|---|---|
| `http.request` | 100,000 |
| Domain events (5,000 creations + ~4,000 confirmations + ~1,500 modifications and cancellations) | 10,500 |
| Relay rounds with work | ~8,000 |
| Consumed messages | 10,500 |
| `WARN` + `ERROR` (~1 % of requests) | ~1,500 |
| Startup and purge | ~50 |
| **Total** | **~130,000** |

At **~450 bytes per record** —measured on the examples in §1.4, which are real records
of the schema and not an estimate— that gives **~59 MB/day**, **~1.8 GB/month uncompressed**. Loki
and any backend compress repetitive JSON at close to 10:1, so the real storage
is around **180 MB/month**. With 30 days of retention, it fits on a laptop's disk and it fits
in the free tier of any SaaS with two orders of magnitude of margin.

### 8.3 Why it is acceptable

The JSON record weighs **~2.5 times** what the text line Spring Boot writes today does
(~180 bytes). That is what is paid, and it is paid for three concrete things: that
`correlationId`, `event` and `reservationId` are indexed fields and not a substring that has
to be parsed with a regular expression; that the schema survives a change in the message's
wording; and that a line break in a third-party error body can no longer fabricate
a fake record.

The real margin is in what is **not** written:

- One `INFO` per catalog query would add **40,000 lines/day (+31 %)** to say what
  two metrics already say better.
- `DEBUG` turned on for the whole package would add **~90,000 lines/day (+69 %)**.
- `TRACE` turned on, with the up to 16 cache operations per `POST`, would go from 130,000 to
  **more than 1,200,000 lines/day**: **ten times** the volume. That is the number behind
  the phrase "`TRACE` never in production, not even for a minute" in §2.

The metrics budget is negligible by comparison: **~2,800 series per instance** (§4.4),
which with a scrape every 15 s is ~16 MB/day of samples per instance before compression. The
traces at 10 % sampling, with ~15 spans per sampled `POST`, are ~7,500 spans/day. The
expensive leg of observability is the logs, and that is why it is the only one of the three that this
document budgets line by line.
