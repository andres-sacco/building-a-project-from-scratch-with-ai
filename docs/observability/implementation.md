# Observability implementation

> Output of [step 21 — Observability implementation](../prompts/21-observability-implementation.md).
> Inputs: the [design](design.md) (step 19) and the [audit](audit.md) (step 20).

What follows is what ended up in the code, not what was proposed. Every number
is measured against the real output of `./mvnw verify` and against the
`compose.yaml` stack running, not estimated.

Three numbers that frame the result, with the same method the audit used to
measure its own:

- **0 calls to `log.*` with interpolated data** on the request path, the
  relay and the consumer. Before: 97 calls, 0 structured.
- A startup plus 15 tests of `ReservationApiIT` produce **67 records of our
  own at `INFO`+, all with a `correlationId`**. Before: 0.
- A successful `POST /v1/reservations` leaves **2 lines** —`http.request` and
  `reservation.created`—, both with the same `correlationId`, and the catalog
  line written **from the fan-out's virtual thread** carries it too.

- §1 [Traceability against the audit](#1-traceability-against-the-audit)
- §2 [Files](#2-files)
- §3 [Final log schema](#3-final-log-schema)
- §4 [Final metrics catalog](#4-final-metrics-catalog)
- §5 [Final traceability map](#5-final-traceability-map)
- §6 [What is not remediated in this step](#6-what-is-not-remediated-in-this-step)
- §7 [Verification commands](#7-verification-commands)
- §8 [The volume, measured](#8-the-volume-measured)

---

## 1. Traceability against the audit

Table order: the one from §7 of the audit —first sensitive data and what
prevents diagnosis, then what only makes things more expensive—.

| # | Finding | Mitigation implemented | Files | Test |
|---|---|---|---|---|
| **8** | The `correlationId` does not appear in any line | `logback-spring.xml` with a JSON encoder and explicit providers, `<mdc/>` among them. It is the one that unblocks the other eight | `src/main/resources/logback-spring.xml`, `pom.xml` | `LogSchemaTest.writesTheCorrelationIdFromTheMdc` |
| **1** | Email in clear text at `INFO` on every scope 403 | The handler stops writing `e.getMessage()` and the domain message stops naming the requester. Who it was is told by `actorRef`; the full data is still in `audit_log`. And it moves to `WARN` (which also closes 29) | `ReservationExceptionHandler:160`, `ReservationAccessPolicy:93` | `ObservabilityIT.scopeViolationLeavesARecord` |
| **2** | Email in clear text at `ERROR` through `IllegalStateException` | `PiiMasker.mask()` in the exception message, like the two lines above in the same file | `UserPersistenceAdapter:86` | `ObservabilityIT.anIntegrityViolationDoesNotLeakColumnValues` |
| **3** | The stack trace as an open channel for PII and database data | `Throwables`: `exception.class` and a **redacted** `reason` are written (email, PostgreSQL's `Detail: Key (…)=(…)`, JWT). The stack is kept —without it there is no diagnosis— and that is why the messages were fixed at the source | `infrastructure/logging/Throwables.java`, `ReservationExceptionHandler:262` | `ObservabilityIT.anIntegrityViolationDoesNotLeakColumnValues`, `verify` gate |
| **4** | The consumer logs `e.toString()` with the comment promising the opposite | `Throwables.rootClassOf` + `reasonOf`: the class, not the message with the bound values | `ReservationEventListener:230` | `ReservationEventListenerObservabilityTest.aTransientFailureDoesNotLogTheExceptionMessage` |
| **5** | The provider's body comes in through the exception path unsanitized | Both lines go through `Throwables.reasonOf`; `errorBody()` also redacts, not just sanitizes | `RestCityCatalogClient:195,265` | `ObservabilityIT.aFullRunLeaksNothing`, `verify` gate |
| **6** | Name and date of birth inside domain exception messages | The messages point to the passenger's **position**. `Reservation.toString()` and `Actor.toString()` lose the email | `Reservation:318,356`, `Actor:74` | `verify` gate (it found it in Spring Security's `DEBUG`) |
| **7** | The raw Redis value to the log without sanitizing or bounding it | `LogSanitizer.sanitize(raw, 64)` in the three places | `CachingAirportCatalog:294`, `ReservationVersionCache:98`, `CachingReservationSearchQuery:138` | `ObservabilityIT.noRecordCarriesControlCharactersOrIsUnbounded` |
| **9** | No HTTP request log at all | `RequestLogFilter` with `event=http.request`, after `CorrelationIdFilter` and wrapping `DegradationHeaderFilter`, with `DispatcherType.ERROR` | `infrastructure/logging/RequestLogFilter.java`, `ObservabilityConfiguration:117` | `ObservabilityIT.theAccessRecordDescribesTheRequest` |
| **26** | All the data travels interpolated; the 4 domain events do not share fields | SLF4J 2 fluent API on the request path, the relay and the consumer. The four events carry the same set: `reservationId`, `userId`, `reservationVersion`, `itinerary.*` | the 4 services in `application/service`, `LogFields` | `ObservabilityIT.domainEventsShareTheSameFields` |
| **15** | The outbox gauges return zeros with the database down | `-1` sentinel + `reservations.outbox.metrics.errors`, and alert 9 on that counter | `OutboxMetrics:110` | `OutboxMetricsTest` (4 cases) |
| **19** | Nothing alerts on the two silent losses | Gauges `reservations.messaging.enabled` (**it did not exist**), `…pii.dev_key` and `…jwt.dev_tokens`, plus alerts 7 and 8 | `ObservabilityConfiguration:137`, `rules/reservations.yml` | `AlertRulesTest.theDesignedAlertsAreThere` |
| **10** | `MDC.remove` instead of restoring breaks the relay run id | The previous map is saved and restored, in the relay and in the consumer | `OutboxDispatcherService:210`, `ReservationEventListener:196` | `OutboxDispatcherServiceTest.restoresTheRunIdInsteadOfClearingIt` |
| **11** | The fan-out's virtual threads do not inherit the MDC | `ContextSnapshot.setThreadLocals()` per task + `MdcThreadLocalAccessor` registered through `ServiceLoader` (`context-propagation` does not ship one) | `BudgetedCityCatalogFanout:123`, `infrastructure/logging/MdcThreadLocalAccessor.java` | `MdcPropagationTest` (3 cases) |
| **12** | The `ERROR` for the unreadable message cannot carry a `correlationId` | The `correlationId` is read from the AMQP properties **before** parsing, validated with the same pattern as the header | `ReservationEventListener:118` | `ReservationEventListenerObservabilityTest.theUnreadableMessageErrorCarriesTheAmqpCorrelationId` |
| **13** | Scheduled tasks and the error dispatch have no correlation | `MdcTaskDecorator` on the `ThreadPoolTaskScheduler` + `setDispatcherTypes(REQUEST, ASYNC, ERROR)` on the two edge filters | `SchedulingConfiguration:33`, `SecurityConfiguration:184` | `MdcPropagationTest.scheduledTasksGetASyntheticId` |
| **14** | The `correlationId` does not go out to the catalog | `CorrelationIdPropagation.interceptor()` on the `RestClient`; the `traceparent` is set by the instrumentation on the same builder | `infrastructure/logging/CorrelationIdPropagation.java`, `AdapterConfiguration:172` | `CorrelationIdPropagationTest` (3 cases) |
| **16** | The `type` label is chosen by whoever publishes | `boundedType()` against the vocabulary, with an `other` sentinel, in the **three** counters | `ReservationEventListener:268` | `ReservationEventListenerObservabilityTest.theTypeTagIsBounded` |
| **17** | The label names in the catalog are not the ones in the code | The table lives in a **test** and not in a document | `MetricsCatalogTest` | `MetricsCatalogTest.everyMeterPublishesTheDeclaredTagKeys` |
| **18** | `percentiles-histogram` + `slo` give ~70 buckets, not 7 | `slo` **without** `percentiles-histogram` | `application.yml:679` | measured: 8 values of `le=` (7 SLOs + `+Inf`) |
| **22** | The authentication failure leaves no trace | `WARN` with `event=auth.failed` and a closed-enum `reason` + counter. Never the token | `ProblemDetailAuthenticationHandlers:71` | `ObservabilityIT.unauthenticatedLeavesARecord`, `…anInvalidTokenHasItsOwnReason` |
| **23** | The quota rejection has no metric | `reservations.security.rate_limited{method, route}` + its own counter for the registry reset | `RateLimitFilter:172`, `SecurityMetrics` | `MetricsCatalogTest.everyMeterPublishesTheDeclaredTagKeys` |
| **24** | The version conflict is invisible | `INFO` with `event=reservation.version_conflict` and both versions + `reservations.operations{outcome=conflict}`, which separates this 409 from the idempotency one | `ReservationExceptionHandler:127`, `BusinessMetrics` | `ObservabilityIT.aVersionConflictLeavesARecord` |
| **25** | The requeue does not say who; the purge says nothing | `OpsActor.current()` in the three actions, and `purge` now leaves a line | `OpsActor.java`, `JdbcEventOutbox:361`, `RabbitDeadLetterQueue:131`, `OutboxEndpoint:120` | covered by `OutboxOpsIT` + `verify` gate |
| **27** | The catalog's 4xx, all at `ERROR` | 401/403 → `ERROR` (credential, needs a person); the rest → `WARN` (contract, watched by rate), with `integration.kind` to separate them | `RestCityCatalogClient:225` | `CityCatalogValidationTest` (existing, still green) |
| **28** | `INFO` per message during a broker outage | `:167` and `:133` to `DEBUG`; the tick guard looks at `dispatched + failed` and not at `total()` | `OutboxDispatcherService:147,175`, `OutboxDispatchScheduler:104` | `OutboxDispatcherServiceTest` (existing, adapted) |
| **29** | `INFO` vs `WARN` for the scope rejection | Resolved in favor of §3.1: `WARN` | `ReservationExceptionHandler:160` | `ObservabilityIT.scopeViolationLeavesARecord` |
| **30** | The development-key warnings are 6-line ASCII banners | One event, one record: the warning in the fixed `message` and the data in fields | `PiiCipher:85`, `JwtDecoderFactory:85` | `LogSchemaTest` (one record = one line) |
| **31** | The log explodes during the incident: 16 `WARN`s per request with Redis down | One warning per **request** instead of per operation; the exact count is still in `reservations.cache.errors` | `CircuitBreakingCacheStore:207`, `DegradationHeaderFilter:66` | `CircuitBreakingCacheStoreTest` (existing, still green) |
| **32** | The idempotency key mitigation costs and buys nothing | Dropped: the value is already a `UUID` validated by the type. What was fixed is the **third** place, which the design did not list | `ReservationExceptionHandler:172` | `verify` gate |
| **33** | `PageNotFound` writes a `WARN` for a 405 | Explicit level in `logback-spring.xml`, with the decision written down | `logback-spring.xml:180` | `LogSchemaTest.thirdPartyLoggersHaveAnExplicitLevel` |
| **20** | Alert 1 describes a 502 that the code does not produce | Corrected to 500 with `AIRPORT_CATALOG_ERROR`, and excluded from the numerator of alert 2 so as not to page twice | `rules/reservations.yml` | `AlertRulesTest.theWriteFailureAlertDoesNotDoublePage` |
| **21** | Alert 6 cannot be written | Recording rule `reservations:auth_failures:rate10m` + an absolute threshold as a floor | `rules/reservations.yml` | `AlertRulesTest.theCredentialAlertHasItsBaseline` |

**Two findings that were not in the table and showed up during verification:**

| Finding | How it showed up | Fix |
|---|---|---|
| `reservations.messaging.enabled` **did not exist** | §4.1 of the design listed it as "exists" and the audit took it for granted. It was not in the code: alert 8 would have been a rule against a nonexistent series | The gauge is added in `ObservabilityConfiguration` |
| The lag alert named `reservations_outbox_lag` and the series is `reservations_outbox_lag_seconds` | By checking the rule against the real output of `/actuator/prometheus`. Micrometer adds the base unit suffix | Fixed; the name is covered by `AlertRulesTest.everyMetricInARuleExists` |
| The Prometheus scrape got a **401** | §7.2 assumes that "Prometheus reaches 9090 and that is it"; the security chain also covers the management context | `reservations.security.metrics-scrape-open`, off by default. See §6 |

---

## 2. Files

### `pom.xml` — modified

Four dependencies and two goals.

- `net.logstash.logback:logstash-logback-encoder:8.1`, **pinned version** in a
  property: the Boot BOM does not manage it, the log schema is a contract
  and this library's default providers change between major versions.
- `micrometer-tracing-bridge-otel` and `opentelemetry-exporter-otlp` (versions
  from the BOM): the `traceId`/`spanId` in the MDC, W3C propagation and the
  fan-out span.
- `io.micrometer:context-propagation` (BOM): the virtual thread fix.
- The `build-info` goal of the Boot plugin: the `version` field of the log comes
  from the build and not from a constant.
- `redirectTestOutputToFile` in surefire and failsafe, and the `exec-maven-plugin`
  that runs the PII gate in the `verify` phase.

### `src/main/resources/logback-spring.xml` — added

The file that did not exist. Composite encoder with **explicit providers**
—`timestamp` (UTC, ms), `logLevel`, `loggerName` (40), `message`, `threadName`,
`mdc`, `keyValuePairs`, `arguments`, `stackTrace` with
`ShortenedThrowableConverter`— and the four common fields through `<pattern>`.

Two decisions that are not about style:

1. `clientIp` is **excluded** from the MDC provider. It is there because the audit
   adapter reads it, and it is personal data: on every line it is the same data
   multiplied by the log volume, with the log's retention and not the audit
   trail's. Where it is written is in `event=http.request`, as an
   explicit field of `RequestLogFilter`.
2. The human-readable appender lives **inside** the `local,dev` profile. Declared outside,
   Logback writes a configuration WARN on every startup of any other
   environment.

### `src/main/resources/application.yml` — modified

`reservations.environment`, `reservations.build-version`, the histogram `slo`
**without** `percentiles-histogram`, `management.tracing.*` with the
exporter off by default, and `reservations.security.metrics-scrape-open`.

### `infrastructure/logging/` — added

| Class | What it does |
|---|---|
| `LogFields` | The vocabulary: field names and `event` names. Constants and not an enum because the consumer is `addKeyValue(String, Object)` |
| `RequestLogFilter` | The `event=http.request` line and `reservations.operations` |
| `MdcTaskDecorator` | The synthetic per-run id of the scheduled tasks; restores the MDC instead of deleting it |
| `MdcThreadLocalAccessor` | Teaches `context-propagation` to carry the MDC. Registered through `ServiceLoader`, so it also works in unit tests |
| `Throwables` | How to write an exception without turning it into a PII channel |
| `ActorRef` | The requester's pseudonym: `sha256(email)` to 12 hex |
| `CorrelationIdPropagation` | The interceptor that takes the id out of the process |
| `PiiMasker`, `LogSanitizer` | **Kept.** The `LogSanitizer` javadoc that said "this does not replace the real solution, which is logging in JSON" now describes something that has been done |

### `infrastructure/observability/` — added

`BusinessMetrics` (`reservations.operations`, `reservations.requests.degraded`)
and `SecurityMetrics` (`auth.failures`, `rate_limited`, `quota_registry_reset`).

### `infrastructure/config/ObservabilityConfiguration` — added

Common labels, cardinality cap, the registration of `RequestLogFilter` and
the three dangerous-configuration gauges.

### Modified adapters

`RestCityCatalogClient` (10 calls + the `reservations.catalog.call` timer +
separating 401/403 from the other 4xx), `RetryingCityCatalogClient`,
`BudgetedCityCatalogFanout`, `CachingAirportCatalog`, `CircuitBreakingCacheStore`,
`ReservationVersionCache`, `CachingReservationSearchQuery`,
`ReservationEventListener`, `JdbcNotificationDeliveryLog` (to `DEBUG`),
`OutboxDispatchScheduler`, `MessagingPurgeScheduler`, `OutboxMetrics`,
`JdbcEventOutbox`, `RabbitDeadLetterQueue`, `OutboxEndpoint`,
`DegradationHeaderFilter`, `DegradationRecorder`, `Circuit`,
`ReservationExceptionHandler`, `ProblemDetailAuthenticationHandlers`,
`RateLimitFilter`, `JwtActorConverter`, `CorrelationIdFilter`,
`SecurityConfiguration`, `AdapterConfiguration`, `SchedulingConfiguration`,
`PiiCipher`, `JwtDecoderFactory`.

### `domain/` — modified (and still does not log)

`ReservationAccessPolicy` and `Reservation` stop naming people in the
exception messages; `Reservation.toString()` and `Actor.toString()` stop
writing the email. The domain **does not have a single `Logger`**, and now that is
verified by ArchUnit.

### `docker/` and `compose.yaml` — added

`prometheus/prometheus.yml`, `prometheus/rules/reservations.yml`,
`grafana/provisioning/{datasources,dashboards}`, `grafana/dashboards/*.json`,
`loki/loki.yml`, `tempo/tempo.yml`, `alloy/config.alloy`, `logs/.gitignore`; and
five services in `compose.yaml` behind the `observability` profile.

**Three dashboards provisioned from files**, in the *Reservations* folder:

| File | What it answers |
|---|---|
| `10-request-path.json` | The six questions from §4 of the design. The top row holds the counters behind the alerts |
| `20-messaging.json` | The four ways of losing a notification, each with its alert |
| `30-security-and-logs.json` | Rejected credentials, quota, development secrets, and the search by `correlationId` over Loki |

Three decisions about the local Grafana, all learned by breaking it:

- **The datasources have a fixed `uid`** (`prometheus`, `loki`, `tempo`). Without it,
  Grafana generates a random one per installation and the versioned panels
  open empty on someone else's machine.
- **Grafana's database is ephemeral** (no volume). `GF_SECURITY_ADMIN_PASSWORD`
  is only applied when Grafana *initializes* its `grafana.db`: with a persistent
  volume the admin is created with the password from the first startup and
  changing the variable afterwards does nothing — the login fails without any message
  that explains it. Since the datasources and the dashboards are provisioned from
  files, the volume only stored UI preferences.
- **The login form is on**, with anonymous access as *Viewer*
  as well. Before, it was `GF_AUTH_DISABLE_LOGIN_FORM: true`, which removes the
  whole form: you could get in to look and there was no way to log in to
  explore or save a copy. Neither locked down nor usable.

### `scripts/pii-log-gate.sh` — added

The gate on the captured output of the suite, as a `verify` step.

### Tests

| File | Covers |
|---|---|
| `LogSchemaTest` | 17 cases. Loads the **real** `logback-spring.xml` through Joran and runs its encoder |
| `ObservabilityIT` | 12 cases: traceability, critical events, sensitive data |
| `MetricsCatalogTest` | The name↔labels contract, the cardinality and the `outcome` vocabulary |
| `MdcPropagationTest` | The three correlation hops |
| `ReservationEventListenerObservabilityTest` | The three consumer findings |
| `OutboxMetricsTest` | The honesty of the gauges |
| `AlertRulesTest` | That the alerts are alerts |
| `CorrelationIdPropagationTest` | The id leaving the process |
| `GrafanaDashboardsTest` | That the dashboards load and query series that exist |
| `HexagonalArchitectureTest` | +2 rules: the domain does not log; neither the domain nor the application know the backend |
| `OutboxDispatcherServiceTest` | +3 MDC cases |
| `WebSliceConfiguration`, `LogCapture`, `ForbiddenPatterns`, `PublishedMetrics` | Scaffolding |

**Existing tests adapted** (two, both justified in the file itself):

- `RateLimitFilterTest`: the filter's constructor gains the counter.
- `OutboxOpsIT.countersTellApartTransientFromPermanentFailures`: it now measures
  the **delta**. The Spring context —and with it the `MeterRegistry`— is shared
  across ITs, so the absolute value only passed as long as that was the only
  IT that created reservations against that context. It was a property of the execution
  order, not of the code under test.

---

## 3. Final log schema

Eleven common fields: `@timestamp` (UTC, ms), `level`, `logger` (40), `message`
(**fixed**), `thread`, `service`, `env`, `version`, `instance`, `correlationId`,
and `traceId`/`spanId` when the trace is sampled. `stack_trace` only if there is
an exception. `clientIp` only in `http.request`.

The five examples that follow are **real output**, copied from
`docker/logs/app.log` and from `target/failsafe-reports/`.

**A. HTTP request**

```json
{"@timestamp":"2026-09-24T18:09:39.776Z","level":"INFO","logger":"c.t.r.i.logging.RequestLogFilter","message":"Request served","thread":"tomcat-handler-0","service":"flight-reservations","env":"local","version":"0.0.1-SNAPSHOT","instance":"reservations-host","actorRef":"3c6c5c25f4b6","traceId":"610fd10f31cac8f188fc0f8cea87f903","spanId":"1318f07932a7615b","correlationId":"smoke-0000-0002","event":"http.request","http.method":"POST","http.route":"/v1/reservations","http.status":400,"duration_ms":609,"clientIp":"0:0:0:0:0:0:0:1","errorCode":"UNKNOWN_AIRPORT"}
```

**B. Outgoing call** — written **from the fan-out's virtual thread**, which is
the record the audit pointed out as the one that hurts the most to lose:

```json
{"@timestamp":"2026-09-24T18:09:39.710Z","level":"WARN","logger":"c.t.r.i.a.o.a.c.RestCityCatalogClient","message":"The catalog responded with no body: treated as nonexistent","thread":"virtual-103","service":"flight-reservations","env":"local","version":"0.0.1-SNAPSHOT","instance":"reservations-host","actorRef":"3c6c5c25f4b6","traceId":"610fd10f31cac8f188fc0f8cea87f903","spanId":"53f5cfa2afe8c950","correlationId":"smoke-0000-0002","event":"catalog.call","dependency":"api-catalog","operation":"GET /city/{code}","cityCode":"EZE","outcome":"absent","http.status":200,"reason":"empty body; the contract requires 404"}
```

**C. Domain event**

```json
{"@timestamp":"2026-09-24T18:02:55.650Z","level":"INFO","logger":"c.t.r.a.s.CreateReservationTransaction","message":"Reservation created","thread":"main","service":"flight-reservations","env":"local","version":"0.0.1-SNAPSHOT","instance":"reservations-host","actorRef":"3c6c5c25f4b6","traceId":"31309f8a37e55d46e79015885c3c502c","spanId":"c6b5d6a85a987dd5","correlationId":"audit-0000-0001","event":"reservation.created","reservationId":1,"userId":1,"reservationVersion":0,"itinerary.origin":"EZE","itinerary.destination":"SCL","passengers":1}
```

Not the email, nor the name, nor the document, nor the travel date.

**D. Authentication failure** — the record that did not exist:

```json
{"@timestamp":"2026-09-24T18:04:54.154Z","level":"WARN","logger":"c.t.r.i.s.ProblemDetailAuthenticationHandlers","message":"Request rejected because of a missing or invalid credential","thread":"main","service":"flight-reservations","env":"local","version":"0.0.1-SNAPSHOT","instance":"reservations-host","traceId":"a26a156c14c178e3a8eed79a2430b975","spanId":"84977f32b129c8a3","correlationId":"bf90dee4-66d0-416f-b028-e339fb2c53c7","event":"auth.failed","reason":"no_token","http.method":"GET","http.status":401}
```

**E. Scheduled task** — with its synthetic per-run id:

```json
{"@timestamp":"2026-09-24T18:05:20.001Z","level":"INFO","logger":"c.t.r.i.a.in.scheduling.OutboxDispatchScheduler","message":"Outbox dispatched","thread":"reservations-sched-1","service":"flight-reservations","env":"local","version":"0.0.1-SNAPSHOT","instance":"reservations-host","correlationId":"job-outbox-relay-3f2a91c4","job":"outbox-relay","event":"outbox.relay.tick","job.runId":"job-outbox-relay-3f2a91c4","dispatched":12,"failed":0,"deferred":3,"duration_ms":310}
```

No `traceId`: a scheduled task is not born from a trace.

### `event` vocabulary

`http.request` · `catalog.call` · `catalog.retry` · `catalog.fanout` ·
`reservation.created|confirmed|modified|cancelled|replayed|duplicate|version_conflict` ·
`auth.failed` · `auth.denied` · `rate.limited` · `rate.registry_reset` ·
`degraded.served` · `degraded.exhausted` · `cache.degraded` ·
`cache.unreadable` · `cache.local_hit` · `circuit.state` ·
`outbox.relay.tick|deferred|batch|not_attempted|probe|publish_failed|dead_lettered|requeued|purged|metrics_unreadable` ·
`messaging.purge` · `messaging.dlq_unreadable` ·
`consumer.applied|duplicate|out_of_order|retry|dead_lettered` ·
`notification.delivered` · `unhandled.error` · `startup.wiring`

### Level table, applied

| Level | What ended up there | Changes from the previous code |
|---|---|---|
| **ERROR** | `unhandled.error`, `outbox.dead_lettered`, `consumer.dead_lettered`, `catalog.call` with 401/403, `http.request` with 5xx | **Down to WARN**: the catalog's 4xx that are not about credentials (27) |
| **WARN** | `auth.failed`, `auth.denied`, `rate.limited`, `degraded.*`, `cache.degraded`, `circuit.state`, `catalog.retry`, `consumer.retry`, `startup.wiring` for secrets | **Up from INFO**: `auth.denied` (29). **New**: `auth.failed` (22) |
| **INFO** | The 4 domain events, `http.request`, `outbox.relay.tick`, `consumer.applied`, `outbox.requeued`, `outbox.purged`, `reservation.version_conflict`, `startup.wiring` | **Down to DEBUG**: `notification.delivered` (it duplicated `consumer.applied`), `outbox.deferred`, `outbox.not_attempted`, `outbox.probe` (28) |
| **DEBUG** | Happy-path `catalog.call`, `cache.unreadable`, `outbox.batch`, the tick skipped because of the circuit | No change in criterion |
| **TRACE** | `cache.local_hit`, and the degraded cache warning **from the second one in the same request onward** (31) | The first one per request stays at WARN |

---

## 4. Final metrics catalog

The table is enforced by `MetricsCatalogTest` for the new meters and
verified against the real output of `/actuator/prometheus` for the series
names.

### What was added

| Name | Type | Labels | What question it answers | Alert |
|---|---|---|---|---|
| `reservations.operations` | counter | `operation`∈{create,get,list,modify,confirm,cancel}, `outcome`∈{ok,duplicate,conflict,not_found,denied,rejected,throttled,degraded,unavailable,error} | How many business operations and with what result, separating the two causes of the same 409 and of the same 503 | **2** |
| `reservations.catalog.call` | timer | `outcome`∈{found,absent,unavailable,throttled,integration} | How long **one** catalog call takes, not the whole itinerary | panel for **3** |
| `reservations.requests.degraded` | counter | `dependency`, `route` (template) | What percentage of **responses** came out degraded | — (panel) |
| `reservations.security.auth.failures` | counter | `reason`∈{no_token,invalid_token,forbidden} | Is there a credentials campaign? | **6** |
| `reservations.security.rate_limited` | counter | `method`, `route` (template) | Is the quota holding back abuse or legitimate traffic? | — (panel) |
| `reservations.security.quota_registry_reset` | counter | — | How many times was every client given a free window? | — (panel) |
| `reservations.outbox.dispatch.duration` | timer | — | Does the relay round fit in the 5 s interval? | — (panel) |
| `reservations.outbox.metrics.errors` | counter | — | Are the outbox gauges blind? | **9** |
| `reservations.messaging.enabled` | gauge 0/1 | — | Is the real publisher wired? | **8** |
| `reservations.security.pii.dev_key` | gauge 0/1 | — | Are documents encrypted with the repository's key? | **7** |
| `reservations.security.jwt.dev_tokens` | gauge 0/1 | — | Are development tokens accepted? | **7** |
| `http.server.requests` | histogram | `method`, `uri`, `status`, `outcome`, `exception` | Aggregated p95 across instances | **3** |

### What already existed and is kept

`reservations.cache.{gets,puts,evictions,errors,size}` ·
`reservations.outbox.{enqueued,claimed,dispatched,failed,deferred,pending,lag,dead,dispatched.retained,dispatch.skipped,dispatch.probes}` ·
`reservations.messaging.{consumed,out-of-order,dead-lettered,dlq.depth}` ·
`reservations.catalog.{errors,retries,budget_exhausted,fanout}` ·
`reservations.degraded.{responses,stale.age,exhausted}` ·
`resilience4j.circuitbreaker.*` · `jvm.*`, `hikaricp.*`, `process.*`

Two changes to what existed: the outbox gauges return `-1` instead
of `0` when the database does not respond, and the `type` label of the three messaging
counters is bounded to the vocabulary.

### Common labels and cardinality

`application`, `env`, `instance` on **every** meter, through
`MeterRegistryCustomizer`. `MeterFilter.maximumAllowableTags` cuts off at 1,000
series per meter: losing resolution on one is preferable to losing monitoring
altogether.

**Measured**: 8 buckets per `http_server_requests_seconds_bucket` series
(7 SLOs + `+Inf`), not ~70.

### The alerts

| # | Alert | Threshold | Window | Sev. |
|---|---|---|---|---|
| 1 | `CatalogIntegrationBroken` | `rate(reservations_catalog_errors_total{kind="integration"}[5m]) > 0` | 5 min | P1 |
| 2 | `WritesFailing` | rate of `outcome="error"` over writes `> 2 %` | 10 min | P1 |
| 3 | `CreateReservationSlow` | `histogram_quantile(0.95, …POST /v1/reservations) > 4` | 15 min | P1 |
| 4 | `OutboxLagging` | `reservations_outbox_lag_seconds >= 0 and > 300` | 10 min | P1 |
| 5 | `DeadNotifications` | `outbox_dead > 0 or dlq_depth > 0` | 30 min | P2 |
| 6 | `CredentialPressure` | `> 5/s` **and** `> 20×` yesterday's baseline | 15 min | P2 |
| 7 | `DevelopmentSecretsInUse` | either of the two gauges at 1 with `env != local` | 5 min | P1 |
| 8 | `MessagingPublisherDisabled` | `messaging_enabled == 0` with `env != local` | 5 min | P1 |
| 9 | `OutboxMetricsBlind` | `rate(outbox_metrics_errors_total[10m]) > 0` | 10 min | P2 |

All nine have `summary`, `impact` and **`action`**, and all nine pass
`promtool check rules` and evaluate to `health: ok` against the real application.

---

## 5. Final traceability map

A `POST /v1/reservations` with `X-Correlation-Id: audit-0000-0001`, hop by
hop. The "before" column is the verdict from §4 of the audit.

| # | Hop | Before | Now | How it travels |
|---|---|---|---|---|
| 1 | Frontend → `CorrelationIdFilter` | yes | **yes** | Header validated against `[A-Za-z0-9_-]{8,64}`, to the MDC and to the response |
| 2 | Filter → `RequestLogFilter` | — | **yes** (new) | Same thread. Writes the access line that did not exist before |
| 3 | Filter → `RateLimitFilter` | yes, with no useful record | **yes** | MDC. Now with `event=rate.limited` and a counter |
| 4 | Filter → 401 entry point | yes in the MDC, **no** in the log | **yes** | `event=auth.failed` at `WARN`, with `reason` |
| 5 | Controller → use case → persistence | yes | **yes** | Same Tomcat thread |
| 6 | Use case → **catalog fan-out** | **LOST** | **yes** | `ContextSnapshot.setThreadLocals()` + `MdcThreadLocalAccessor`. *Verified in the real run: the `RestCityCatalogClient` line comes out from `thread: virtual-103` with the id set* |
| 7 | Fan-out → **outgoing HTTP to the catalog** | **LOST** | **yes** | `X-Correlation-Id` through an interceptor + `traceparent` through the instrumentation |
| 8 | Use case → `DegradationRecorder` → header | yes | **yes** | Its own `ThreadLocal`; the access log reads it already complete |
| 9 | Use case → `audit_log` row | yes | **yes** | No changes |
| 10 | Use case → `EventEnvelope` | yes | **yes** | Envelope field |
| 11 | Outbox → **relay `@Scheduled`** | **LOST** | **yes** | `MdcTaskDecorator` → `job-outbox-relay-<8hex>` |
| 12 | Relay → publication | recovered | **yes** | Overwritten with the one from the request that originated the fact |
| 13 | Publication → **rest of the round** | **LOST** | **yes** | The previous MDC is **restored** instead of deleted |
| 14 | Relay → broker → consumer | recovered, except for an unreadable body | **yes, also with an unreadable body** | AMQP properties before parsing, and the envelope afterwards |
| 15 | Consumer → use case → delivery | yes | **yes** | Same container thread |
| 16 | Consumer → retry queue | yes | **yes** | The envelope travels in the body |
| 17 | Consumer → dead letter | yes in the body, **no** in the log | **yes in both** | See hop 14 |
| 18 | `POST` → **messaging purge** | **LOST** | **yes** | `job-messaging-purge-<8hex>` |
| 19 | Operator → `/actuator/outbox` → requeue | **LOST**, and without an actor | **yes, and with an actor** | `OpsActor.current()` → `actorRef` |
| 20 | Container → `ERROR` dispatch (`/error`) | **LOST** | **yes** | `setDispatcherTypes(REQUEST, ASYNC, ERROR)` |

**Of 19 hops, 8 lost the id. Now none of them do.**

### The `correlationId` and the `traceId` coexist

| | `correlationId` | `traceId` |
|---|---|---|
| Coverage | 100 % of requests | only the sampled ones (1.0 local, 0.1 production) |
| Where it lives besides the log | Response header, `correlation_id` column of `audit_log`, `EventEnvelope` field | Tempo and the MDC |
| Lifetime | That of the audit trail (years) | That of the trace (days) |

The pivot is direct and it is **provisioned**: the Loki datasource has a
`derivedField` on `traceId` that opens the trace in Tempo from the same
Grafana. *Verified: the `traceId` of a log line resolves in Tempo's
`/api/traces/{id}` with its spans.*

---

## 6. What is not remediated in this step

| What | Why | What it would take |
|---|---|---|
| **Spring's and Hibernate's `DEBUG` dump the model and response bodies** (`Writing [ReservationResponse[…userId=ana.perez@example.com…]]`, whole JPA entities) | It is not fixed by writing our own lines better: it is the framework logging its own work. The API contract exposes the email as `userId`, so the response body **is** personal data | It is mitigated by configuration —`logging.level` leaves those packages at their default, which is not `DEBUG`— and the gate excludes it explicitly. Really closing it requires either a Logback filter that redacts by pattern across all loggers, or changing the contract so that `userId` is the internal id |
| **`reservations.security.metrics-scrape-open`** opens `/actuator/prometheus` without a token | The design assumes that the scrape "reaches 9090 and that is it" and the security chain also covers the management context. The alternatives were a long-lived token written in the repository or opening it unconditionally | Off by default and defensible **only** as long as the management port is not published. In a real environment, the scrape authenticates: `authorization.credentials_file` in `prometheus.yml` with a service token rotated by the secrets manager |
| **There is no `promtool test rules` with synthetic series** | `promtool check rules` validates the syntax and `AlertRulesTest` the contract; what is missing is testing that each alert **fires when it should** | A `docker/prometheus/rules/reservations_test.yml` with synthetic series per alert. It is half an hour of work and changes no code |
| **The dashboards are written as JSON by hand** | It is the format Grafana provisions without any extra tooling, and with `GrafanaDashboardsTest` covering what breaks silently —nonexistent datasource, nonexistent series, repeated uid— the real risk is bounded | If the panels grow or repeat across services, generate them from code (Grafonnet / Foundation SDK): hand-written JSON does not compose or take parameters |
| **`GrafanaDashboardsTest` does not check that a query RETURNS data** | That requires the application running and traffic, which is an integration test with nine containers | The verification script in §7 does it by hand against the running stack; automating it would be an IT that starts the whole profile |
| **The `outbox.publish` span does not hang from the original request through a span link** | §5.3 describes it well —between the `POST` and the dispatch up to 5 s go by and the server span has already closed—, and the automatic instrumentation does not do it on its own | Add `traceparent` as a field of the `EventEnvelope` and open the consumer span as a remote child. It is a change to the message contract and deserves its own step |
| **`instance` as a common label** | With aggressive autoscaling and ephemeral pods it means series churn | It is noted with its threshold (~50 instances) and its way out: remove it from the common labels and leave it to the scraper as `pod` |
| **There is no latency alert for the `PUT`** | A design decision, and it is still correct: the target is 4.5 s and the worst measured case is 7.1 s. An alert against a ceiling the system does not meet always fires | The 4.5 s bucket is already in the histogram: the alert is written the day the 2.6 s of the previous read are cut down |

---

## 7. Verification commands

### Start the environment

```bash
cp .env.example .env
docker compose up -d
```

```bash
docker compose --profile observability up -d
```

With the profile you get `Prometheus` on `127.0.0.1:9091`, `Grafana` on `:3000`
(anonymous, read-only), `Loki` on `:3100` and `Tempo` on `:4318`. All four are
OSS and run entirely locally: none of them asks for an account.

### Run the build and the tests

```bash
./mvnw verify
```

`verify` runs the unit tests, the integration tests against Testcontainers and the
sensitive-data gate. Without Docker, `./mvnw test` runs only the unit tests.

### Start the application against the stack

```bash
METRICS_SCRAPE_OPEN=true TRACING_EXPORT_ENABLED=true LOG_FORMAT=json ./mvnw spring-boot:run > docker/logs/app.log
```

The three variables are off by default: the application starts and the
tests pass without any of the five containers, just as it starts without Redis,
without a broker and without the catalog.

### Follow a request end to end

```bash
curl -i -H 'X-Correlation-Id: audit-0000-0001' -H "Authorization: Bearer $TOKEN" http://localhost:8080/v1/reservations
```

The five places where that value has to appear:

```bash
grep audit-0000-0001 docker/logs/app.log | jq -r '[.level, .event, .logger] | @tsv'
```

```bash
docker compose exec postgres psql -U reservations -d reservations -c "SELECT action, correlation_id FROM audit_log ORDER BY id DESC LIMIT 5"
```

```bash
docker compose exec postgres psql -U reservations -d reservations -c "SELECT type, correlation_id FROM outbox_message ORDER BY sequence DESC LIMIT 5"
```

```bash
curl -sG 'http://127.0.0.1:3100/loki/api/v1/query_range' --data-urlencode 'query={service="flight-reservations"} | json | correlationId="audit-0000-0001"' | jq -r '.data.result[].values[][]'
```

And from the log to the trace, which is the pivot from §5.4:

```bash
curl -s "http://127.0.0.1:3200/api/traces/$(grep -m1 audit-0000-0001 docker/logs/app.log | jq -r .traceId)" | jq '[.batches[].scopeSpans[].spans[].name]'
```

### Check that there is no PII in the output

```bash
./scripts/pii-log-gate.sh target
```

It runs on its own inside `./mvnw verify`, in the `verify` phase, after failsafe.
It checks the ~1,100 records of our own that the suite writes against seven patterns
—email, JWT, `Authorization: Bearer`, the marker of the development encryption
key, last names and documents from the fixtures, and PostgreSQL's `Detail: Key (…)=(…)`—
and fails the build on a single match.

### Check the dashboards

```bash
curl -s -u admin:reservations-local 'http://127.0.0.1:3000/api/search?type=dash-db' | jq -r '.[] | "\(.uid)\t\(.title)"'
```

Three dashboards in the *Reservations* folder. You do not need a credential to look
—anonymous users get in as *Viewer*—; the credential is for exploring and editing.

And to check that the panels are not empty because of a broken query, rather than
because of a healthy system, each query can be run against the
real datasource through Grafana itself:

```bash
curl -s -u admin:reservations-local -G 'http://127.0.0.1:3000/api/datasources/proxy/uid/prometheus/api/v1/query' --data-urlencode 'query=sum by (outcome) (rate(reservations_operations_total[5m]))' | jq '.data.result | length'
```

### Check the alerts and the buckets

```bash
docker compose exec prometheus promtool check rules /etc/prometheus/rules/reservations.yml
```

```bash
curl -s 'http://127.0.0.1:9091/api/v1/rules' | jq -r '.data.groups[].rules[] | "\(.name)\t\(.labels.severity // "-")\t\(.health)"'
```

```bash
curl -s http://localhost:9090/actuator/prometheus | grep -oE 'http_server_requests_seconds_bucket.*le="[^"]+"' | grep -oE 'le="[^"]+"' | sort -u
```

Eight values: `0.2`, `0.5`, `1.0`, `2.0`, `4.0`, `4.5`, `8.0` and `+Inf`. If
dozens showed up, `percentiles-histogram` sneaked back in.

---

## 8. The volume, measured

**Measured, not estimated**: 535 bytes on average per record of our own at `INFO`+,
over the 67 produced by a startup plus the 15 tests of `ReservationApiIT`.

The design estimated ~450 bytes. The ~85 of difference are `traceId` and `spanId`
—which the design listed as mandatory and did not count in the calculation— plus
`actorRef`.

### Lines per operation

| Operation | Before | Now | Which ones |
|---|---|---|---|
| Happy `POST /v1/reservations`, 8 cities | **1** | **2** | `http.request` + `reservation.created`. The 8 catalog queries produce no `INFO` line |
| Degraded `POST` | 2–4 | **3–4** | the two above + `degraded.served` per dependency |
| `GET` by id / list | **0** | **1** | `http.request` |
| `PUT` / confirmation / cancellation | 2 | **2** | `http.request` + the domain event |
| 401 / 403 / 409 / 429 | **0** | **2** | `http.request` + the security or conflict event |
| Relay round with work | 1 | **1** | `outbox.relay.tick` |
| Relay round with no work | 0 | **0** | the tick guard |
| **Relay round with the broker down and a backlog** | **3** | **0** | finding 28: the guard looks at `dispatched + failed` |
| Consumed message | 2 | **1** | `consumer.applied`; `notification.delivered` went down to `DEBUG` |
| **`POST` with Redis down** | **~16** | **1** | finding 31: one warning per request |

### What was lowered to compensate

The schema adds `http.request`, which is the most frequent line in the system:
+100,000/day in the design's volume scenario. To compensate, four
things were lowered and one changed its guard:

| What was lowered | From → to | How much it saves/day |
|---|---|---|
| `notification.delivered` (it duplicated `consumer.applied`) | INFO → DEBUG | **−10,500** |
| `outbox.deferred` ("N messages released") | INFO → DEBUG | −8,000 in normal operation; **−720,000 during a broker outage** |
| `outbox.not_attempted` and `outbox.probe` | INFO → DEBUG | variable; it is one line **per message** during an outage |
| The degraded cache warning from the second one in the same request onward | WARN → TRACE | **−1.5 M during a Redis outage** (it was 12 times the full daily budget) |
| The relay tick guard | `total()` → `dispatched + failed` | **−2,160/hour** during a broker outage |

### The budget

| Source | Lines/day |
|---|---|
| `http.request` | 100,000 |
| Domain events | 10,500 |
| Relay rounds with work | ~8,000 |
| Consumed messages | 10,500 |
| `WARN` + `ERROR` (~1 % of requests) | ~1,500 |
| Startup and purge | ~50 |
| **Total** | **~130,500** |

At 535 bytes: **~70 MB/day**, **~2.1 GB/month uncompressed**, ~210 MB/month
compressed 10:1. With 30 days of retention it fits on a laptop's disk and in
the free tier of any SaaS with two orders of magnitude of margin.

**And now the bad day is budgeted too**, which is what §8 of the
design did not have:

| Scenario | Before | Now |
|---|---|---|
| Redis outage, 100,000 requests | ~1.6 M lines (12× the **daily** budget) | ~100,000 (1 per request) |
| 1 h broker outage with a backlog | 2,160 lines + 1 per message in the batch | **0** from the tick; the circuit transition is logged once |
| Catalog outage, `POST` with 8 cities | up to ~48 `WARN`s per `POST` | up to ~9: one per city plus the exhausted-budget one |

The JSON record weighs ~3 times what the previous text line did (~180 bytes).
That is what is paid, and it is paid for three concrete things: that
`correlationId`, `event` and `reservationId` are indexed fields and not a
substring that has to be parsed with a different regular expression per message
format; that the schema survives a change of wording; and that a line
break in a third-party error body can no longer fabricate a fake
record.
