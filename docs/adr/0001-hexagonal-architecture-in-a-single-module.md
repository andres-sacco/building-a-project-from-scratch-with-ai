# 0001 — Hexagonal architecture in a single module, with package separation

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [02 — Comparison: Layers vs. Hexagonal](../prompts/02-layers-vs-hexagonal-comparison.md)
- **Implemented in:** [03 — Project skeleton](../prompts/03-hexagonal-project-skeleton.md)
- **Guarded by:** `HexagonalArchitectureTest` (ArchUnit, in surefire)

> Written retroactively on 2026-09-25. The number reflects the order in which the
> decision was made, not the order in which the document was written.

## Context

The system was going to be consumed by several frontends —web, mobile and
potentially partners through the API—, so the business logic had to live in one
place and not at the HTTP edge. Two pieces of the flow are not under our control:
the airport catalog, which validates origin and destination before a reservation
is created or modified, and the external notification system, **on which we
explicitly did not want a synchronous dependency**, so that its outage would not
take the availability of reservations down with it.

At the time of the decision there were three open questions that the architecture
had to absorb without a rewrite: whether the airport master data would be our own
or come from an external provider, how notifications would be sent, and which
persistence engine would be used. None was settled, and all three were edge
decisions.

The constraints were a limited budget and Java. The comparison criteria, fixed in
advance: testability, coupling, maintenance cost and learning curve.

## Decision

**Hexagonal architecture, in a single Maven module, with the separation done by
packages.**

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in, port/out, service, query, …
└── infrastructure  # adapter/in/*, adapter/out/*, cache, config, logging, security
```

Three rules, and all three are verifiable:

1. **Dependencies point inward.** `infrastructure` knows `application`,
   `application` knows `domain`, and nothing goes the other way.
2. **The domain imports no framework.** No Spring, no `jakarta.persistence`,
   no HTTP types, no logger.
3. **Everything that crosses the edge goes through a port**, and ports are
   interfaces declared by `application`, not by the adapter.

The rule is not a verbal agreement: `HexagonalArchitectureTest` currently has
eighteen ArchUnit rules that enforce it; it runs in `./mvnw test` and breaks the
build. That test is what keeps the decision alive after we wrote it down; without
it, the separation lasts until the first rush.

**One module, not five.** Physical separation into Maven modules would give the
same guarantee ArchUnit gives, in exchange for five `pom.xml` files, a longer build
cycle and an `mvn install` to try a one-line change. The test buys the guarantee;
modules are only justified the day two different teams publish artifacts with
different lifecycles.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Layered architecture (n-tier)** | It is cheaper to learn and faster to start, but the business layer sits below the persistence layer: the service imports the concrete repository and the model ends up shaped like the tables. With three edges still undecided (catalog, notifications, database engine), each of those changes would have been a rewrite of the core | A system with no relevant external dependencies, or a short-lived one where the cost of rewriting it is lower than the cost of the indirection |
| **Hexagonal with separate Maven modules** | The guarantee it buys —that `domain` *cannot* compile against Spring— is already given by a test that runs in 13 s. The cost is multiplying the build and the time of every change | Two teams publishing artifacts with independent release cycles, or the need to publish the domain as a library |
| **Microservices from day one** | Limited budget and a single domain with a single aggregate. They would be network boundaries over borders we did not yet know the location of | An edge of the hexagon starting to have its own pace of change and its own load; the ports already mark where to cut |
| **`@Cacheable`, `@PreAuthorize`, `@Retryable` on the application services** | Each annotation brings the framework into the core and ties the logic to the HTTP path. It was already discarded by the decision above; it was discarded again, specifically, three times (cache, security, resilience) | Nothing foreseeable: it is the rule ArchUnit guards |

## Consequences

### Pros

- **Changing an edge costs an adapter, not a rewrite.** It has been measured: when
  the in-memory outbox was replaced with PostgreSQL + RabbitMQ
  ([0004](0004-asynchronous-messaging-and-broker.md)), the use cases, the domain
  events and `OutboxDispatcherService` were not touched.
- **The business logic is tested without starting Spring.** `ReservationTest`,
  `ItineraryTest`, `ReservationAccessPolicyTest` and the rest of the domain run with
  plain objects; the full unit suite is ~650 tests in ~13 s **without Docker
  and without network**, which is what gives the pipeline a genuinely short cycle.
- **Authorization applies to any inbound adapter.** Since the rule lives in
  `domain.access` and the requester travels in the command, the messaging consumer
  and the scheduled tasks inherit it; with `@PreAuthorize` only REST would
  have it.
- **Every optional dependency can have a double.** The catalog falls back to
  `StaticAirportCatalog`, the broker to `LoggingEventPublisher`, Redis to
  `InMemoryCacheStore`: the application starts and the suite runs with none of the
  three up, because all three are interchangeable adapters behind the same
  port.

### Cons, and accepted

- **Three representations of the same data and two hand-written mappings.** A
  reservation is `Reservation` (domain), `ReservationJpaEntity` (persistence) and
  `ReservationResponse` (API), with `ReservationMapper` and `ReservationRestMapper` in
  between. Adding a field touches five files, and there are two tests
  (`PersistenceMapperTest`, `ReservationRestMapperTest`) that exist only to
  protect that translation.
- **The learning curve is real and the team pays for it.** Someone coming from
  Spring's MVC pattern asks why the controller does not call the repository.
  It is mitigated with the `package-info.java` of each package, which documents
  what goes in and what does not, but it is still onboarding time.
- **ArchUnit holds back deliveries.** Eighteen rules break the build for reasons
  that sometimes look formal —a class in the wrong package—. It is the price of
  keeping the architecture from eroding, and it is accepted: the day a rule is
  switched off to get a build through, the decision in this ADR stops existing
  even if the document is still here.
- **One module means the rule is only the test.** Nothing physically prevents a
  Spring `import` in `domain`: a test prevents it, and someone could mark it
  `@Disabled`.
