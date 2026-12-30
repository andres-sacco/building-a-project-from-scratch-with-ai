# 0017 — Distributed tracing, with a small and explicit scope

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [19 — Observability design](../prompts/19-observability-design.md)
- **Implemented in:** [21 — Observability implementation](../prompts/21-observability-implementation.md)
- **Full design:** [`docs/observability/design.md`](../observability/design.md) §5
- **Builds on:** [0014 — Request latency budget](0014-request-latency-budget.md)
- **Guarded by:** `ObservabilityIT`, `MdcPropagationTest`

## Context

The obvious objection to tracing in this system is correct for almost everything:
**it is a single service, the `correlationId` is enough**. For the `GET` by id, for
the listing and for any path that only touches the database, a couple of log
lines and the pool gauges answer everything.

There is one case where it is not enough, and it is the one that hurts the most.
[0014](0014-request-latency-budget.md) made a `POST` with a stopover
resolve up to eleven cities **in parallel, on virtual threads, against a
shared time budget**, and each one goes through four decorators plus
a cache with a grace window. When that `POST` takes 3.2 s, the operational
question is *which of the eleven consumed the budget and in which decorator the
time went*. With logs that is eleven lines with no guaranteed order among them and no
individual duration: you have to rebuild the parallelism by hand by reading
timestamps. With a trace it is a bar chart.

The second case, a smaller one: the hop `request → outbox → relay → broker →
consumer` is followed today through the `correlationId`, which says *that* it happened but not
*how long each leg took*.

## Decision

**Yes to tracing, with Micrometer Tracing over OpenTelemetry and OTLP
export, and with a scope limited to the paths where a trace answers something that
the other two pillars do not.**

1. **The scope is small and written down.** There is a span for the HTTP request, for the
   itinerary fan-out and for each city resolution, and for the legs of the
   asynchronous path. There is **no** span per JDBC statement: it would multiply the
   volume by ten to say what the pool already says.
2. **The `correlationId` and the `traceId` coexist, and neither replaces the other.**
   The `correlationId` always covers **100%** of requests, travels in the
   response header, in the event envelope and in the
   `correlation_id` column of the audit table, which has a retention of years. The
   `traceId` only exists for sampled requests and lives as long as the
   trace lives. An identifier that sometimes does not resolve is useless for what the
   audit needs. Both are in the MDC and in every log line, so the
   pivot is direct: from the complaint to the log by `correlationId`, from the log to Tempo by
   `traceId`.
3. **Sampling `1.0` in local and `0.1` in production.** 10% characterizes
   latency; for the specific case there is the log, which covers 100%.
4. **Export is off by default** (`TRACING_EXPORT_ENABLED`). Just
   like Redis, the broker and the catalog: the application starts and the suite runs without
   a tracing backend.
5. **The backend is Tempo, in the compose observability profile**, OSS and
   local, without an account.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Postponing tracing** | It is defensible: it is the most expensive of the three pillars. We chose not to wait because the case that justifies it —the fan-out with a budget— **already exists**, it is not hypothetical. The triggers that would have forced a review were written down anyway: the catalog becoming our own service, a second consumer of `reservations.events` appearing in the same business flow, or the `POST` p95 violating its SLO with no attributable cause | — |
| **Replacing the `correlationId` with the `traceId`** | With 10% sampling, 90% of the `traceId`s do not exist in any backend, and the audit column —a compliance artifact with a retention of years— would end up pointing to traces that were never stored | 100% sampling and retention equivalent to the audit's, which nobody is going to pay for |
| **One span per JDBC statement** (full automatic instrumentation) | Ten times the volume to say what `hikaricp.connections.*` and the `statement_timeout` already say | A specific suspicious query: that one is instrumented, not all of them |
| **Error-based sampling (*tail sampling*) in the application** | Always keeping the traces that failed requires deciding after the request has finished, and that is a decision of the collector, not of the process | Volume that justifies it; it is added in the collector without touching the application |
| **Zipkin / Jaeger instead of OTLP + Tempo** | They work just as well; OTLP is the protocol that does not tie you to a backend, and Tempo shares Grafana with metrics and logs, which is what makes the pivot from a log line possible | A backend already installed in the organization that speaks another protocol |

## Consequences

### Pros

- **The itinerary fan-out can be diagnosed.** Which of the eleven cities
  consumed the budget and in which decorator the time went is a chart, not
  a manual reconstruction.
- **The asynchronous path is no longer a black box in time**: you can see how long
  each leg took between the request and the consumer, and not only that they happened.
- **From a user's complaint to the trace there are two hops**, both automatic,
  because both identifiers are in every log line.
- **It does not tie us to a vendor**: OTLP is the protocol, the backend can be changed without touching
  the code.

### Cons, and accepted

- **Three more dependencies in the `pom.xml`** (tracing bridge, OTLP exporter,
  context propagation) and one more container if you want to see anything.
- **Sampling means that the request someone cares about is often
  missing.** It is the flip side of the 10%, and it is why the `correlationId` is not
  retired.
- **The overhead exists.** Instrumentation costs CPU and memory on the request
  path, exactly on the path that [0014](0014-request-latency-budget.md)
  is trying to shorten. It is bounded by the small scope and by sampling.
- **Two identifiers for the same thing** is one more concept to explain to
  newcomers, and the question "which one do I use?" is answered with the table in the design,
  not with intuition.
- **Without a collector, traces do not exist** and nothing warns you. It is the same decision as
  always —the application does not depend on its observability— with the same risk: a
  misconfigured environment looks healthy.
