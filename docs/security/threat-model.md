# Threat model (STRIDE)

> Output of step [11 — Security audit (STRIDE)](../prompts/11-stride-security-audit.md).
> Input of step [12 — Security remediation](../prompts/12-security-remediation.md).

Analysis done on the code of this repository, not on the problem statement: each threat
cites the file, the constraint or the property that enables it, and several can be verified
with a `curl` against a local instance.

---

## 1. What is protected and where the boundaries are

**Assets, by descending business value:**

| Asset | Where it lives | Why it matters |
|---|---|---|
| Passenger data (`document_number`, `birth_date`, name) | `passenger`, and in the body of the 5 responses | Regulated PII (GDPR / Argentine Law 25.326). A leak is reportable and can be fined |
| Reservations and their status | `reservation` | It is the product. An improper cancellation is a passenger who does not fly |
| Itinerary price | `itinerary.price` | It is the billing. Today the client sets it (see T-04) |
| Buyer identity | `app_user.email` | It is the identifier of the whole API and the recipient of the notifications |
| Payment data | Does not exist yet | When it comes in, it drags PCI-DSS scope into the service (see T-24) |

**Trust boundaries** (none has access control today):

```
[ web / mobile / partners ]  ──HTTP 8080, no TLS or auth────►  ┌───────────────┐
[ anyone on the network   ]  ──/swagger-ui.html, /actuator──► │  reservations │
                                                              └───┬───┬───┬───┘
        PostgreSQL (user/password in application.yml) ◄───────────┘   │   │
        Redis 6379 (no password, no TLS, shared cache) ◄──────────────┘   │
        api-catalog over http:// with X-API-Key in header ◄───────────────┘
```

The critical boundary is the first one: **it does not exist**. `ReservationController` receives anonymous
requests and there is no `spring-boot-starter-security` in the `pom.xml`, so everything that
follows is evaluated assuming an unauthenticated attacker with network access to port 8080.

---

## 2. Prioritized threats

Severity = probability of exploitation × business impact. **Critical** means
exploitable today, without credentials, with a direct consequence on PII or billing.

### 2.1 Critical

| # | Threat | STRIDE | Proposed mitigation |
|---|---|---|---|
| T-01 | **Anonymous access to the 5 operations.** There is no authentication or authorization: anyone who reaches the port operates as any user. It is the root threat of the five that follow | S, E, I, T | `spring-boot-starter-security` with an OAuth2/JWT resource server (`Bearer`, declared with `@SecurityScheme` so it shows up in the generated document). The token `sub` becomes the user of the request; `401`/`403` declared in the `@ApiResponse` annotations. Every endpoint is `denyAll()` by default and is enabled explicitly |
| T-02 | **IDOR on `GET /v1/reservations/{id}`.** The id is a `BIGSERIAL` exposed as is: `for i in $(seq 1 100000)` dumps the document and date of birth of every passenger in the system | I | Resource-level authorization: the use case receives the requester identifier and `GetReservationService` returns `404` (not `403`) if the reservation is not theirs. Complementary: replace the sequential id with a UUIDv7 or an opaque one, so enumeration stops being free even with an authorization bug |
| T-03 | **Bulk dump of the list.** `GET /v1/reservations` without `userId` returns everyone's reservations, paginated 100 at a time. A scraper downloads the entire database in minutes | I | The user filter stops being an optional query param and is derived from the token; only a `partner`/`backoffice` role can list other users', and with auditing. Rate limit per identity on the list |
| T-04 | **The client sets the price of its reservation.** `ItineraryRequest.price` travels in the body and is persisted as is (`itinerary.price`); the only validation is `CHECK (price >= 0)`. A `POST` with `"price":"0.01"` creates a valid reservation for one cent, and the `PUT` allows lowering it later | T | The price is not accepted from the client: it is quoted on the server side against the provider (`PricingPort` port, which does not exist today) and the client only sends the quote reference, with a short expiration. In the meantime: recalculate and reject any deviation, and sign the quote |
| T-05 | **Cancelling and modifying other users' reservations.** `DELETE` and `PUT` only ask for `If-Match`, whose value is obtained from the anonymous `GET`. Two requests are enough to cancel someone else's reservation: mass sabotage, and with the integrated airlines, irreversible cancellations | T, D | The same resource authorization as T-02, applied in the use cases and not in the controller. Audited state transition (see T-11) and, for cancellations, out-of-band confirmation to the owner's email |
| T-06 | **Passenger data oracle by document.** `ReservationPersistenceAdapter.resolvePassenger` reuses the existing row through `uq_passenger_document` and the response returns the **stored** data: by sending someone else's document on creation, the `201` body answers with the real first name, last name and date of birth of its owner. Conversely, registering a document first with fake data forces that data onto the legitimate reservation that comes later | I, T | Deduplication must not cross the boundary: the response reflects what the client sent, and reconciling the passenger identity stays on the server side. Better still, stop using the document as a global natural key — make the passenger belong to the reservation and deduplication an internal process. The document, encrypted or hashed in the column (see T-21) |
| T-07 | **Impersonating the buyer on creation.** The `UserRequest` email is not verified: anyone books on behalf of `victim@example.com`, and the "your reservation" notification reaches the victim from our channel — phishing with our reputation | S | The user comes from the token, not from the body (`UserRequest` disappears from creation, as the README already anticipates). Until then, verify the email before sending any notification |

### 2.2 High

| # | Threat | STRIDE | Proposed mitigation |
|---|---|---|---|
| T-08 | **Swagger UI and `/v3/api-docs` open.** `springdoc.swagger-ui.enabled: true` publishes the complete map of the API and a client that executes real requests from the browser, without authentication | I | `springdoc.swagger-ui.enabled: ${SWAGGER_UI_ENABLED:false}` and turned on only in non-production environments; the document, behind authentication or published on the partner portal, not in the runtime |
| T-09 | **No rate limiting or quotas.** `maximum-pool-size: 20` with `connection-timeout: 3000`: a few hundred concurrent lists with a high `OFFSET` —and without the indexes the README admits are missing— exhaust the pool and return `500` to everyone. The `POST` is worse: up to 20 serial catalog queries, with a worst case of ~6.5 s each | D | Rate limit per identity and per IP at the edge (gateway or filter with bucket4j), different quotas per client type, and a limit on in-flight requests. Add the pending indexes and paginate by keyset instead of `OFFSET` |
| T-10 | **Amplification against the external catalog.** A nonexistent IATA code has no positive hit; with 17,576 combinations and `negative-cache-ttl: 5m`, an attacker turns each of our requests into 3 attempts against the provider and earns us a `429` (or the bill) | D | Validate the code against a local master before going out to the network, a circuit breaker on the catalog client (already identified as pending in the README), and our own quota of outbound calls per unit of time |
| T-11 | **No traceability of who did what.** `reservation` stores `updated_at` but not the actor, and the `CancelReservationService` logs only carry `id` and `version`. In a dispute with a passenger or an airline, there is no way to prove who cancelled | R | Append-only audit log (actor, action, resource, version, IP, timestamp, correlation id) written in the same transaction as the change; `correlation-id` propagated from the edge and present in every log |
| T-12 | **PII in the logs.** `UserPersistenceAdapter:65` logs the email at `INFO` and `LoggingNotificationAdapter:46` logs email + itinerary. Logs usually leave the perimeter toward an observability SaaS, which inherits the regulated data | I | Mask PII in the log (`a***@example.com`), lower to `DEBUG` what is not needed in production, and reference the user by their internal id instead of their email |
| T-13 | **Redis without authentication or TLS.** `compose.yaml` publishes it on 6379 without a password and `REDIS_PASSWORD` has an empty default. Whoever reaches it poisons `rsv:ver:{id}`: forces `304` on stale data or avoidable `409`s, and empties the catalog cache to drag the system into the T-09 scenario | T, D | Mandatory `requirepass` and TLS, Redis on a private network with no published port, credential from the secrets manager. The design invariant ("a down cache cannot take the service down") already bounds the damage of an outage, but not that of poisoning |
| T-14 | **Plain-text credentials in the repository.** `application.yml` has the PostgreSQL user and password; `compose.yaml`, the PostgreSQL ones and the MySQL root. They stay in the git history and in the image | I, E | Credentials only through the environment (`${DB_PASSWORD}`), secrets manager in production, rotation of the exposed ones and secret scanning in the pipeline |
| T-15 | **Unencrypted traffic.** The application listens on HTTP on 8080 and the catalog is queried over `http://` with the API key in a header: on a hostile network the reservations can be read and the credential stolen | I, T | TLS terminated at the edge and HSTS; `https://` mandatory toward the catalog and toward any future provider; refuse to start if a production `base-url` is not HTTPS |
| T-16 | **Someone else's `Idempotency-Key` returns the other user's reservation.** `CreateReservationService` looks up by key and returns `200` with the full reservation of the client that used it first. The key is a UUID —it cannot be guessed—, but it travels in a header that ends up in proxies, access logs and mobile SDKs | I, S | Scope the key to the user: uniqueness becomes `(user_id, idempotency_key)` and the lookup is filtered by the token user, so a leaked key is useless from another identity |
| T-17 | **The in-memory outbox is never purged and does not survive a restart.** `InMemoryEventOutbox` leaves `DISPATCHED` and `FAILED` in the `ConcurrentHashMap` forever: sustained heap growth proportional to traffic. And a restart loses what is pending, with no record of what was not sent | D, R | The `outbox_message` table already planned, with `SELECT ... FOR UPDATE SKIP LOCKED`, purging of dispatched messages and a queryable dead letter for the `FAILED` ones |
| T-18 | **Actuator exposed.** `health,info,metrics` without authentication: `metrics` reveals business volumes and `http.server.requests` the real surface of the API | I | Actuator on a separate management port, not published externally; `health` with `show-details: never` (already the default) and the rest behind authentication |

### 2.3 Medium

| # | Threat | STRIDE | Proposed mitigation |
|---|---|---|---|
| T-19 | **Undefined CORS with multiple frontends.** Today there is no configuration; the pressure of integrating web and mobile ends in a `@CrossOrigin("*")`. And without authentication, any site can already trigger creations with a simple `POST` | S, T | Explicit allowlist of origins per environment, never `*` together with credentials, and the decision kept in configuration and not in scattered per-controller annotations |
| T-20 | **PII without a retention policy.** Cancellation is a logical delete: document and date of birth stay indefinitely, and there is no way to exercise the right to erasure (the users resource does not exist either) | I | Retention policy with purging or anonymization once the legal term expires, and an erasure use case when `/v1/users` comes in |
| T-21 | **No encryption at rest or at the column level.** A dump of `passenger` is a dump of plain-text PII; the backup inherits the problem | I | Encryption at rest in the engine, encryption or tokenization of `document_number`, backups encrypted with managed keys and audited database access |
| T-22 | **Unlimited creation of junk users and reservations.** Each anonymous creation inserts a row in `app_user`; nothing prevents poisoning the master with millions of made-up emails | D | The same rate limiting as T-09 plus the email verification of T-07: without a verified identity there is no user creation |
| T-23 | **Log forging from the catalog.** `RestCityCatalogClient` logs the provider `body` without sanitizing it: a compromised provider injects line breaks and fabricates log entries | R | Sanitize and truncate all external data before logging it; structured JSON logs, where a line break stops being a record separator |
| T-24 | **The payment gateway drags in PCI-DSS scope.** There is no payment data yet, and that is why this is the moment to decide: if the PAN touches this service, the whole repository comes into scope | I, T | Tokenization on the provider side (the PAN never reaches our backend: hosted checkout or embedded fields), and the service stores only the token and the last four digits |
| T-25 | **Uncontrolled supply chain.** The `pom.xml` has no dependency analysis or SBOM, and a compromised dependency runs with all the privileges of the service | T, E | `dependency-check` or equivalent in the build with a threshold that breaks the pipeline, an SBOM per release, and pinned versions reviewed periodically |

---

## 3. What the design already solves

Not everything is still to be done; it is worth not breaking it during remediation:

| Existing control | Which threat it bounds |
|---|---|
| `Cache-Control: no-store, private` on the 5 operations | Representations with PII stored by proxies, CDNs or the browser disk |
| Response bodies are not cached (only scalars and metadata) | A shared cache becoming a PII repository |
| Uniform `ProblemDetail`, `500` without detail and stack trace only on the server side | Leaking internals through error messages |
| Declarative validation with bounds (`1–9` passengers, `1–10` segments, `size ≤ 100`, maximum lengths) | Oversized bodies and pages as an exhaustion vector |
| Adapter-owned DTOs; the aggregate is never serialized | Field overexposure and mass assignment |
| Optimistic locking with `If-Match` and `Idempotency-Key` with `UNIQUE` | Writes overwriting each other and duplicates from retries |
| The catalog's own timeouts and retries, with jitter | A slow provider hanging the connection pool |
| Parameterized JPA queries and `ddl-auto: validate` | SQL injection and schema drift |
| Cache degradation to the source; `management.health.redis` off | A cache outage taking instances out of rotation |

---

## 4. Suggested remediation order

Input of step 12. The order is not the table's: it is the one that removes the most risk per unit of work.

1. **Authentication and authorization** (T-01, T-02, T-03, T-05, T-07, T-16). A single structural change closes all six; everything else is secondary while the API is anonymous. In hexagonal, the filter goes in `adapter/in/rest` and in the config, but the **authorization decision belongs to the use cases**: the command carries who is asking and the service decides, so it does not depend on the next inbound adapter remembering to check.
2. **Close the exposed surface** (T-08, T-18, T-15, T-14). Configuration and deployment, without touching domain code: hours of work, a lot less risk.
3. **Server-side price** (T-04) and **leak through passenger deduplication** (T-06). They are design changes in the application, and both block the payments integration.
4. **Availability** (T-09, T-10, T-22, T-17). Rate limiting at the edge, circuit breaker and persistent outbox.
5. **Traceability and data** (T-11, T-12, T-13, T-20, T-21, T-23). Auditing, masking and the PII lifecycle.
6. **When payments come in** (T-24) and **ongoing** (T-25, T-19).
