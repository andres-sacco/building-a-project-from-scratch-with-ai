# 0006 — Flyway owns the schema and Hibernate only validates it

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [05 — Persistence and domain](../prompts/05-persistence-and-domain.md)
- **Builds on:** [0002 — Relational model in 3NF](0002-relational-3nf-model-in-postgresql.md)
- **Guarded by:** `spring.jpa.hibernate.ddl-auto: validate` in `application.yml`; `AbstractPostgresIT` runs the real migrations

> Written retroactively on 2026-09-25. The number reflects the order in which the
> decision was made, not the order in which the document was written.

## Context

The model from [0002](0002-relational-3nf-model-in-postgresql.md) existed as a
standalone DDL script and the application persisted to an in-memory stub. When
Spring Data JPA was wired in, the usual question came up: who owns the schema.

Spring Boot's convenient default is `ddl-auto: update`, which lets Hibernate
derive the schema from the entities. It gets you started fast and it has two
problems you do not see until they hurt: `update` **never drops or modifies** a
column —it only adds—, so the real schema drifts from the one someone would expect
from reading the entities; and the 0002 DDL has things a JPA annotation cannot
express (`CHECK (origin <> destination)`, the `COMMENT ON CONSTRAINT`s that explain what
each constraint is for, the partial index that would come later with the outbox).

The other fact of the context: the database had to start without installing anything,
through `compose.yaml`, and the integration tests had to run against a
real PostgreSQL.

## Decision

**Flyway's versioned migrations are the single source of truth for the
schema. Hibernate validates it at startup and does not touch it.**

```yaml
spring:
  jpa:
    hibernate:
      ddl-auto: validate
  flyway:
    enabled: true
    locations: classpath:db/migration
    baseline-on-migrate: false
```

Three direct consequences of that sentence:

1. **The schema is changed by writing a `VNN__description.sql`**, never by editing
   an entity and trusting Hibernate to notice. Today there are three:
   `V1__initial_schema.sql`, `V2__security_and_sensitive_data.sql` and
   `V3__messaging_outbox_and_idempotency.sql`.
2. **An entity that does not match the table prevents startup.** `validate` is a
   gate, not a warning: the application does not start, and that is better than finding
   out with a `column does not exist` on the first production request.
3. **`baseline-on-migrate: false`**: if Flyway finds a database with tables and without
   its history table, it fails. It is deliberate — the opposite silently adopts
   a database whose state nobody verified.

The migrations **carry their reason written inside them**. `V2` does not just say
`DROP CONSTRAINT uq_passenger_document`: it says which threat that change closed. It is the
only place where that "why" is attached to the `ALTER`.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **`ddl-auto: update`** | It derives the schema from the entities, never drops anything, and cannot express the `CHECK`s, the comments or the partial indexes of the DDL. The real schema and the expected one drift apart without anything failing | Nothing: it is exactly the failure mode `validate` exists to prevent |
| **`ddl-auto: create-drop` in tests, migrations only in production** | The tests would stop testing the migrations, which are precisely the artifact that will run against the real database. A broken `CHECK` would be discovered at deployment | Nothing. `AbstractPostgresIT` starts the container and runs Flyway, which is what makes a badly written migration break the build |
| **Liquibase** | Equivalent in guarantees and more portable across engines thanks to its DSL, but here the engine is decided (0002) and plain SQL reads and reviews better in a diff. The intermediate XML/YAML would be a layer nobody needs | Having to support two database engines at the same time |
| **Standalone DDL scripts applied by hand** | That is what existed. There is no way to know which database has what applied, and the order depends on someone remembering | Nothing |

## Consequences

### Pros

- **You can know what state any database is in** by looking at
  `flyway_schema_history`, and the path from an empty database to the current one is
  reproducible with one command.
- **An entity that gets out of sync does not reach production**: it breaks startup in
  local and it breaks the integration tests, which run the same migrations against
  `postgres:17-alpine` with Testcontainers.
- **Schema changes are reviewed like code.** The `DROP CONSTRAINT` in V2
  arrived through a pull request with its justification next to it, not through a `psql` session.
- **The migration can do what the annotation cannot**: the
  *append-only* trigger on `audit_log` and the partial index of pending outbox entries exist
  because we write the schema ourselves.

### Cons, and accepted

- **Adding a field is always two files.** The entity and the migration, and the
  order does not matter: if they diverge, it does not start. It is real friction on every small
  change.
- **Migrations are immutable, and so are mistakes.** A `VNN` already applied
  is not edited: it is corrected with another one. The history accumulates steps that exist only
  to undo a previous step.
- **There is no automatic rollback.** Flyway applies forward; going back means
  writing the inverse migration by hand. With a migration that lost data, that is not
  enough — the safety net is the backup, not the schema.
- **`baseline-on-migrate: false` breaks startup against a pre-existing database**
  that has not gone through Flyway. It is the intended behavior and it is a sure
  stumbling block for someone connecting an old environment.
- **A long migration blocks the startup of every instance.** With today's
  tables (100k rows per entity) it is irrelevant; one order of magnitude
  more, and an `ALTER TABLE` with a rewrite will need to run outside the
  deployment cycle.
