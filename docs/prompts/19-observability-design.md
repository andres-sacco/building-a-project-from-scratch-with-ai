# 19 — Observability design: structured logging, metrics and traces

**Stage:** Architectural decision

**Expected output:** Log field schema, severity level table, catalog of metrics and traces

---

## Role

Act as an observability engineer designing the system's logging, metrics and tracing strategy.

## Context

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

Observability is being able to understand what happens inside the system by looking from the outside, and it rests on three pillars: **logs** (records of individual events, to investigate what happened), **metrics** (numbers aggregated over time, to see how it behaves) and **traces** (the full path of a request through all the components).

**The critical services and events of the system:**

- **REST API** (`/v1/reservations`): creation, read, listing, modification, confirmation and cancellation. Authenticated with JWT, with optimistic locking through `ETag`/`If-Match`, rate limiting per instance and CORS through an allowlist.
- **PostgreSQL** (JPA + Flyway): reservations, users, audit, outbox and deduplication inbox.
- **Redis**: distributed cache, optional, with an in-memory fallback.
- **External city catalog** (`api-catalog`, REST): it is queried once for each code in the itinerary on every `POST` and `PUT`.
- **RabbitMQ**: publication of the four business facts (`reservation.created`, `confirmed`, `modified`, `cancelled`) from the outbox, an idempotent consumer, a wait queue and two dead letters.
- **Scheduled tasks**: the outbox relay every 5 s and the daily purge of dispatched messages.

**What already exists in terms of observability:**

- `infrastructure/security/CorrelationIdFilter`: gives each request an `X-Correlation-Id`, validates the client's one against a strict format before accepting it, puts it in the MDC (`correlationId`, plus `clientIp`) and returns it in the response. It clears it in the `finally` block so it does not leak into the next request on the thread.
- The correlation id **travels through messaging**: `EventEnvelope` carries it, and `OutboxDispatcherService` and `ReservationEventListener` put it back in the MDC when dispatching and consuming.
- `infrastructure/logging/PiiMasker`: masks emails (`an***@example.com`) and completely omits passenger documents and names.
- `infrastructure/logging/LogSanitizer`: sanitizes line breaks and control characters from any externally sourced data before logging it, and truncates it to 512 characters. Its own javadoc says that it **does not replace the real solution, which is logging in structured JSON**.
- `infrastructure/adapter/out/audit/JdbcAuditTrailAdapter`: audit trail in the database, separate from the logs.
- **Metrics already published** by Micrometer: `reservations.cache.{gets,puts,evictions,errors,size}`, `reservations.outbox.{enqueued,claimed,dispatched,failed,deferred,dead,pending,lag,dispatched.retained}`, `reservations.messaging.{consumed,dlq.depth,enabled}`, `reservations.security.pii`.
- **Actuator** on its own port (`MANAGEMENT_PORT: 9090`, not published to the outside), exposing `health,info,metrics,outbox,messaging-dlq`. The last two are custom endpoints (`OutboxEndpoint`, `DeadLetterEndpoint`) to inspect and reprocess dead letters.
- `redis` and `rabbit` health indicators **turned off on purpose**: their outage degrades the service and must not take the instance out of rotation.

**What does not exist today, and is the starting point of this design:**

- **Logs are not structured.** There is no `logback-spring.xml`: the output is Spring Boot's default text format, with the message interpolated and the MDC outside the line. The only control is `logging.level.com.twa.reservations: INFO`.
- **There is no convention for severity levels** or for which fields each log carries. Each class writes however it likes.
- **There are no traces**: neither `micrometer-tracing` nor OpenTelemetry is in the `pom.xml`. The correlation id is the only seam between components, and **it is not propagated to outgoing calls** to the catalog.
- **There are no metrics for the request path**: there is no measurement of the latency of the calls to the catalog, of the error rate per business endpoint, or of how many responses were degraded.
- **There is no observability backend** in the `compose.yaml` and no Prometheus registry: metrics can only be read one by one through `/actuator/metrics`.
- **There are no alerts**: no definition of which value of which metric is worth waking someone up for.

## Task

Design the system's observability strategy, covering the three pillars.

1. **Structured logging schema**: define the fields of a JSON record —the mandatory ones in all of them (timestamp, level, logger, message, `correlationId`, service, environment, thread) and the contextual ones per event type (HTTP request, outgoing call, domain event, scheduled task)—. Say where each field comes from and which ones come from the MDC.
2. **Severity level table**: what exactly `ERROR`, `WARN`, `INFO`, `DEBUG` and `TRACE` mean in this system, with an example of each taken from the real code and the criterion that separates them. A dependency that degrades and recovers is not the same as a request the user lost.
3. **What gets logged and what does not**: the events that must always leave a record (creation, confirmation, cancellation, authentication failure, circuit opening, message to dead letter) and the ones that are noise. Define the sensitive data policy: which fields are never written, which are masked and in what form.
4. **Metrics catalog**: starting from the ones that already exist, define what is missing to answer the questions that matter —how many reservations per minute, what percentage fails, how long the `POST` takes, how long the catalog takes, how many responses were degraded, how much lag the outbox has—. For each metric: name, type (counter, gauge, histogram), tags and what decision it lets you make. Watch the cardinality of the tags: a reservation id as a tag is one metric per reservation.
5. **Traces**: decide whether the system needs distributed traces and with what scope. If it does, define what a span is, where spans start and end, how the context is propagated to the catalog over HTTP and to the consumer through the broker, and how it relates to the `correlationId` that already exists. If it does not need them yet, say so explicitly and say what would have to happen for it to need them.
6. **Alerts**: define the few that are worth it. For each one: metric, threshold, window, severity, what is broken from the user's perspective and what the person who receives it does. Distinguish the ones that wake someone up from the ones that only open a ticket.
7. **Where they are seen**: define how logs and metrics are collected and what needs to be added to the `compose.yaml` to be able to see them locally.

## Constraints

- **JSON format** for the logs, with one field per piece of data. The message interpolated in free text is no longer the way to carry information.
- **No sensitive data in the logs**: no passwords, no tokens, no encryption key, and no passenger document, name or email in clear text. The existing masking (`PiiMasker`) is the floor, not the ceiling.
- **Every record carries the correlation identifier**, including those from scheduled tasks and from the message consumer, which do not originate from an HTTP request.
- **Observability is infrastructure**: `domain` does not log. `application` can log business decisions through SLF4J, but it does not know the format or the backend. `HexagonalArchitectureTest` must stay green.
- **Free tier**: whatever is added to the `compose.yaml` must run locally and for free. Nothing that requires a paid account to run the project.
- **Bounded cardinality**: no metric tag can take an unbounded number of values.
- **The cost of logging is part of the design**: an `INFO` for each catalog query on the `POST` path means 8 lines per reservation. Say what volume the proposed schema generates and why it is acceptable.
- Consistency with what was already decided: Actuator on an unpublished port, health indicators of optional dependencies turned off, and the database audit trail as a piece separate from the logs.

## Output format

1. **Log field schema**: field | type | mandatory/contextual | source (MDC, exception, parameter) | example. Plus an example JSON record for each event type.
2. **Severity level table**: level | what it means here | real example from the code | who looks at it and when.
3. **Sensitive data policy**: field | treatment (omitted / masked / written) | why.
4. **Metrics catalog**: name | type | tags | what question it answers | exists today / must be added.
5. **Decision on traces**, with the scope and the propagation, or the justification for why not yet.
6. **Alerts table**: alert | metric and threshold | window | severity | what is broken for the user | expected action.
7. **What changes in the current code and in the `compose.yaml`**: pieces that are kept, replaced or added, by package.
