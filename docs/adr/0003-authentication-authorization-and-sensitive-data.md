# 0003 — Authentication, per-resource authorization and sensitive data

- **Status:** Accepted
- **Date:** 2026-09-23
- **Source prompt:** [12 — Security remediation](../prompts/12-security-remediation.md)
- **Input:** [STRIDE threat model](../security/threat-model.md)
- **Shown in:** [C4 context and container diagrams](../architecture/c4.md)

## Context

The API had no security layer: `spring-boot-starter-security` was not in the
`pom.xml` and `ReservationController` served anonymous requests. On that basis, the
[threat model](../security/threat-model.md) found seven critical threats, and
six of them are consequences of the same one: **there is no way to know who is asking for what**.

The three facts that shaped the work:

1. **The reservation identifier is a `BIGSERIAL` exposed as is.** A `for` loop over
   the ids dumped the document and date of birth of every passenger in the system
   (T-02), and `GET /v1/reservations` with no filter returned everyone's reservations, 100
   per page (T-03).
2. **Writes only required `If-Match`,** and the `ETag` was obtained from the anonymous
   `GET`: two requests canceled anyone's reservation (T-05).
3. **The buyer's email traveled in the creation body** (T-07) and the idempotency
   key was global (T-16): two different ways of acting on someone else's behalf.

In addition, the trust boundary with the database and with the external provider was open:
credentials in the repository (T-14), passenger document in plain text in the column
(T-21), PII in the logs (T-12) and no traceability of who did what (T-11).

## Decision

### 1. Authentication: OAuth2 resource server, Bearer token

`spring-boot-starter-oauth2-resource-server` is added. The application **verifies**
signatures; it does not issue credentials. Issuing them is the identity provider's job, which
is the right thing when the API is consumed by several frontends and partners.

Two modes, and no combination produces an application that starts without validating
tokens (`JwtDecoderFactory` stops the startup):

| Mode | When | How |
|---|---|---|
| Issuer JWKS | Any real environment | `reservations.security.jwt.jwk-set-uri`, mandatorily HTTPS |
| Development HMAC | Local and tests | `dev-tokens: true` + a published placeholder key, with a warning on every startup |

The development mode exists for the same reason as the catalog stub and the in-memory
cache: **the build cannot depend on an external service being up**.

Signature, expiration, issuer and **audience** are validated. The audience is what prevents
a token that the same IdP issued for another service from working here.

### 2. Authorization: the business rule belongs to the domain; the filter, to the adapter

This is the structural decision of the ADR, and the one that breaks most easily.

```
infrastructure.security     →  WHO REACHES AN ENDPOINT
  SecurityConfiguration        filter chain, denyAll() by default
  JwtActorConverter            claims  →  domain Actor

domain.access               →  WHO SEES OR TOUCHES A RESERVATION
  Actor                        email + roles, without a single Spring class
  ReservationAccessPolicy      "a reservation belongs to a single user"

application.port.in         →  the command CARRIES the requester
  CreateReservationCommand(actor, …)   GetReservationQuery(id, actor)   …
```

A `@PreAuthorize` on an application service, or a `SecurityContextHolder` read
from a use case, would have solved the problem of the day and tied the business logic
to the framework: from then on, authorization only works if the request came in through
HTTP, and the next inbound adapter —a messaging consumer, a job— is left with
none. `HexagonalArchitectureTest` adds two rules that break the build if that happens.

**Someone else's resource returns 404, not 403.** If the two cases were distinguishable, the pair of
codes would be a census: by walking the ids you would learn how many reservations exist and which
ones are taken. 403 is reserved for the only case in which the rejection reveals nothing
—asking for another user's listing, where the client already knows its own email—.

**The listing no longer allows "all".** The user filter is derived from the token; only
the `backoffice` role can ask for someone else's, and it is audited.

**The buyer comes from the token.** `UserRequest` disappears from the creation body. The idempotency
key becomes unique per `(user, key)`, so that a key leaked
in a proxy log is useless from another identity.

### 3. Sensitive data

| What | Decision |
|---|---|
| **What is logged** | The user is identified by their internal id, never by their email; where the email is unavoidable it is masked (`an***@example.com`). The text of notifications —which carries route and travel dates— goes down to `DEBUG` |
| **What is serialized** | The creation response reflects what the client sent. The global deduplication of passengers by document is removed: it was a storage optimization that turned creation into an oracle for other people's data |
| **What is protected at rest** | The document is encrypted with AES-256-GCM in the column, with a version prefix so the key can be rotated. A `pg_dump` is no longer a PII dump |
| **What comes from outside** | All external data is sanitized before it is logged: in a text log, a `\n` does not add a line, it adds records |

The encryption is **not deterministic** on purpose. That breaks lookup by document, which
is exactly what had to be broken.

### 4. Traceability

An `audit_log` table, append-only guaranteed by a PostgreSQL trigger —a record that
the application can rewrite proves nothing— and written through a port
(`AuditTrailPort`), not through a logger: the record and the change it describes have to be
committed together.

Two propagations, and the distinction is the requirement:

- **`ALLOWED`** in the use case transaction. If there is a rollback, there was no change to
  audit.
- **`DENIED`** in its own transaction. The rejection ends in an exception and that
  exception rolls back: with normal propagation, the evidence of the attempt would go away
  together with the attempt.

Successful reads are not audited: that would be one row per `GET` and a second copy of the
PII with its own retention policy. The audit proves **who touched what**; it does not
repeat the content.

### 5. Surface and abuse

- Swagger UI and `/v3/api-docs` **off by default**: in production they do not exist, and the
  contract partners read comes from the versioned file, not from the runtime. When on,
  they are served **without a token**, and that is deliberate: requiring one does not protect them, it breaks them. A
  browser navigation cannot carry an `Authorization` header, so the 401
  would arrive before the screen where you click *Authorize* exists, and the UI fetches the
  document via XHR without credentials. The result would be an unusable UI with the false sense of
  being protected. The control is the switch; what the UI **executes** —`/v1/**`—
  still requires a token.
- Actuator on its own management port that the deployment does not publish; on the
  application port it still requires a token, except for the probes.
- CORS through an explicit allowlist per environment, never `*`.
- Quota per identity —and per IP when there is no identity—, with different quotas for
  reads and writes. **It is the last line, not the first:** the place for rate limiting
  is the gateway, where the request is rejected before spending a thread and where there is
  a single count for all instances.
- Credentials only through the environment. None stays in the repository; the values in
  `.env.example` and the placeholders in `application.yml` are for development and are
  marked as such, and the application warns on every startup when it is using them.

## Consequences

### Pros

- The six critical identity threats (T-01, T-02, T-03, T-05, T-07, T-16) are
  closed with a single structural change, and they are closed **for any inbound
  adapter**, not only for REST.
- The business rule about reservation ownership is tested with five objects and
  no framework (`ReservationAccessPolicyTest`).
- Rotating a credential no longer requires a commit.
- A database dump is no longer a PII dump.

### Cons, and accepted

- **More `passenger` rows are written.** A passenger who travels on three reservations is now
  three rows. It is the price of the response not reflecting data the client did not
  send. Reconciling identities is still desirable: as an internal process, not as an
  observable effect of creation.
- **The `document_number` column is no longer searchable.** Any future use case that
  needs to search by document will need a blind index (HMAC in a separate column),
  not a return to deterministic encryption.
- **`GetReservationService` is no longer `readOnly`.** The rejection writes audit. It is
  a write transaction per authorized read, with no real writes.
- **The per-process quota is not the system quota.** With N instances the effective
  quota is N times the configured one. It is acceptable for a last line of defense and
  it is documented.
- **The price is still set by the client (T-04).** It is not closed here: it requires a
  `PricingPort` against a provider that does not exist yet. It is the next step and it blocks
  the payments integration.
- **The development token mode is a risk if it is deployed misconfigured.** It is
  limited with a warning on every startup and by stopping the startup when it is turned off without
  configuring a JWKS, but it is still a property someone can leave set to `true`.

### Changes visible to clients

Reflected in [`docs/api/openapi.yaml`](../api/openapi.yaml), which is now regenerated with
a command instead of being converted by hand:

| Change | Detail |
|---|---|
| `Authorization: Bearer` mandatory | `bearerAuth` scheme declared in the document |
| **401** on all five operations | No token, expired or invalid |
| **403** on the listing | Asking for another user's listing without the backoffice role |
| **404** extended | Someone else's reservation responds the same as a nonexistent one |
| **429** on all five operations | Quota exceeded, with `Retry-After` |
| `CreateReservationRequest` without `user` | The buyer comes from the token |
| `X-Correlation-Id` in the response | To be able to trace a specific request |

The listing's `userId` is no longer a free filter: for a holder it is redundant and
for another user it is a 403.
