# 0016 — Bounded-cardinality metrics and six alerts versioned in the repository

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [19 — Observability design](../prompts/19-observability-design.md)
- **Implemented in:** [21 — Observability implementation](../prompts/21-observability-implementation.md)
- **Full design:** [`docs/observability/design.md`](../observability/design.md) §4 and §6
- **Complements:** [0015 — JSON logs](0015-structured-json-logging.md)
- **Guarded by:** `MetricsCatalogTest`, `AlertRulesTest`, `GrafanaDashboardsTest`, `ObservabilityIT`

## Context

There were metrics, and they were those of the internal components: cache, outbox,
messaging. What was missing was precisely what gets asked during an incident —how many
reservations per minute, what percentage fails, how long the `POST` takes, how long
the catalog takes, how many responses went out degraded—. And there was **nowhere
to see them**: without a Prometheus registry, the only way to read a metric was
to request it through `/actuator/metrics`, one at a time, with the server at hand.

There were no alerts either. No definition of which value of which metric warrants
waking someone up, which in practice means nobody finds out about anything
until a user writes in.

Two constraints shaped the work: **bounded cardinality** —a label
with a reservation id is one time series per reservation, and that takes a
Prometheus down— and **free tier**: whatever is added has to run locally and for free.

## Decision

**Micrometer with a Prometheus registry, a metrics catalog where each one
answers a concrete question, and six alerts versioned alongside the code.**

1. **`/actuator/prometheus` on the management port (9090), which the deployment does not
   publish.** Metrics reveal business volumes and the real surface of
   the API: they are scraped from the internal network, not from outside.
2. **A metric exists if it answers a question.** On top of what already
   existed, the catalog adds latency and error rate per business operation, latency and
   result of each call to the catalog, the itinerary fan-out and the
   responses served degraded.
3. **No label takes an unbounded number of values.** No reservation
   or user ids. `MetricsCatalogTest` verifies the catalog.
4. **Latency buckets are declared**, they are not the library's: the
   SLOs of `http.server.requests`, `reservations.catalog.call` and
   `reservations.catalog.fanout` are configured in `application.yml` with the
   ceilings from [0014](0014-request-latency-budget.md), so that the
   histogram can answer whether the budget is met.
5. **Six alerts, and the criterion for one to exist is that you can answer
   what is broken for the user and what the person who receives it does.** If either of the
   two answers is "it needs investigation", it is not an alert: it is a dashboard panel. Two
   severities: P1 wakes someone up, P2 opens a ticket.

   | # | Alert | Sev. |
   |---|---|---|
   | 1 | Catalog integration broken (the only failure without a fallback) | P1 |
   | 2 | More than 2% of writes failing | P1 |
   | 3 | The `POST` went over budget (p95 > 4 s) | P1 |
   | 4 | Outbox lag > 300 s: someone booked and did not get the email | P1 |
   | 5 | Dead notifications (dead outbox or DLQ with depth) | P2 |
   | 6 | Credential pressure: token failures well above the baseline | P2 |

6. **The rules live in the repository** (`docker/prometheus/rules/`), are
   deployed as code and have a test (`AlertRulesTest`). So do the Grafana
   dashboards, provisioned from files: a Grafana that has to be configured
   by hand after every `down -v` is used by nobody.
7. **What is NOT alerted on, on purpose**: Redis down, RabbitMQ down, circuit
   open, `4xx` rate and degraded responses. The first two are
   optional dependencies whose real damage is measured by alerts 3 and 4; an open
   circuit is the system **working** —it decided to stop paying for timeouts—; a
   `409` because of a stale `If-Match` is the API doing its job. This list is part
   of the design, not an omission.
8. **The observability stack runs locally and behind a compose profile**
   (`--profile observability`): Prometheus, Grafana OSS, Loki and Tempo, all four
   published only on loopback. The everyday `docker compose up` still
   starts four services, not eight.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Keep reading `/actuator/metrics` one at a time** | There is no time series, no percentiles and no alerts: it is an instantaneous value you have to go and fetch | Nothing |
| **Exposing `/actuator/prometheus` on the public port** | It reveals business volumes and the real surface of the API to anyone who can reach it | An authenticated scrape from outside the network; the `METRICS_SCRAPE_OPEN` switch remains for that case |
| **An observability SaaS** (Datadog, New Relic, Grafana Cloud) | Free tier with limits and an account to create in order to start the project. Prometheus + Grafana OSS + Loki + Tempo run entirely locally without an account. Grafana Cloud is noted as the target for a real environment | A genuine production environment; the metrics format does not change |
| **Labeling by reservation or user id** | One time series per reservation. It is the fastest way to take a Prometheus down, and the specific information is precisely what logs and traces provide | Nothing |
| **Alerting on every open circuit** | An open circuit is a correct decision by the system. Waking someone up for it teaches people to ignore the alert | A circuit open for hours: that is a dashboard panel, and it deserves review during business hours |
| **Alerting on `PUT` latency** | The measured worst case (7.1 s) is above the target (4.5 s): the alert would always fire, and an alert that always fires stops being read | Cutting down the 2.6 s of the prior read ([0014](0014-request-latency-budget.md)); the histogram already has the bucket to verify it |
| **Alertmanager in the local compose** | A fifth container to decide who gets paged, which is a decision of the environment and not of the repository. The rules can be seen firing in Prometheus's *Alerts* tab, which is what is needed to write them | A real deployment |

## Consequences

### Pros

- **The questions of an incident have answers without logging into the server**: what
  percentage of writes fails, how long the catalog takes, how many responses
  went out degraded, how much lag the outbox has.
- **Alerts are reviewed in a pull request**, like code, and a badly
  written rule breaks the build.
- **The latency budget is verifiable in production**, not only in the
  test: the 4 s bucket of `http.server.requests` exists for that.
- **Starting the whole stack locally is one command**, with datasources and dashboards
  already provisioned.

### Cons, and accepted

- **The six alerts do not cover everything, and that is on purpose.** A failure mode that is not
  on the list wakes nobody up: it is discovered on a dashboard or by a user.
  It is the explicit trade-off against noise.
- **The thresholds come from today's behavior.** The 2% of alert 2 and the
  300 s of alert 4 are judgment calls, not measurements of a long baseline; they will
  need adjusting with real traffic.
- **Six hundred megabytes of RAM** if someone starts the observability profile;
  that is why it sits behind a profile.
- **Cardinality is a discipline, not a barrier.** `MetricsCatalogTest`
  protects the known catalog: a badly chosen new label in a new
  component can get through.
- **There are three places to look** —metrics, logs and traces— and correlating them
  is manual work except for the `correlationId` and the `traceId`.
- **Without a backend, metrics are still published and nobody reads them.** The
  application starts anyway, which is the usual rule, and the consequence is that
  an environment without scraping looks healthy because nothing fails.
