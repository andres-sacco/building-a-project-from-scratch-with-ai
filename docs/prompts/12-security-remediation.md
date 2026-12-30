# 12 — Security remediation of the application

**Stage:** Implementation

**Expected output:** Code changes that implement the mitigations, with their traceability matrix

---

## Role

Act as a Java/Spring Boot backend developer focused on applied security, implementing the mitigations that came out of a threat modeling exercise that was already done.

## Context

There is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, exception — no Spring, no JPA, no HTTP
├── application     # port/in (use cases + commands), port/out, service, outbox, exception
└── infrastructure  # adapter/in/rest, adapter/in/scheduling,
                    # adapter/out/persistence, adapter/out/airport,
                    # adapter/out/notification, adapter/out/outbox, config
```

The system exposes CRUD endpoints for flight reservations, consumed by multiple different frontends with many concurrent users, and it handles sensitive data: passenger data and, potentially, payment data. It integrates external services (airport catalog, notifications and, potentially, airlines and a payment gateway) authenticated with an API key or token. Persistence is PostgreSQL with Flyway and optimistic locking.

**The application does not have a security layer yet**: there is no authentication or authorization implemented, and `spring-boot-starter-security` is not in the `pom.xml`.

The input of this prompt is the **threat table from the previous step** (threat | STRIDE category | proposed mitigation), prioritized by severity and business impact. That document says *what* has to be mitigated; this step takes it to the code.

## Task

1. Take the threat table and turn it into an ordered remediation plan: for each threat, which concrete change mitigates it, which package it lives in and what priority it has.
2. Implement the authentication and authorization mitigations: who can call each endpoint and, above all, **who can see or modify each reservation** (a reservation belongs to a single user; today nothing prevents another user from reading it by id).
3. Implement the mitigations for sensitive data handling: what is logged and what is not, what is serialized to the outside, and what is protected at rest.
4. Implement the mitigations for the external integrations: handling of credentials (API keys and tokens) outside the code and version control, and validation of what comes from the external service.
5. Implement the remaining mitigations of the table that apply to the current design (exposure of the contract, endpoint surface, abuse through volume, traceability of sensitive operations).
6. Write the tests that prove each mitigation: it is not enough for the happy path to keep working; you have to prove that improper access **fails**.

## Constraints

- Prioritize by **severity and business impact**, in the same order as the input table: first whatever exposes passenger or payment data.
- Security is an infrastructure detail: **the domain and the application do not import Spring Security**. The business rules about who owns what still belong to the domain, expressed without depending on the framework.
- `HexagonalArchitectureTest` (ArchUnit) must stay green; if needed, add the rule that prevents the security layer from leaking inward.
- Do not break the OpenAPI contract already agreed on: changes visible to clients (new status codes, authentication headers) must be reflected in the YAML.
- No secrets in the repository: credentials come from environment variables or a secrets manager, with example values in the local configuration.
- Error messages must not leak information: a resource that belongs to someone else must not be distinguishable from a nonexistent one just by the response code.
- Consistency with the decisions already made: do not cache sensitive passenger or payment data, and do not retry non-idempotent operations.
- The existing tests must keep passing; if any of them no longer makes sense under the new scheme, adapt it and justify the change.

## Output format

1. **Traceability matrix**: threat | STRIDE category | implemented mitigation | affected files | priority.
2. **List of files to create or modify**, grouped by package, with the full content of each one (security configuration, filters, adapters, changes in the domain and the application, migrations, tests, ADR).
3. **Threats not mitigated in this step**, with the reason and what would be needed to close them.
4. **Verification commands** for the build and the tests.
