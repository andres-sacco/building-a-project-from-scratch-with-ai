# 17 — Resilience audit: circuits, fallbacks and retries that do not do what they claim

**Stage:** Review

**Expected output:** Table of findings with risk, evidence, how to detect it and mitigation

---

## Role

Act as a reliability reviewer, focused on the resilience failures that only show up when the dependency really goes down.

## Context

The flight reservation system (Java 21 + Spring Boot 3.5, hexagonal architecture, PostgreSQL + Redis + RabbitMQ) has a newly designed resilience strategy and a partial implementation already in the repository.

**What is in the code today:**

- `infrastructure/adapter/out/airport/catalog/RestCityCatalogClient`: classifies the catalog's response. 5xx, 429, timeout and connection error are `AirportCatalogUnavailableException` (transient); a 4xx that is not a 404, an expired credential or a body outside the contract are `AirportCatalogIntegrationException` (permanent); 404 and 200 with an empty body are `Optional.empty()`, which is a response and not a failure.
- `infrastructure/adapter/out/airport/catalog/RetryingCityCatalogClient`: 3 attempts, exponential backoff from 100 ms to 500 ms with jitter drawn over the upper half, retries **only** the transient exception. The `Sleeper` is injectable so that the tests verify the policy without actually sleeping.
- `infrastructure/adapter/out/airport/CachingAirportCatalog`: positive TTL of 30 m, negative TTL of 5 m and a *stale-while-error* of 2 h. If **nothing** is stored, the exception propagates.
- `infrastructure/cache`: `RedisCacheStore` with `timeout: 200ms`, `MeteredCacheStore` and `InMemoryCacheStore` as a fallback. A Redis error degrades to the origin.
- `infrastructure/adapter/out/messaging`: `RabbitEventPublisher` with publisher confirms and `confirm-timeout: 5s`; `LoggingEventPublisher` when messaging is turned off; `UnavailableDeadLetterQueue` when there is no broker.
- `application/service/OutboxDispatcherService` + `infrastructure/adapter/out/outbox/JdbcEventOutbox`: backoff from 5 s to 5 m, `max-attempts: 10`, `retry-ceiling: 6h`, `claim-lease: 2m`, `SELECT ... FOR UPDATE SKIP LOCKED`.
- `infrastructure/adapter/in/messaging/ReservationEventListener`: consumer retries through the TTL of the wait queue (`retry-delay: 30s`, `max-retry-rounds: 5`) and a DLQ.
- `application.yml`: `redis` and `rabbit` health indicators **turned off on purpose**, `server.shutdown: graceful` with 25 s, virtual threads enabled, Hikari pool of 20.

**What the previous step provides:** the design from [16 — Resilience design](16-resilience-design.md): circuit breaker thresholds, retry policies and fallbacks per dependency.

The input of this prompt is **both things**: the design and the code that only half implements it today.

## Task

Audit the design and the implementation looking for the failures that go unnoticed in a normal review. At a minimum:

1. **Badly calibrated circuits**: is there any circuit breaker whose threshold means it never opens —because the window is too large, the minimum number of calls is never reached, or the real error does not count as a failure—? And is there any that opens too easily and leaves something that was healthy without service?
2. **Misleading fallbacks**: does any fallback return data so stale that the user makes a wrong decision? Does any return a generic error that hides the cause? Does any swallow an exception that the flow needed to see? The catalog's 2 h *stale-while-error* is the obvious case to review, but not the only one.
3. **Retries on non-idempotent operations**: is there any point where a write is retried without an idempotency key to protect it? Include the implicit retries: the HTTP client's, the message consumer's and the outbox relay's.
4. **Fixed or missing backoff**: is there any retry with no wait, with a fixed wait or without jitter, that fires immediately against a target that is already down and makes the overload worse? Is there a ceiling, or does the exponential progression become absurd?
5. **Interaction between layers**: do the retries multiply when they are nested —the client's retry inside the use case's retry, or the consumer's on top of the broker's—? In the worst case, how many real requests does a single user request generate?
6. **Resource exhaustion**: with virtual threads and a pool of 20 connections, what happens to the latency and to the pool when the catalog accepts the connection and does not answer? Is there any point where a slow dependency consumes memory without limit (internal queues, buffers, accumulated retries)?
7. **Time budget**: add up the timeouts, retries and backoff of the full path of a `POST /v1/reservations` with a round-trip itinerary with a layover —8 city queries in series— and say how long it takes in the worst case. Compare it with what the frontend's HTTP client is willing to wait.
8. **Resilience observability**: can you tell, without logging into the server, whether a circuit is open, for how long, how many retries are being made and how many responses came from the fallback?

For **each finding**, in addition to the problem, define **how to detect it concretely** —a test that can be run, not a visual inspection—. For example, and without being limited to this:

- simulate a dependency outage and verify that the circuit actually opens, and after how many calls;
- confirm that the fallback responds with reasonable data and not with a generic error, and verify how old the data it returns can be;
- check the retry metric under load with the dependency down: if it grows without limit, there is a configuration problem;
- confirm that every retried write travels with an idempotency key;
- restore the dependency and verify that the circuit closes again on its own, without restarting the process.

## Constraints

- **Only findings with evidence**: each one must point to a file and a line of the repository, to a property in `application.yml` or to a concrete point of the design. No generic textbook risks.
- Distinguish **a real failure** from **an accepted and documented limitation** (the health indicators turned off on purpose, for example, or the missing time budget already noted in the javadoc): the latter is listed separately, not as a finding.
- Prioritize by **impact on the user and the business**, not by how easy it is to fix. A circuit that never opens on the `POST` path weighs more than a badly calibrated one on a secondary path.
- Do not propose the solution code yet: this step identifies and orders; the remediation is the next step.
- The detection tests must be able to run in the repository's environment (`compose.yaml` + `mvn verify`), without paid infrastructure. Stopping a container from `compose.yaml` counts as a valid way to simulate an outage.
- The latency budget numbers are calculated with the real values in `application.yml`, not with the library defaults.

## Output format

1. **Findings table**: # | finding | category (circuit / fallback / retries / backoff / nesting / resources / latency / observability) | evidence (file:line, property or design point) | impact | severity.
2. **Detection table**: finding | concrete test that exposes it | expected result if it is right | expected result if it is wrong.
3. **Measured latency budget**, per path (`POST`, `PUT`, `GET`), with the worst case broken down and the number of real requests that one user request generates.
4. **Proposed mitigation** per finding, in one or two lines, without writing the code.
5. **Accepted limitations**, listed separately with the reason why they are not findings.
6. **Suggested remediation order**, with the criterion used to order it.
