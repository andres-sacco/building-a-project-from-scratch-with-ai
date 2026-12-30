# 21 — Implementing observability: structured logging, metrics and alerts

**Stage:** Implementation

**Expected output:** JSON logs with a schema, request path metrics, full traceability, alerts and tests

---

## Role

Act as a Java/Spring Boot backend developer with experience operating distributed systems, implementing the observability strategy already designed and fixing the findings of the previous audit.

## Context

There is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in, port/out, service, query, outbox, audit, notification, exception
└── infrastructure  # adapter/in/rest, adapter/in/messaging, adapter/in/scheduling, adapter/in/ops,
                    # adapter/out/persistence, adapter/out/airport, adapter/out/messaging,
                    # adapter/out/outbox, adapter/out/inbox, adapter/out/audit,
                    # cache, config, jdbc, logging, security
```

The REST API (`/v1/reservations`) is authenticated with JWT, uses optimistic locking with `ETag`/`If-Match`, persists to PostgreSQL with Flyway and caches in Redis with an in-memory fallback. The external city catalog is consumed over REST with its own timeouts, retries on the `GET` and *stale-while-error*. Events go out through a durable outbox to RabbitMQ, with an idempotent consumer and two dead letters. The `compose.yaml` starts PostgreSQL 17, Redis 7, RabbitMQ 4 and the `api-catalog`.

**What already exists and this step takes to its final form:**

- `infrastructure/security/CorrelationIdFilter`: an `X-Correlation-Id` per request, validated, in the MDC (`correlationId`, `clientIp`) and in the response.
- `OutboxDispatcherService` and `ReservationEventListener`: put the `correlationId` back in the MDC from the envelope, so the trace crosses the broker.
- `infrastructure/logging/PiiMasker` and `LogSanitizer`: PII masking and sanitizing of external data before logging.
- `infrastructure/adapter/out/audit/JdbcAuditTrailAdapter`: audit trail in the database, separate from the logs.
- Micrometer metrics: `reservations.cache.*`, `reservations.outbox.*`, `reservations.messaging.*`, `reservations.security.pii`.
- Actuator on `MANAGEMENT_PORT: 9090`, not published to the outside, with `health,info,metrics,outbox,messaging-dlq`; `redis` and `rabbit` health turned off on purpose.
- **There is no `logback-spring.xml`**: the format is the default plain text. **There are no traces** and no Prometheus registry. **There are no alerts.** The `correlationId` does not travel to the outgoing calls to the catalog.

The inputs of this prompt are the **design** from [19](19-observability-design.md) and the **prioritized findings table** from [20](20-observability-audit.md). That material says *what* has to be built and *what* is wrong today; this step takes it to the code.

## Task

1. **Structured JSON logging**: add the `logback-spring.xml` that emits the records with the design's schema —one field per piece of data, the full MDC in the record— with a development profile that is readable in the console and JSON as the format for any other environment. The dependency that enables it is declared in the `pom.xml` with a pinned version.
2. **Migrate the `log.*` calls to the schema**: take the data out of the interpolated message and put it in its own fields, starting with the adapters on the request path (`RestCityCatalogClient`, `RetryingCityCatalogClient`, `CachingAirportCatalog`) and the messaging ones. Apply the design's level table: fix every `ERROR` that is expected and every user loss that today is a `WARN` or is not logged.
3. **Close the traceability gaps** the audit found: propagate the `correlationId` in the header of the outgoing calls to the `api-catalog`, give it to the scheduled tasks —the outbox relay and the purge, which do not originate from an HTTP request— and verify that it survives in every thread the request creates.
4. **Missing records**: add the critical events that today leave no trace —authentication failure, rate-limiting rejection, optimistic locking version conflict, response served by *stale-while-error*, message that reaches the dead letter— with their level and their fields.
5. **Request path metrics**: complete the design's catalog with what is missing —latency and error rate per business operation, latency and result of the calls to the catalog, responses served degraded— respecting the bounded cardinality of the tags.
6. **Exposure and collection**: expose the metrics in the format the design chose, add to the `compose.yaml` whatever is needed to see them locally, and make it possible to turn it off by configuration like the rest of the optional dependencies.
7. **Traces**, if the design included them: instrument with the defined scope and propagate the context over HTTP and through the broker, linking it to the existing `correlationId` instead of duplicating it. If the design postponed them, document the extension point.
8. **Alerts**: put in the repository the definition of the alerts from the design table, with their metric, threshold, window and the expected action of whoever receives them, versioned alongside the code.
9. **Tests**, one per audit finding: an emitted record complies with the field schema; no password, token, key or PII appears in the output of the full suite —a check that can be automated, not an inspection—; a request with a known `X-Correlation-Id` leaves that same value in all its records, in the event envelope and in the consumer's records; the critical events that were added are logged with the correct level.

## Constraints

- **Respect the priority order of the findings table**: first sensitive data and whatever prevents a diagnosis, then what is only an annoyance.
- **JSON format** with one field per piece of data. No important data travels interpolated in the message text again.
- **No sensitive data in the logs**: no passwords, no tokens, no catalog API key, no encryption key, and no document, name or email in clear text. All externally sourced data still goes through `LogSanitizer`, and emails through `PiiMasker`.
- **Observability is infrastructure**: `domain` does not log; `application` uses SLF4J without knowing the format or the backend; the `logback-spring.xml` and the registry live in `infrastructure` and in the resources. `HexagonalArchitectureTest` (ArchUnit) must stay green.
- **Free tier**: whatever is added to the `compose.yaml` runs locally and for free. Nothing that requires a paid account to run the project.
- **The application must keep starting and the tests must keep running without the observability backend available**, just as it starts today without Redis, without a broker and without the catalog.
- **Bounded cardinality**: no metric tag takes an unbounded number of values. No reservation or user ids as tags.
- **Actuator stays on its own port, not published to the outside**, and the `outbox` and `messaging-dlq` endpoints are kept as they are.
- **Volume is part of the deliverable**: say how many lines per request the implemented schema generates and, if it grows, what was lowered in level to compensate.
- The existing tests must keep passing; if any of them no longer makes sense under the new scheme, adapt it and justify the change.

## Output format

1. **Traceability table**: audit finding | implemented mitigation | affected files | test that verifies it.
2. **List of files to create or modify**, grouped by package, with the full content of each one (`logback-spring.xml`, `infrastructure/logging` classes, filters, adapters, configuration, `pom.xml`, `application.yml`, `compose.yaml`, alert definitions, tests).
3. **Final log schema** with an example record per event type, exactly as it comes out of the implemented code.
4. **Final metrics table**: name | type | tags | what question it answers | associated alert.
5. **Final traceability map**: each hop of a request's path, with how the `correlationId` travels in each one.
6. **Findings not remediated in this step**, with the reason and what would be needed to revisit them.
7. **Verification commands**: how to start the environment, how to run the build and the tests, how to send a request with a known `X-Correlation-Id` and follow it end to end, and how to verify that there is no PII in the output.
