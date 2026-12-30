# 0009 — The city catalog is integrated behind a port, with explicit failure classification

- **Status:** Accepted — its numeric values were recalibrated by [0012](0012-circuit-breakers-and-failure-classification.md)
- **Date:** 2026-09-25
- **Source prompt:** [08 — REST adapter to an external service](../prompts/08-external-service-rest-adapter.md)
- **Builds on:** [0001 — Hexagonal architecture](0001-hexagonal-architecture-in-a-single-module.md)
- **Guarded by:** `RestCityCatalogClientTest`, `CityCatalogValidationTest`, `CatalogResilienceIT`, `HexagonalArchitectureTest#noTransactionalClassReachesTheAirportCatalog`
- **Shown in:** [C4 context and container diagrams](../architecture/c4.md)

> Written retroactively on 2026-09-25. The number reflects the order in which the
> decision was made, not the order in which the document was written.

## Context

Validating that the origin and destination of each leg exist is a requirement of creation
and modification. The open question since the first prompt was against what:
our own master data or an external provider. It was settled in favor of the second — there is an
`api-catalog` with its own database, authenticated with an API key in a header.

That puts **a synchronous network dependency on the path of the `POST`**, which is
exactly what the system had been avoiding with the rest of its integrations.
And it is not one call: a round-trip itinerary with a stopover is eight city
codes, and up to eleven in the worst case observed.

The provider also has an ambiguous response whose reading has to be decided:
it returns `200` with an empty body for a city that does not exist, instead of a
`404`.

The constraint at the time was explicit and counterintuitive: **no timeouts and no
retries**, distinguishing 4xx from 5xx. That set the order of the work — first
know *what class* of failure each response is, then what to do with each class.

## Decision

**The catalog lives behind `AirportCatalogPort`, and what crosses that port is not
an HTTP response: it is one of three things, decided explicitly by the
client.**

| What comes from the provider | How it is classified | What it is |
|---|---|---|
| `200` with a valid body | the city | response |
| `404`, or `200` with an empty body | `Optional.empty()` | **business response**: the city does not exist. The provider is healthy |
| `5xx`, `429`, timeout, connection error | `AirportCatalogUnavailableException` | **transient failure**: the request is fine, the problem is on the other side |
| `4xx` other than 404, expired credential, body outside the contract | `AirportCatalogIntegrationException` | **permanent failure**: the same request gives the same result until a person intervenes |

That table is the decision. Everything else derives from it: what is retried, what
counts toward a circuit, what is alerted on and which HTTP code the user sees. Without it,
"the catalog failed" is a single thing and no policy is possible.

Around it, four more decisions:

1. **An empty `200` means "does not exist", not an error.** The provider defines it and we
   absorb it at the edge: no other component learns about the ambiguity.
2. **Timeouts are declared per provider, not globally.** They are in
   `AirportCatalogProperties`, not in a global HTTP configuration: what
   this catalog tolerates does not have to be what the next service tolerates.
3. **Only `GET /city/{code}` is retried**, which is idempotent. There is no
   retry on any write.
4. **The catalog call is outside every transaction**, and there is an
   ArchUnit rule that enforces it. Without that, the provider's slowness would be exhaustion
   of the Hikari pool: a degraded catalog would bring down the whole API, including the
   `GET`s that do not even touch it.
5. **Without a configured `base-url`, the port is served by an in-memory stub**
   (`StaticAirportCatalog`). The build cannot depend on a provider being
   up. With `base-url` configured and without TLS, the application **does not start**:
   the API key travels in a header and without TLS it can be read along the way.

**The numbers in force are not the ones in this ADR.** The original constraint —no
timeouts, no retries— was lifted later: today there is `connect-timeout: 300ms`,
`read-timeout: 700ms` and two attempts with backoff and jitter, calibrated in
[0012](0012-circuit-breakers-and-failure-classification.md) and
[0014](0014-request-latency-budget.md). What did not change is the
classification: those ADRs use it as is and added a single distinction to it, the
`429`.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Our own airport master data** (`airport` table in our database) | Zero latency and zero dependency, in exchange for owning data that changes and that we do not generate: it would have to be synchronized with someone anyway, and that synchronization is the same integration moved somewhere else | A catalog that stops changing, or a provider that offers a full dump instead of a lookup by code: then it pays to replicate it and query it locally |
| **Propagating the HTTP exception as is** (`RestClientException` upward) | The use case would have to understand status codes to decide whether to reject the reservation or retry, and `application` would come to know HTTP | Nothing: it breaks [0001](0001-hexagonal-architecture-in-a-single-module.md) |
| **Treating any catalog failure as "the airport does not exist"** | It is the tempting shortcut and the worst of all: it turns a provider outage into a `400 UNKNOWN_AIRPORT` on an airport that does exist, lies to the user and makes them correct a correct form | Nothing |
| **A single exception class for all failures** | Without the transient/permanent distinction you cannot decide what to retry or what to alert on: an expired credential and a `503` would get the same treatment, and the first would be retried forever | Nothing |
| **A client generated from the provider's OpenAPI** | The provider has no published contract, and the behavior that has to be modeled is precisely the one a generated contract does not capture: the empty `200` | The provider publishing a versioned contract |

## Consequences

### Pros

- **A catalog `503` never turns into a `400` for the user.** It is the
  concrete result of the table, and `CatalogResilienceIT` verifies it.
- **The policy can be changed without touching the HTTP client.** Retries,
  circuit, bulkhead and budget were added later as decorators
  around `RestCityCatalogClient`, which did not change a line.
- **A slow catalog does not take database connections.** The ArchUnit rule that
  guarantees it (`noTransactionalClassReachesTheAirportCatalog`) is the repository's first
  resilience defense, and it predates there being any.
- **The project starts and the suite runs without the provider**, thanks to the stub.

### Cons, and accepted

- **There is a network dependency on the write path, and it cannot be
  removed.** Everything that came later —cache, circuit, budget, *stale*— exists
  to bound that fact, not to eliminate it.
- **The cost grows with the size of the itinerary.** Eleven cities are eleven
  lookups. The fan-out with a budget ([0014](0014-request-latency-budget.md))
  bounds the clock, not the number of calls.
- **The classification is an interpretation of the provider's behavior, not
  of a contract.** If `api-catalog` starts returning an empty `200` during a
  partial outage, we will read it as "the city does not exist" and we will reject
  valid reservations. It is the structural risk of the decision and it has no mitigation
  inside our code: what exists is the alert on
  `reservations.catalog.errors{kind="integration"}` and the rate of `400`s for
  unknown airports.
- **The API key is a long-lived credential in an environment variable.**
  Rotating it is an environment change, not a commit, but there is no automatic rotation.
- **The stub lies comfortably.** An environment with an empty `base-url` validates against
  a fixed list and looks healthy. It is announced at startup, with the same risk —and the
  same mitigation— as the broker fallback in [0004](0004-asynchronous-messaging-and-broker.md).
