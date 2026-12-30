# 20 — Observability audit: unstructured logs, sensitive data and broken traces

**Stage:** Review

**Expected output:** Table of findings with risk, evidence, how to detect it and mitigation

---

## Role

Act as an observability reviewer, focused on the failures that are only discovered on the day of the incident, when the log you needed is not there or says what it should not.

## Context

The flight reservation system (Java 21 + Spring Boot 3.5, hexagonal architecture, PostgreSQL + Redis + RabbitMQ) has a newly designed observability strategy and a partial implementation already in the repository.

**What is in the code today:**

- `infrastructure/security/CorrelationIdFilter`: an `X-Correlation-Id` per request, validated against `[A-Za-z0-9_-]{8,64}` before accepting the client's one, put in the MDC (`correlationId`, `clientIp`) and returned in the response, with cleanup in the `finally` block.
- `application/service/OutboxDispatcherService` and `infrastructure/adapter/in/messaging/ReservationEventListener`: put the `correlationId` back in the MDC from the envelope, and remove it when they finish.
- `infrastructure/logging/PiiMasker`: masks emails, omits documents and names.
- `infrastructure/logging/LogSanitizer`: sanitizes line breaks and control characters from external data and truncates to 512 characters, so that a provider cannot forge fake records.
- Micrometer metrics: `reservations.cache.*`, `reservations.outbox.*`, `reservations.messaging.*`, `reservations.security.pii`.
- Actuator on port `9090`, not published to the outside, with `health,info,metrics,outbox,messaging-dlq`. `OutboxEndpoint` and `DeadLetterEndpoint` let you inspect and reprocess dead letters.
- `logging.level.com.twa.reservations: INFO` is all the logging configuration there is: **there is no `logback-spring.xml`**, so the records come out in Spring Boot's default plain text.
- `log.warn(...)` and `log.trace(...)` calls spread across the adapters (`RetryingCityCatalogClient`, `CachingAirportCatalog`, `RestCityCatalogClient`, the messaging ones), with the data interpolated inside the message.
- **There are no traces**: neither `micrometer-tracing` nor OpenTelemetry is in the `pom.xml`. The `correlationId` **is not propagated** in the header of the outgoing calls to the `api-catalog`.
- **There is no Prometheus registry and no observability backend** in the `compose.yaml`, and **no alert is defined**.

**What the previous step provides:** the design from [19 — Observability design](19-observability-design.md): log field schema, severity level table, metrics catalog, decision on traces and alerts table.

The input of this prompt is **both things**: the design and the code that only half implements it today.

## Task

Audit the design and the implementation looking for the failures that go unnoticed in a normal review. At a minimum:

1. **Unstructured logs**: go through the `log.*` calls in the repository and mark where the important data travels interpolated in free text instead of in its own field. A record that you cannot filter by city code, by reservation id or by dependency is useless for an investigation.
2. **Sensitive data in the logs**: look explicitly for passwords, tokens, keys, authorization headers, the catalog API key, emails, documents and passenger names written in clear text. Include what is logged indirectly: the body of a provider error, an exception with the full message, a URL with parameters.
3. **Inconsistent severity levels**: find the cases where something expected is logged as `ERROR` and the cases where something the user lost is logged as `WARN` or not logged at all. An `ERROR` that shows up a hundred times per hour in normal operation stops meaning anything.
4. **Broken end-to-end traceability**: verify whether the same request can be followed from the frontend `POST` to the event consumer. Mark every hop where the `correlationId` is lost: the outgoing call to the catalog, the scheduled tasks, the threads that do not inherit it, the outbox purge.
5. **Missing records**: critical events that today leave no trace. At a minimum, review the authentication failure, the rate-limiting rejection, the optimistic locking version conflict, the response served by *stale-while-error* and the message that reaches the dead letter.
6. **Metrics that answer no question**, and questions with no metric: contrast the design's catalog with what exists today. Review the cardinality of the proposed tags.
7. **Alerts**: if the design proposes any, verify that it is actionable —that whoever receives it knows what to do— and that its threshold does not create noise. Also mark what can break without any alert noticing.
8. **Cost and volume**: estimate how many log lines a `POST /v1/reservations` generates with the proposed schema, and how many the outbox relay generates per hour under normal load. An `INFO` per catalog query means 8 lines per reservation.

For **each finding**, in addition to the problem, define **how to detect it concretely** —a test that can be run, not a visual inspection—. For example, and without being limited to this:

- take a real sample of logs from startup and from a full `POST` and compare it field by field against the defined schema;
- look explicitly for passwords, tokens and PII in the captured output of the test suite before going to production, as a check that can be automated;
- send a request with a known `X-Correlation-Id` and verify that the same value appears in all the records of the request, in the event envelope and in the consumer's records;
- force a dependency failure and verify that it is logged with the level it deserves and with the cause, not only the symptom;
- ask the AI to review a sample of real logs against the schema and report the deviations.

## Constraints

- **Only findings with evidence**: each one must point to a file and a line of the repository, to a property in `application.yml` or to a concrete point of the design. No generic textbook risks.
- Distinguish **a real failure** from **an accepted and documented limitation** (the audit trail lives in the database and not in the logs on purpose, for example, and the health indicators are turned off by decision): the latter is listed separately, not as a finding.
- Prioritize by **impact on the incident**: first what prevents a diagnosis or exposes regulated data, then what is only an annoyance.
- **Sensitive data findings have maximum severity by default**, even if the data is in a `DEBUG` that is not emitted today: a hot level change turns it on.
- Do not propose the solution code yet: this step identifies and orders; the remediation is the next step.
- The detection tests must be able to run in the repository's environment (`compose.yaml` + `mvn verify`), without paid infrastructure.

## Output format

1. **Findings table**: # | finding | category (structure / sensitive data / severity / traceability / missing record / metrics / alerts / cost) | evidence (file:line or design point) | impact | severity.
2. **Detection table**: finding | concrete test that exposes it | expected result if it is right | expected result if it is wrong.
3. **Analyzed log sample**: the real records reviewed and, for each one, which schema field is missing or extra.
4. **Traceability map**: each hop of a request's path, with whether the `correlationId` survives or is lost and where exactly.
5. **Proposed mitigation** per finding, in one or two lines, without writing the code.
6. **Accepted limitations**, listed separately with the reason why they are not findings.
7. **Suggested remediation order**, with the criterion used to order it.
