# 0015 — JSON logs, with the same format in every environment

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [19 — Observability design](../prompts/19-observability-design.md)
- **Implemented in:** [21 — Observability implementation](../prompts/21-observability-implementation.md)
- **Full design:** [`docs/observability/design.md`](../observability/design.md) · **Audit:** [`docs/observability/audit.md`](../observability/audit.md) · **Implementation:** [`docs/observability/implementation.md`](../observability/implementation.md)
- **Guarded by:** `LogSchemaTest`, `MdcPropagationTest`, `CorrelationIdPropagationTest`, `scripts/pii-log-gate.sh` (gate in `./mvnw verify`)

## Context

There was no `logback-spring.xml`: Spring Boot's default text came out, with the
data interpolated inside the message and the MDC outside the line. The only control
was a global level. The javadoc of `LogSanitizer` —the class that sanitizes line
breaks in external data so that a `\n` does not fabricate a fake record— already
said it was a patch and that the real solution was to log in JSON.

The problem that creates is not aesthetic. With the data inside the message, every
query during an incident is a regular expression over free text, and every
change in a message's wording breaks the query someone wrote. There was
no level convention —each class wrote however it saw fit—, there was no
way to know which fields a record carries, and there was no check
that a passenger document was not being written.

What did exist, and was the foundation: the per-request `correlationId` in the MDC, which
also travels in the event envelope and is restored on consumption.

## Decision

**A single format, JSON to `stdout`, in every environment, with one field per
piece of data.**

1. **No "pretty" variant for development.** A different format in local is a
   schema that is only tested in production: the day a field is missing, nobody
   notices until it is needed. In the terminal it is read with `jq`; in the browser,
   with the Grafana of the local stack.
2. **The message no longer carries information.** `message` stays as fixed human
   text, not interpolated, and the data goes in its own fields.
3. **The piece that makes it compatible with hexagonal is SLF4J 2's fluent
   API.** `log.atInfo().addKeyValue("reservationId", …)` is `org.slf4j`, not
   the encoder's library: `application` declares **which data accompanies the fact**,
   and the encoder, which lives in `infrastructure` and is configured in XML,
   decides that the pair ends up as a JSON field. `domain` does not log at all.
   Two ArchUnit rules enforce it.
4. **A level table with a criterion, not a habit.** A
   dependency that degrades and recovers is not the same as a request the
   user lost; every `ERROR` that was expected and every user loss that
   left no trace was reclassified.
5. **The `correlationId` is in every record, including the ones that do not originate
   from an HTTP request**: it is propagated to the fan-out's virtual threads, to the header
   of outgoing calls to the catalog, to scheduled tasks and to the messaging
   consumer.
6. **The absence of PII is a build gate, not a review.**
   `scripts/pii-log-gate.sh` runs inside `./mvnw verify` and greps the captured
   output of **the whole suite** against personal data patterns: if
   a document, a token or an email shows up in plain text, the build goes red.
   `PiiMasker` and `LogSanitizer` are still the floor.
7. **Volume is part of the design and it is measured**: 535 bytes on average per
   record, ~130,500 lines/day, ~70 MB/day. To pay for the most frequent new line
   (`http.request`), five records were lowered in level, and the math
   is in the implementation.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Readable text in local, JSON everywhere else** | It is the most common setup and it means the schema is only exercised where it cannot be fixed cheaply. A missing field is discovered during an incident | Nothing; `jq` solves readability without splitting the schema |
| **Staying with plain text and improving `LogSanitizer`** | Sanitizing the text prevents external data from fabricating fake records, and it does not fix that every query is a regular expression over wording that can change | Nothing |
| **An appender that sends logs over TCP to the backend** | It adds a new failure mode —what happens when the backend does not respond— inside the process you are trying to observe. The application writes to `stdout` and the node agent collects | Nothing |
| **Using the encoder library's API in `application`** (`net.logstash.*`) | It would tie the application layer to the output format. SLF4J 2's fluent API gives the same without coupling | Nothing: there is an ArchUnit rule |
| **Manual review of PII in the logs** | It does not scale and it does not survive a rushed change. A gate that runs on every `verify` does | Nothing |
| **Version ranges for the encoder** | Field names are a contract: there are queries, dashboards and alerts written against them, and the default providers change between major versions. A silent upgrade would rename fields without anything failing until the day of the incident | Nothing |

## Consequences

### Pros

- **Searching by `correlationId` returns the whole request**, including the
  legs that run on another thread, in a scheduled task or on the other side of the
  broker. It is tested end to end (`CorrelationIdPropagationTest`,
  `MdcPropagationTest`).
- **Queries no longer depend on wording.** Changing the text of a
  message no longer breaks a dashboard.
- **A record that does not comply with the schema breaks the build** (`LogSchemaTest`), and so does a
  passenger document in the suite's output.
- **Events that used to leave no trace now do**: authentication
  failure, quota rejection, version conflict, response served
  *stale*, message that reaches the dead letter.
- **The bad day is budgeted.** A Redis outage with 100,000 requests
  produced ~1.6M lines —twelve times the full daily budget— and today it
  produces ~100,000: one per request.

### Cons, and accepted

- **Logs cannot be read without a tool.** A raw `tail` is unreadable; you
  need `jq` or the local stack. It is daily friction and it is the direct flip side of
  not having a development format.
- **One more dependency in the `pom.xml`**, with a pinned version and with the
  implicit coupling that the field names are a public contract.
- **Writing a log now has one correct form and several incorrect ones.**
  `log.info("Reservation {} created", id)` still compiles and does not comply with the schema:
  the test detects it, but the author had to learn the difference.
- **Volume grew in the normal case**: a `GET` went from 0 to 1 line, and
  `http.request` adds ~100,000/day. It was offset by lowering five records in
  level, which means readability of the happy path was bought by paying with detail on
  the degraded path —what went down to `DEBUG` is no longer visible in production unless
  someone raises the level on purpose.
- **The PII gate is a list of patterns.** It detects the known forms; a
  piece of personal data in a form that is not on the list gets through. It is much better than
  a manual review and it is not a guarantee.
