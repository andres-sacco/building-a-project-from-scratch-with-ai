# Flight reservations system

Backend of the flight reservations system. **Java 21 + Spring Boot 3.5 + Maven**, with
hexagonal architecture (ports and adapters).

The domain, the use cases, persistence on PostgreSQL, the REST API and the security
layer are implemented. The OpenAPI contract is generated from the code with
springdoc and published at `/v3/api-docs`, with **Swagger UI** at `/swagger-ui.html`
(off by default).

The API requires a **Bearer token** and a reservation is only visible to its owner: see
[Security](#security) and [ADR 0003](docs/adr/0003-authentication-authorization-and-sensitive-data.md).

Who the system talks to and which containers it is made of, in two C4 diagrams:
[`docs/architecture/c4.md`](docs/architecture/c4.md).

## How to run it

It requires JDK 21 (there is an `.sdkmanrc`: `sdk env install && sdk env`) and Docker.

```bash
cp .env.example .env
```

```bash
docker compose up -d
```

```bash
./mvnw spring-boot:run
```

`.env` holds the local credentials and is not versioned; `.env.example` is, with the
variable names and example values. Without `.env` everything works the same: the
`compose.yaml` and the `application.yml` ship with development defaults.

**Both sides read it, and that is worth saying because it is not the usual setup.**
`docker compose` picks up `.env` on its own, to substitute the `${VAR:-default}` in
`compose.yaml`. The application picks it up because `application.yml` imports it:

```yaml
spring:
  config:
    import: optional:file:./.env[.properties]
```

Without that line, `./mvnw spring-boot:run` would start **without** the variables in the file
—the Redis password and the broker password would be empty— and you would have to export them
by hand before starting. It is a step that is silently easy to forget, and the symptom (a component
that does not connect) does not look like the cause.

Three consequences worth keeping in mind:

- **`optional:`** is what makes the absence of the file not an error. In
  any real environment there is no `.env`: the variables are set by the secrets manager.
- **Real environment variables win over the file**, which is the correct
  order. It is also what allows a one-off `MESSAGING_ENABLED=false ./mvnw spring-boot:run`
  without editing `.env`.
- **`.env` also gets into the tests**, because they share the directory. It does not
  affect them —each test explicitly sets what it cares about with `@SpringBootTest(properties=…)`
  and `@DynamicPropertySource`, which take precedence—, but it is the reason why
  those properties are set and not inherited.

`docker compose up -d` starts PostgreSQL, **Redis** (the distributed cache),
**RabbitMQ** (the messaging broker) and the city catalog. The four are
optional to different degrees:

| Service | Without it | How to turn it off |
|---|---|---|
| **PostgreSQL** | It does not start. It is the source of truth and also where the outbox lives | — |
| **RabbitMQ** | It starts and responds the same. Events pile up in `outbox_message` and the relay publishes them when the broker comes back; a down broker **cannot** take the service down | `MESSAGING_ENABLED=false` leaves the publisher that only logs and **does not start the consumer**, so nobody is left retrying the connection either |
| **Redis** | It starts anyway; the cache falls back to the in-process memory one | `CACHE_REDIS_ENABLED=false` |
| **City catalog** | It starts anyway; the in-memory airport master is used | `reservations.airport-catalog.base-url=` |

The RabbitMQ console is at **http://localhost:15672** (user and password
from `.env`, `reservations` / `reservations-local` by default). The broker
ports are published **only on loopback**, for the same reason as the Redis ones: a
broker reachable from the network is a broker where anyone can publish a
`reservation.cancelled` —or subscribe to the notifications queue and read the route
and travel date of every passenger—.

Messaging is documented in [`docs/messaging/topology.md`](docs/messaging/topology.md),
with its decisions in [ADR 0004](docs/adr/0004-asynchronous-messaging-and-broker.md) and
[ADR 0005](docs/adr/0005-messaging-delivery-guarantees-and-remediation.md).
How to operate it is further down, in [Messaging](#messaging).

The application listens on **http://localhost:8080** and Flyway creates the schema on
startup. Actuator goes separately, on **9090**, which is a port the deployment does not
publish externally:

```bash
curl http://localhost:9090/actuator/health
```

To explore the API from the browser you need to turn on the document and the UI
(`API_DOCS_ENABLED=true` and `SWAGGER_UI_ENABLED=true` in `.env`, which already come that way in
`.env.example`). Both are off by default because in production they must not
exist; turned on, **http://localhost:8080/swagger-ui/index.html** opens without
credentials —if it asked for one there would be no way to reach the screen where you load it—.

What the UI *executes* does require one: the *Try it out* button hits `/v1/**` like
any other client, so you have to paste a token in **Authorize** or the response
is 401. *Try it out* points to `localhost:8080`, the host you are viewing the
UI from, not to a fixed environment.

The contract is also versioned in
[`docs/api/openapi.yaml`](docs/api/openapi.yaml) and is regenerated with one command:

```bash
./mvnw test -Dtest=OpenApiDocumentDumpTest -Dopenapi.dump=true
```

## The API

Five operations on `/v1/reservations`, **all with a token**. There is no need to prepare
anything in the database: whoever books is the owner of the token and is registered automatically the first
time they book.

| Method | Path | What it does |
|---|---|---|
| `POST` | `/v1/reservations` | Creates a reservation. Requires `Idempotency-Key` |
| `GET` | `/v1/reservations` | Lists with filters and pagination |
| `GET` | `/v1/reservations/{id}` | Returns a reservation and its `ETag` |
| `PUT` | `/v1/reservations/{id}` | Changes the itinerary. Requires `If-Match` |
| `DELETE` | `/v1/reservations/{id}` | Cancels (logical delete). Requires `If-Match` |

All of them answer **401** without `Authorization: Bearer`, **429** if the quota is exceeded, and
**404** when the reservation belongs to another user —the same as when it does not exist—.

Create a reservation. The buyer does not go in the body: it comes from the token.

```bash
curl -i -X POST http://localhost:8080/v1/reservations -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" -d '{"itinerary":{"price":"1250.50","currency":"USD","segments":[{"originAirportCode":"BUE","destinationAirportCode":"SCL","airline":"AEROLINEAS ARGENTINAS","departureAt":"2027-03-15T22:40:00Z"}]},"passengers":[{"firstName":"Ana","lastName":"Pérez","birthDate":"1990-05-20","documentNumber":"30123456"}]}'
```

The response carries `Location` and `ETag: "0"`. That `ETag` is what you have to send in
`If-Match` to modify or cancel:

```bash
curl -i -X DELETE http://localhost:8080/v1/reservations/1 -H "Authorization: Bearer $TOKEN" -H 'If-Match: "0"'
```

List. The scope is not chosen: they are the reservations of the token owner. The
`userId` parameter can only be used by a client with the backoffice role; for anyone else,
sending another person's email answers **403**.

```bash
curl -G http://localhost:8080/v1/reservations -H "Authorization: Bearer $TOKEN" -d 'status=PENDING' -d 'sort=firstDepartureAt,asc' -d 'page=0' -d 'size=20'
```

The tests, split by what they need:

```bash
./mvnw test
```

```bash
./mvnw verify
```

`test` runs the 484 unit tests: fast and without Docker. `verify` adds the 119
integration tests, which start a PostgreSQL and a RabbitMQ with Testcontainers. Neither of the
two needs Redis, a broker in `compose.yaml` or an identity provider: the
integration tests run with the in-memory cache, with messaging off except for the ones that
test it, and with HMAC tokens signed with the development key. That is also the way
to verify on every build that the application starts without those dependencies.

## Structure

The outside view —the context and the containers— is in
[`docs/architecture/c4.md`](docs/architecture/c4.md). What follows is the inside one:
how the single process is organized.

```
com.twa.reservations
├── domain                      # The center. No Spring, no JPA, no HTTP.
│   ├── model                   #   Reservation (aggregate), Itinerary, Segment,
│   │                           #   Passenger, User, value objects
│   ├── access                  #   Actor and ReservationAccessPolicy: who
│   │                           #   owns what. No Spring Security
│   ├── event                   #   Domain events (sealed interface)
│   └── exception               #   Business errors
├── application                 # Orchestration. Depends only on the domain.
│   ├── port/in                 #   Use cases + commands (what comes in,
│   │                           #   including WHO is asking)
│   ├── port/out                #   Outbound contracts (what it needs)
│   ├── service                 #   Use case implementations
│   ├── query                   #   Search criteria and result page
│   ├── audit                   #   Audit record model
│   ├── outbox                  #   Event outbox model
│   ├── notification            #   Model of the emitted notification
│   └── exception               #   Orchestration errors
└── infrastructure              # Replaceable details.
    ├── adapter/in/rest         #   Controllers, DTOs, mappers and error handling
    ├── adapter/in/scheduling   #   Triggers: outbox relay and purge
    ├── adapter/in/messaging    #   AMQP consumer + envelope parser
    ├── adapter/in/ops          #   Management endpoints for the two dead letters
    ├── adapter/out/persistence #   PostgreSQL: JPA entities, mappers, adapter
    ├── adapter/out/audit       #   Append-only audit log
    ├── adapter/out/airport     #   Airport master (stub) + cache
    ├── adapter/out/messaging   #   AMQP publisher, envelope, payload and DLQ
    ├── adapter/out/outbox      #   Durable outbox in PostgreSQL + metrics
    ├── adapter/out/inbox       #   Deduplication and delivery log
    ├── cache                   #   Cache store: Redis, memory and metrics
    ├── logging                 #   PII masking and sanitizing of external data
    ├── security                #   Filter chain, token → Actor, quota,
    │   └── crypto              #   correlation id, and PII encryption
    └── config                  #   Wiring and properties
```

Two new packages and the line that separates them: `domain.access` decides **who can see
or touch a reservation** —it is a business rule— and `infrastructure.security` decides
**who reaches an endpoint** —it is a transport detail—. The domain and the
application do not import a single Spring Security class, and that is verified by
ArchUnit, not by discipline.

The data model is in `src/main/resources/db/migration`, versioned with Flyway.
Classes use English names (like the rest of the code) and tables and columns
use Spanish names (like the data model): the translation lives in the mappers and in
`ReservationStatusJpa`.

The dependency rule (everything points inward) does not depend on the team's
discipline: it is verified by `HexagonalArchitectureTest` with ArchUnit, so the build
breaks if someone violates it.

## Decisions

**Why hexagonal.** The system has to be consumed by web, mobile and external
partners. With the logic behind inbound ports, the REST API is just one more adapter:
tomorrow you add a messaging consumer or a gRPC client without touching the use cases.

**The API is an adapter, not the system.** The OpenAPI contract is generated from the code
with springdoc: it comes from the mappings, the DTO types, their validation
annotations and the `@Operation` / `@Schema` annotations that describe them. There is no file to
maintain, so it cannot go stale.

The cost of generating it is that **what is documented is only as good as the annotations**: an
endpoint without `@Operation` shows up empty and a status code that the advice returns but
nobody declared shows up nowhere, and none of that breaks the build on its own. That is
why `OpenApiContractTest` compares the document against three things that are not the
annotations: the routes Spring has registered (in both directions), the status
codes that `ReservationControllerTest` exercises against the real controller, and the body of
a real error response, property by property.

The DTOs belong to the adapter and the aggregate is never serialized —they are also what
the generator describes—. Two concrete consequences: ids go out as opaque strings (that they are integers in the database is none of
the client's business) and the representation exposes neither the version nor the idempotency key.

**Who books travels with the reservation.** The system does not expose user registration, so
asking for a `userId` on creation required the row to be loaded outside the
application: any id that did not exist clashed with the foreign key. Creation now
carries the email, first name and last name of whoever books, and the user is resolved by
email: if they booked before, their record is reused, and if not, they are registered.

It is the same criterion the persistence adapter already applied to segments and passengers
—reuse the row by its natural key— and it uses the `UNIQUE` on `app_user.email` that the
data model already had. Booking does **not** update the profile of an existing user:
overwriting their name with the one in the latest request would turn a reservation into a covert
edit, and anyone could rename someone else just by knowing their email.

**The email is the user identifier across the whole API.** The `userId` in the responses
and in the list filter is the email, not the database id. It is the only thing the client
knows: it sends an email when booking, so asking it later for a number it never chose
forces it to keep a mapping that is none of its business. The internal id still exists
—it is the foreign key— but it does not cross the boundary.

On the domain side the reservation references the full `User`, not a scalar, because
both faces are needed: events identify the recipient by `UserId` —so that
an email change does not force re-emitting them, as `DomainEvent` documents— and the API
exposes it by email. Storing only one half would force resolving the other on every read. The
cost is a join to `app_user` per reservation read, which used to be avoided on purpose: that
trade-off flipped when the email started being in every response.

When authentication arrives, the user will come from the token and the `user` field in the body
disappears.

**Idempotency and concurrency, in HTTP vocabulary.** The two mechanisms of the
design already existed in the use cases; the adapter translates them to the protocol instead
of inventing its own:

| Design | HTTP | Where the translation lives |
|---|---|---|
| Command `idempotencyKey` | `Idempotency-Key` header on the `POST` | `ReservationController` |
| Command `expectedVersion` | `ETag` in responses, `If-Match` when writing | `EntityVersion` |

The key goes in a header and not in the body because it describes the execution attempt, not
the resource. Creation answers **201** when it creates and **200** when it recognizes a retry;
to tell them apart without querying again, `CreateReservationUseCase` returns
`CreateReservationResult` (the reservation plus whether it was an actual creation) instead of the reservation alone.
When two requests with the same key run at the same time, the loser receives
`DuplicateReservationException` with its transaction already discarded: the controller retries
**once** —from outside, in a new transaction— and returns the winning reservation.

**Errors: a single format.** Every error goes out as `ProblemDetail` (RFC 7807,
`application/problem+json`), including the ones Spring generates —unsupported method, malformed
JSON, nonexistent route—, with a stable `code` field clients
can program against. The `detail` is text for humans. An unexpected exception is logged
in full on the server side and a 500 without detail goes out: no stack traces and no
internal messages.

**Listing without leaking Spring Data.** The list needed pagination, and `Page`,
`Pageable` and `Specification` are provider types. Passing them through the port would tie the
use cases to Spring Data and would end up serializing its structure to the client. Instead,
the application defines `ReservationSearchCriteria` and `ResultPage<T>`, and the
adapter translates them. On the JPA side, the page is resolved in two queries: first
the ids (one row per reservation, real `LIMIT` in the database) and then the aggregates of that
page with `@EntityGraph`. Doing it in a single one would force Hibernate to fetch everything and
paginate in memory, which is exactly what you do not want in a list.

**Airport master: open decision.** It can be our own table or an external
provider. Precisely because of that the use cases depend on `AirportCatalogPort`, not on an
implementation. With `base-url` configured, the catalog API is queried; without it, a
fixed in-memory set remains. In both cases it is decorated with `CachingAirportCatalog`: one
city is queried for each end of each segment, on every `POST` and every `PUT`, and the data
changes very little.

**Catalog resilience: timeouts and retries.** It is the only network dependency in the
request path, so the chain is built in layers and each one does a single thing
([ADR 0009](docs/adr/0009-integration-with-the-external-catalog.md)):

```
CachingAirportCatalog        ← most lookups end here
  └─ CatalogAirportCatalog
      └─ RetryingCityCatalogClient   ← retries only transient failures, with backoff and jitter
          └─ RestCityCatalogClient   ← classifies the HTTP response
              └─ RestClient          ← connect 500 ms, read 2 s
```

The timeouts belong to this provider and are not global: without a read timeout, a call against a
service that accepts the connection and does not answer hangs the reservation request until the
operating system cuts it, and with a pool of 20 connections a few of those turn the
catalog degradation into an outage of ours. Only transient failures are retried (5xx, 429,
timeout, connection error): a 4xx that is not 404 gives the same result no matter how often you insist.

Retrying is possible because `GET /city/{code}` is an idempotent read. The system's writes
are still not retried: creation is retryable only thanks to the `Idempotency-Key` —and
that retry is decided by the controller— and the `PUT` depends on a version that a blind
retry would overwrite.

**Cache: metadata and scalars, never representations.** Three points, coming from a
bottleneck analysis on this code
([ADR 0011](docs/adr/0011-cache-scope.md)):

| What is cached | Key | TTL | Invalidation |
|---|---|---|---|
| Whether the city exists in the catalog | `catalog:city:{CODE}` | 30 m · 5 m for negatives | TTL only, with `stale-while-error` |
| The list `count` for a filter combination | `rsv:count:{hash}` | 45 s | TTL only |
| The version of a reservation, to answer `304` | `rsv:ver:{id}` | 60 s | Post-commit `DEL` on `PUT` and `DELETE` |

What is **not** cached is as important as what is: the response bodies
carry the `documentNumber` and `birthDate` of natural persons, and a shared cache does not
tell whose each representation is. That is why the five operations also answer
`Cache-Control: no-store, private` —and with authentication it is even more necessary:
an authenticated response stored by a shared proxy can be served to the next
request, which carries another token—.

Two details that are the heart of the design:

- **A down cache cannot take the service down.** No `CacheStore` operation
  propagates an error: a failed read is indistinguishable from a miss, and everything degrades to
  going to the source. For the same reason `management.health.redis` is off: the cache is optional
  by design and must not take the instance out of rotation.
- **A cached read cannot cause an avoidable `409`.** If the cached version
  went stale, a client would receive `304`, would keep its previous representation and
  its next `If-Match` would clash with optimistic locking. Three rules close it: the
  write **deletes** the key instead of updating it, the short TTL bounds a lost
  invalidation, and the write path never reads from the cache.

**Persistence.** Flyway governs the schema and Hibernate runs with
`ddl-auto: validate`, so the application does not start if the mapping and the tables
drift apart. JPA entities do not leave `adapter.out.persistence`: the domain never
imports `jakarta.persistence` —an ArchUnit test verifies it— and the mappers are the
only point where the two models know each other.

Segments and passengers are shared between reservations, so before inserting, the existing
row is reused by its natural key (`(origin, destination, airline, flight_date)` and
`document_number`). The itinerary, on the other hand, is always created: the data model does not define a
natural key for it because the same combination of segments can be sold at a different price.

**Asynchronous notifications.** The operations do not call the notification system:
they record a domain event that is queued in the `outbox_message` table
(`EventOutboxPort`) **within the same transaction as the reservation**. A separate relay
(`OutboxDispatchScheduler` → `DispatchPendingNotificationsUseCase` →
`EventPublisherPort`) later publishes it to a RabbitMQ *topic exchange*. If the broker
or the consumer are down, reservations keep working: messages pile up
in the table and are retried with backoff.

The shared transaction works both ways, and the second is the harder one to
see: it not only avoids losing the notification of something that was saved, it also avoids **emitting
a notification of something that did not happen** —two concurrent confirmations in which
one loses the optimistic conflict used to leave two events—.

Delivery is *at-least-once*: the consumer deduplicates by `messageId`, which is the PK of
the outbox row and does not change across retries or replays. Everything else
—classified retries, the two dead letters, ordering— is in
[Messaging](#messaging).

**Concurrency.** These are real concerns from day one, so the skeleton already
accounts for them:

| Concern | How it is solved |
|---|---|
| Two users modifying the same reservation | Optimistic locking: `If-Match` → `expectedVersion` in the commands, `@Version` on the entity → `ConcurrentUpdateException` → 409 |
| Duplicate reservations from retries | `Idempotency-Key` → `idempotency_key` with `UNIQUE`: the prior lookup covers the sequential retry and the constraint closes the race |
| Two simultaneous creations with the same key | The loser receives `DuplicateReservationException` and the controller retries once, in a new transaction |
| Two simultaneous reservations of the same new user | `INSERT ... ON CONFLICT DO NOTHING` on `app_user`, the same as with segments and passengers |
| Paginating a list with collections | Two queries (paginated ids + aggregates of that page) and a tie-breaker by id, so page 2 does not repeat rows from page 1 |
| Two simultaneous reservations of the same flight | `INSERT ... ON CONFLICT DO NOTHING` when resolving segments and passengers, so the transaction does not break |
| State shared between threads | The aggregate is immutable: each operation returns a new instance |
| Latency and load on the airport master | Cache with TTL in front of the port, shared in Redis |
| A slow external provider hanging requests and exhausting the pool | The catalog's own timeouts (500 ms / 2 s) |
| A catalog hiccup rejecting valid reservations | Retries with exponential backoff and jitter, only for transient failures |
| Stampede against the source on every deploy or scale-out | Cache shared between instances, which survives restarts |
| Periodic refreshes of the same resource | `If-None-Match` → `304`, resolved against the cache without touching the database |
| Slow notifications competing with requests | Dispatch outside the user's thread, with its own pool |
| Several instances dispatching the same message | `SELECT ... FOR UPDATE SKIP LOCKED` with a status change in the same statement: each instance takes a disjoint subset, without a distributed lock |
| A process that dies with the message claimed | The claim has a *lease* (`claim-lease: 2m`): when it expires, the message becomes eligible again |
| The same message delivered twice to the consumer | `INSERT ... ON CONFLICT DO NOTHING` on `processed_message`: the database makes the decision and not a prior `SELECT`, which would have a race |
| A down destination burning the retries in seconds | `next_attempt_at` with exponential backoff and full jitter, plus a time ceiling (`retry-ceiling: 6h`) on top of the attempt cap |
| A poison message stalling the queue | It is classified: permanent failures go to the dead letter on the first attempt and do not block the healthy ones behind |
| A cancellation notified before its creation | The relay blocks per reservation: if a message of a reservation fails, the following ones of *that* reservation wait for the next batch, without spending an attempt |
| A slow catalog exhausting the connection pool | Validation happens **outside** the transaction, verified by ArchUnit |
| Many concurrent I/O requests | Virtual threads (`spring.threads.virtual.enabled`) |
| Deploys without cutting in-flight requests | Graceful shutdown |

**Injected clock.** The use cases do not call `Instant.now()`: they receive a `Clock`. That way
the time rules ("you cannot book a flight that already departed") can be verified.

## Messaging

The four business facts —`reservation.created`, `.confirmed`, `.modified`,
`.cancelled`— go out to a RabbitMQ *topic exchange*. The full design is in
[`docs/messaging/topology.md`](docs/messaging/topology.md); here is what you need
to operate it.

### The path of a fact

```
use case ─────┐
              │  same transaction
reservation ◄─┴──► outbox_message (PENDING)
                          │
                          │  relay every 5s, FOR UPDATE SKIP LOCKED
                          ▼
              exchange reservations.events          ── DISPATCHED only with the
                          │  routing key = type        broker ack (publisher confirm)
                          ▼
       notifications.reservation-events (quorum)
                          │
          ┌───────────────┼────────────────┐
          ▼               ▼                ▼
        effect     ...retry (TTL 30s)   ...dlq
      (notification)      │            (consumer
                          └──► requeue   dead letter)
```

Two things you cannot see in the drawing and that hold everything together: the outbox
`INSERT` goes in the use case transaction —if the reservation is not saved, the event
is not either, and vice versa—, and the `messageId` is the PK of that row, so it is the same on every
retry and every replay. That is what the consumer deduplicates with.

### The two dead letters

They are not the same thing, and that is why there are two, with two tools and two metrics:

| | What it means | Where it is | How to look at it | How to reprocess it |
|---|---|---|---|---|
| **Producer** | We could not **publish** (broker down, queue full, broken payload) | `outbox_message` with `status = 'FAILED'` | `GET :9090/actuator/outbox` | `POST :9090/actuator/outbox` |
| **Consumer** | They could not **process** (invalid schema, unknown type, expired fact, repeated channel failure) | Queue `notifications.reservation-events.dlq` | `GET :9090/actuator/messaging-dlq` | `POST :9090/actuator/messaging-dlq` |

The producer's one lives in the database and not in the broker on purpose: if what is down is
the broker, a dead letter *inside* the broker is unreachable exactly when it is needed.

The management endpoints **also require a token** —the same `$TOKEN` from
[The API](#the-api)—. It is belt and suspenders on the port the deployment does not
publish: the day someone exposes it by mistake, an endpoint that requeues messages is not
left open. The `health` probes are the exception.

**Inspect and drain the producer's dead letter:**

```bash
curl -s http://localhost:9090/actuator/outbox -H "Authorization: Bearer $TOKEN" | jq
```

It returns `pending`, `lagSeconds`, `dead` and the list of dead messages with their
type, their reservation, their attempts and their last error. **It does not return the payload**: it carries the route
and travel date tied to a user, and this is looked at from a console. For the
content you have to query the table.

Requeue one, and dispatch it right away without waiting for the next relay tick:

```bash
curl -s -X POST http://localhost:9090/actuator/outbox -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"messageId":"0f7a6f2e-6b77-4a3a-9a5f-3c4a6b2f10d1","dispatch":true}' | jq
```

Requeue everything that is dead, after fixing the cause:

```bash
curl -s -X POST http://localhost:9090/actuator/outbox -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"dispatch":true}' | jq
```

**Inspect and drain the consumer DLQ:**

```bash
curl -s http://localhost:9090/actuator/messaging-dlq -H "Authorization: Bearer $TOKEN" | jq
```

The `peek` **does not consume**: it takes the messages out and returns them to the queue in the same
operation, so looking at the dead letter cannot empty it. A `depth` of `-1` means
«unknown» —there is no broker— and not «empty»: the difference matters on a dashboard with
an alert on `> 0`.

```bash
curl -s -X POST http://localhost:9090/actuator/messaging-dlq -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"max":100}' | jq
```

The replay **moves** the messages to the main queue, it does not copy them, and it keeps the
`messageId`: whatever had already been applied is deduplicated on the other side and does not produce a
second notice to the user. That is what makes reprocessing safe instead of a
gamble.

To see the body of a dead message, use the broker console
(**http://localhost:15672** → *Queues* → `notifications.reservation-events.dlq` →
*Get messages*). The content of the DLQ is treated as production data.

### What to watch on a dashboard

| Metric | What it says | When it alerts |
|---|---|---|
| `reservations.outbox.lag` (seconds) | **The number that matters:** how long a notification takes since the fact happened | Sustained above one minute |
| `reservations.outbox.pending` | How many are waiting | Sustained growth: the broker does not accept or the relay does not run |
| `reservations.outbox.dead` | **Producer** dead letter | **> 0** |
| `reservations.messaging.dlq.depth` | **Consumer** dead letter | **> 0** |
| `reservations.outbox.failed{failure}` | Rate and **nature** of the failure: a spike of `permanent` is a payload problem, one of `transient` is the broker's | They are solved in different places |
| `reservations.messaging.out-of-order` | Facts that arrived out of order and were applied anyway | Informational: goes up with every retry |
| `reservations.outbox.dispatched.retained` | Dispatched and not purged | Grows without a ceiling: the daily purge does not run |

None of these existed before, and that is what made the problem **invisible**: the
system looked equally healthy with the queue empty and with the queue stuck.

### What does not travel in a message

No email, no name, no passenger document, no payment data. The recipient is
identified by internal `userId` and the notification system resolves the contact, which
is its own data: an email change does not force re-emitting anything. `DomainEventPayloadMapperTest`
verifies it with an *allowlist* of fields, not with a denylist, so a
new field breaks the test and forces deciding whether it is personal data.

What **does** travel is the route and travel date, because without them the consumer cannot
write the message. Tied to a `userId` that is personal data, so the broker is a
processing system and not a pipe: TLS in transit, a credential per service,
message bodies out of the logs (INFO records `type`, `subject` and `messageId`; the
payload goes to DEBUG) and bounded retention.

### Trying it by hand

With everything up, create a reservation and watch the fact go around the circuit:

```bash
curl -s http://localhost:9090/actuator/metrics/reservations.outbox.lag -H "Authorization: Bearer $TOKEN" | jq
```

**Double processing** (the same message twice must not duplicate effects). Create
a reservation, wait for the dispatch, and set the outbox row back to pending so
the relay publishes it again — which is exactly what happens when the broker
ack is lost:

```bash
docker exec -it reservations-postgres psql -U reservations -d reservations -c "UPDATE outbox_message SET status = 'PENDING', next_attempt_at = now() WHERE type = 'reservation.created';"
```

```bash
docker exec -it reservations-postgres psql -U reservations -d reservations -c "SELECT reservation_id, count(*) FROM notification_delivery GROUP BY reservation_id;"
```

The count must stay at **1** per reservation: the `messageId` did not change with the resend
and the consumer recognized it.

**Consumer outage** (it must not affect the API). Stop the consumer and leave the
broker up:

```bash
MESSAGING_CONSUMER_ENABLED=false ./mvnw spring-boot:run
```

Creations keep responding with the same latency, the relay keeps marking
`DISPATCHED` —its job ends with the broker ack, not with the consumer's
processing— and the messages pile up in the queue:

```bash
curl -s -u reservations:reservations-local http://localhost:15672/api/queues/%2F/notifications.reservation-events | jq '.messages'
```

When you start it again with the consumer on, the queue drains by itself.

**Broker outage** (it must not take the service down):

```bash
docker compose stop rabbitmq
```

The API responds the same, the events pile up in `outbox_message` and the `lag` grows.
With `docker compose start rabbitmq` the relay publishes them on the next tick.

## Security

It came out of a [STRIDE audit](docs/security/threat-model.md) on this code and is
documented in [ADR 0003](docs/adr/0003-authentication-authorization-and-sensitive-data.md).
What you need to know to work in the repository:

**Authentication.** OAuth2 resource server: the application verifies signatures, it does not issue
credentials. In any real environment you configure `JWT_JWK_SET_URI` (necessarily
HTTPS) plus issuer and audience; locally, HMAC tokens signed with a placeholder
key are accepted, and the application warns about it with a banner on every startup. **There is no
combination of properties that produces an API that does not validate tokens**: if the
configuration is missing, the context does not start.

**Authorization.** The important line of the design:

| Where | What it decides |
|---|---|
| `infrastructure.security.SecurityConfiguration` | Who reaches an endpoint. `denyAll()` by default: a new endpoint is born closed |
| `domain.access.ReservationAccessPolicy` | Who sees or touches **a specific reservation**. It is a business rule and it is tested without starting a context |

Commands carry the requester (`CreateReservationCommand(actor, …)`), so the
decision belongs to the use case and not to the controller: the day a messaging
consumer or a gRPC client comes in, authorization is already there. A `@PreAuthorize` on an application
service breaks the build (`HexagonalArchitectureTest`).

**Someone else's reservation answers 404, not 403.** Telling them apart would turn the pair of codes
into a census: by walking through the ids you would learn how many reservations there are and which ones are taken.
The 403 is kept for the only case where the rejection reveals nothing: asking for the list of
another user.

**Sensitive data.** The passenger document is encrypted with AES-256-GCM in the column
—a `pg_dump` stops being a PII dump—, the email never goes out in plain text in a log, and the
creation response reflects what the client sent instead of what is stored. This last point
cost the global deduplication of passengers by document: it was a storage
optimization that turned creation into an oracle of other people's data.

**Traceability.** The `audit_log` table, append-only guaranteed by a PostgreSQL
trigger. Writes and attempts to access someone else's reservation are recorded
—the latter in their own transaction, because the rejection ends in an exception and with
normal propagation the evidence would go away with the rollback—. Successful reads are not
audited: it would be one row per `GET`.

**Surface.** The OpenAPI document and Swagger UI are off by default: in
production they do not exist. When turned on they are served without a token —requiring it would leave the UI unusable
without protecting anything, because a browser navigation does not carry an
`Authorization` header—; what the UI *executes* does require it. Actuator goes on its own
management port that the deployment does not publish.

**Secrets.** None in the repository. The values in `application.yml` and in
`.env.example` are for development, are marked as such and the application warns when
it is using them. `.env` is in `.gitignore`.

## Out of scope

Each point already has its place prepared:

| Pending | Where it goes | What has to be done |
|---|---|---|
| Server-side price | `application/port/out` | **The critical threat that remains open.** The client still sets the price of its reservation in the creation body: a `POST` with `"price":"0.01"` creates a valid reservation for one cent. Closing it needs a `PricingPort` against a provider that does not exist yet —the price is quoted on the server side and the client sends the quote reference, with a short expiration—. It is the next step, and it blocks the payments integration |
| Message JSON schema | `docs/messaging/schemas/` | The payload contract is pinned by `DomainEventPayloadMapperTest`, which breaks the build if a field disappears. It still has to be published as `<type>.v<n>.schema.json` so the external consumer can validate on the other side without reading our code |
| Ordering between different reservations | `application/service` | The relay keeps the order **within** a reservation; between different reservations there is no guarantee and none is needed. If one were ever needed, it is partitioning by `subject` and not a global lock |
| Users resource | `application` + `adapter/in/rest` | User registration happens as a side effect of booking, which is enough for the API to be usable but is not a lifecycle: there is no way to read, correct or delete a user. When it is needed, it goes as its own resource (`/v1/users`) with its use cases |
| Email change | `application` | Today the email identifies the user in the API, so changing it means changing the identifier the client sees. With a users resource we will have to decide whether the API `userId` becomes its own stable identifier, and the email becomes just another attribute |
| Confirming a reservation | `adapter/in/rest` | `ConfirmReservationUseCase` exists and is tested, but it is not exposed: it does not fit cleanly in the contract without a verb in the URL or a status `PATCH`, and the transition will hang off the payment result. The shape has to be decided before publishing it |
| Contract: the 500 | `ReservationController` | The `@ApiResponse` annotations declare 200/201/304/400/401/403/404/409/429, which are the responses of the design. The application can answer 500 on an unexpected error (`ProblemDetail` body, `INTERNAL_ERROR` code) and that is not declared yet |
| List indexes | `db/migration` | `reservation(created_at DESC, id DESC)` —the default order— and `segment(flight_date)` are missing. The `count` cache hides part of the cost, but with a growing `OFFSET` the list degrades anyway: each page is a different query |
| Request time budget | `BudgetedCityCatalogFanout` | **Closed.** The itinerary has its own ceiling of 1.6 s and the cities are resolved in parallel on virtual threads, so eleven cities cost the slowest one and not the sum. What remains open is the last stretch: the `POST` closes at 4.1 s against a 4 s target and the `PUT` at 7.1 s against 4.5 s (see `docs/resilience/implementation.md` §5) |
| Catalog circuit breaker | `CircuitBreakingCityCatalogClient` | **Closed**, together with the bulkhead of 50 in-flight calls, which is the missing outbound call quota of our own. A nonexistent IATA code no longer amplifies: the `404` does not open the circuit but is not retried either, and the bulkhead bounds what an attacker can turn into load against the provider |
| PII retention and erasure | `db/migration` + `application` | Cancellation is a logical delete: document and date of birth stay indefinitely. Purging or anonymization once the legal term expires is missing, and so is the erasure use case, which comes in together with the users resource |
| Supply chain | `pom.xml` + CI | There is no dependency analysis or SBOM. What goes there is `dependency-check` (or equivalent) with a threshold that breaks the pipeline, an SBOM per release and secret scanning, which are three pipeline things and not things of this code |
| Edge TLS and rate limiting | Deployment | The application emits HSTS and has a per-process quota, but TLS is terminated by the ingress and real rate limiting goes in the gateway: with N instances, the effective quota here is N times the configured one |
| PCI-DSS scope | When payments come in | There is no payment data yet, and that is why this is the moment to decide: the PAN cannot touch this service. Hosted checkout or the provider's embedded fields, and here only the token and the last four digits |

## Tests

603 tests. The unit tests (`mvn test`) do not need infrastructure; the integration tests
(`mvn verify`) start PostgreSQL and RabbitMQ with Testcontainers. Four are off
by default: they are the ones that hit the real catalog (`-Dcatalog.live=true`), and one more
—the one that regenerates `docs/api/openapi.yaml`— runs only with `-Dopenapi.dump=true`, because
a test that writes into the repository cannot run on every build.

**Unit (484)**

- **Domain** — rules of the aggregate and the value objects, with a fixed time.
- **Application** — use cases with mocked ports: what is persisted, what is
  notified and, above all, what is **not** done when a validation fails.
- **API** — `ReservationControllerTest` is the web layer slice with the ports
  mocked: status codes, `Location`, `ETag`, the command each use
  case receives, and the error body of each of the translations (400/404/409), including the
  framework's own errors.
- **Contract** — `OpenApiContractTest` verifies that the **generated** document really
  describes this API: operations against registered routes in both directions, status
  codes against the ones the adapter actually returns, the error schema against the
  body of a real error, and the list query parameters one by one.
- **Mappers** — the translation between domain and JPA, and between DTOs and commands, in both
  directions.
- **Adapters** — the catalog chain (what is retried and what is not, that the wait
  grows and carries jitter, that a 401 is never retried) and the messaging edge:
  `InboundEnvelopeParserTest` verifies that the reader is **tolerant** —it ignores fields it
  does not know, it does not fail on a missing optional one— and that the five fields without which nothing
  can be done are a permanent failure and not something to retry.
- **Messaging** — `OutboxDispatcherServiceTest` pins the three relay rules: that the
  `messageId` and the `sequence` cross the port (without them the consumer cannot deduplicate
  anything), that a transient failure is told apart from a permanent one, and that a failure of a
  reservation postpones the following ones **of that reservation** without spending an attempt on them.
  `ProcessReservationEventServiceTest` tests the central property with in-memory doubles
  and by counting effects —not by verifying invocations—: the same message five times leaves a
  single effect, two different messages leave two, an out-of-order event **is applied** instead
  of being discarded, and the dedupe runs before validation, so a duplicate cannot
  end up in the DLQ after having been applied.
- **Payload contract** — `DomainEventPayloadMapperTest` is the equivalent of
  `OpenApiContractTest` for the messages: the fields of the four types, the amount as a
  string (a consumer that parses to `double` would lose precision), the ids as strings, and
  an *allowlist* of keys that breaks the build on a new field, which is the moment to
  ask whether it is personal data.
- **Cache** — each decorator against an in-memory store with a controlled clock: that a hit
  does not go to the source, that the TTL expires, that invalidation deletes the key, that a
  write does not allow serving stale data, that what is stored is a scalar and not a
  representation, and that with the store down everything keeps working against the source.
- **Authorization (domain)** — `ReservationAccessPolicyTest` tests «a reservation
  belongs to a single user» with five objects and no framework: the owner
  reaches it, another owner does not, backoffice does but without being the owner, and the list scope
  is imposed on whoever cannot choose it. That this test does not need a context is the
  point of having the policy in the domain.
- **Edge security** — `ReservationSecurityTest` tests what has to **fail**:
  the five operations without a token, the 401 with the same `problem+json` as the rest of the
  API, the detail that does not explain why it failed, the 404 —and not 403— on someone else's
  reservation, the 403 when asking for someone else's list, and the security headers.
  `ReservationQuotaTest` verifies that the quota cuts in **before** the use case.
- **Token → domain** — `JwtActorConverterTest`: which claim means what, that an
  incomplete token is rejected instead of producing a half-built actor, that an unknown role
  grants nothing and that the error never reflects the claim value.
  `JwtDecoderFactoryTest` verifies the startup invariant: no combination of
  properties produces an application that does not validate tokens.
- **Sensitive data** — `PiiCipherTest` (round trip, that the ciphertext is not
  deterministic, that tampering fails instead of returning believable garbage, that a
  row from before encryption can still be read), `LogSanitizerTest` (log forging with line
  breaks) and `PiiMaskerTest`.
- **Architecture** — ArchUnit on the dependency rules between layers, including the one
  that the domain does not import `jakarta.persistence`, the one that inbound adapters
  talk to the ports and not to the services, the one that neither the domain nor the application
  import Spring Security, and the one that `domain.access` does not depend on anything outside the
  domain. The new ones in this step: that neither the domain nor the application import
  `org.springframework.amqp` or `com.rabbitmq` —the broker is a deployment detail—,
  that domain events are not polluted with the message envelope, and that
  **no class with a transactional method can reach the airport catalog**,
  which is the rule that turns «remember to validate outside the transaction» into something that
  fails in the build.

**Integration (119)**

- `ReservationPersistenceAdapterIT` — the adapter against PostgreSQL: reuse of
  segments and passengers, segment order, idempotency `UNIQUE`, user foreign
  key, optimistic locking, dates in UTC, and two concurrent tests (four threads
  modifying the same reservation; four booking the same flight at once).
- `ReservationsApplicationIT` — starts the full context, validates that the mapping matches
  the Flyway schema and runs the flow create → read → confirm → modify →
  cancel, plus idempotency, user registration and reuse, and the outbox
  dispatch.
- `CacheIT` — the cache plugged in and **without Redis**: that the application starts with the
  in-memory fallback, that the metrics go out through Actuator tagged by cache, that
  a conditional read answers `304` with no body, that after a `PUT` the old `ETag`
  stops giving `304` —and the next `If-Match` does not get an avoidable `409`—, and that
  not a single piece of passenger data is left in the cache.
- `ReservationSecurityIT` — authorization end to end, with really signed tokens
  and real data in the database: that someone else's reservation answers 404 in the three
  operations and nothing is written, that enumerating identifiers does not return a single
  piece of passenger data, that the list without a filter brings only your own with two users
  loaded, that a leaked idempotency key creates the attacker's reservation instead
  of returning the owner's, that sending someone else's document neither reveals their data nor
  overwrites it, that the document is encrypted in the column, that an expired token or one
  signed with another key is 401, and that the audit records the rejected attempt
  —even if the response is 404— and refuses to be modified.
- `JdbcEventOutboxIT` — the durable outbox against real PostgreSQL, grouped by audit
  finding: that a rollback takes the event with it (a fact that did not happen is not
  notified), that a second `pollPending` returns empty because the first one **claimed**, that
  four concurrent dispatchers deliver each message exactly once, that a
  claim with an expired lease becomes eligible again, that a message that just failed does **not**
  come back in the next run, that the wait grows and has a ceiling, that fifty
  messages against a down destination stay pending instead of dying in twenty seconds,
  that a permanent failure dies on the first attempt, and that the replay requeues with the
  attempts at zero.
- `OutboxOpsIT` — the operations tools **without a broker**, which is the design
  constraint: that the application starts with the publisher that only logs, that the three
  operational questions are answered through Actuator, that a `depth` of `-1` says «unknown»
  and not «empty», that the endpoint lists the dead letter and requeues it, and that a process
  that dies between the commit and the send does not lose the notification —neither before nor after
  having claimed it—.
- `MessagingFlowIT` — the full circuit against real RabbitMQ: creation → outbox → exchange
  → queue → consumer → effect; the same message republished leaving a single effect; an
  unknown type that ends in the DLQ and can be looked at without emptying it; the replay of an
  already applied message that does not produce a second notice; two out-of-order events that are
  both applied; and a message with no bound queue that **fails** instead of being silently
  discarded.
- `ConsumerResilienceIT` — what happens when the consumer cannot process: that a
  message exhausts its rounds and ends in the DLQ, that a permanent failure does not spend
  retries, that a poison message does not stall the healthy ones behind it, and —what matters
  most— that with the consumer **entirely down** the API keeps responding with the same
  latency and the relay keeps dispatching, because its job ends with the broker ack and
  not with the consumer's processing.
- `CatalogOutsideTransactionIT` — twenty-four concurrent creations against a catalog that
  takes 1.5 s per lookup, measuring in parallel a `GET` that does not touch the catalog. Before,
  that `GET` failed with the pool timeout: the twenty connections were held by
  transactions waiting on HTTP. It is the finding with the greatest cross-cutting impact and the only one that
  does not touch messaging.
- `ReservationApiIT` — the same flow but **over HTTP** against the real database: the `ETag` of
  one response used in the `If-Match` of the next, the retry that returns 200 without
  duplicating rows, the old `ETag` that gives 409 without writing, the list with its filters, its
  order and its pagination resolved in SQL, user registration as part of the reservation —with
  the database starting empty—, the list filter by email, and the OpenAPI document
  generated by the full context, with Swagger UI responding.
