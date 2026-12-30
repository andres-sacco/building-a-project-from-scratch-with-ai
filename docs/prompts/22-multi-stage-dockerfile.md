# 22 — Multi-stage Dockerfile and `.dockerignore`

**Stage:** Implementation

**Expected output:** Complete, commented multi-stage Dockerfile, plus its `.dockerignore`

---

## Role

Act as a DevOps engineer specialized in containers.

## Context

The flight reservation system is a Maven project with **Java 21 + Spring Boot 3.5** and a hexagonal architecture (a single module, separated by packages):

```
com.twa.reservations
├── domain          # model, event, access, exception — no Spring, no JPA, no HTTP
├── application     # port/in, port/out, service, query, outbox, audit, notification, exception
└── infrastructure  # adapter/in/rest, adapter/in/messaging, adapter/in/scheduling, adapter/in/ops,
                    # adapter/out/persistence, adapter/out/airport, adapter/out/messaging,
                    # adapter/out/outbox, adapter/out/inbox, adapter/out/audit,
                    # cache, config, jdbc, logging, security
```

**The stack and how it is built today:**

- **Java 21** (`<java.version>21</java.version>`, there is a `.sdkmanrc`), **Spring Boot 3.5.7**, artifact `flight-reservations-0.0.1-SNAPSHOT`.
- It is compiled with the **Maven wrapper** (`./mvnw`), which is already versioned along with `.mvn/`.
- `mvn test` runs only the unit tests (`*Test`): fast and **without Docker**. `mvn verify` adds the integration tests (`*IT`), which start PostgreSQL and RabbitMQ with **Testcontainers** and **do need Docker**.
- Runtime dependencies: `web`, `validation`, `actuator`, `security`, `oauth2-resource-server`, `springdoc`, `data-jpa` + `postgresql` + `flyway`, `data-redis`, `amqp`.
- Today the application runs with `./mvnw spring-boot:run`. **There is no `Dockerfile` or `.dockerignore` in the repository.**

**How the application behaves, which is what the image has to respect:**

- **All configuration comes in through environment variables**: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_*`, `RABBIT_*`, `CATALOG_*`, `JWT_*`, `PII_ENCRYPTION_KEY`, `MANAGEMENT_PORT`, `CORS_ALLOWED_ORIGINS` and the messaging ones. They are documented in `.env.example`; the real `.env` **is not versioned**.
- The `application.yml` does `spring.config.import: optional:file:./.env[.properties]`, which means it **reads the `.env` from the working directory if it exists**. That is convenient locally and it is exactly what must not happen inside the image.
- **Virtual threads enabled** (`spring.threads.virtual.enabled: true`): the container is not sized by pool size.
- **Graceful shutdown** (`server.shutdown: graceful`, `timeout-per-shutdown-phase: 25s`): the container needs the termination signal to reach the right process, and the orchestrator has to give it at least that much time.
- **Two ports**: `8080` is the API and `9090` is Actuator (`MANAGEMENT_PORT`), which **is not published to the outside** as a security decision. The readiness and liveness probes are enabled (`management.endpoint.health.probes.enabled: true`).
- **Flyway runs at startup**, and `spring.jpa.hibernate.ddl-auto: validate` keeps the application from starting if the schema does not match.
- The application **starts without Redis, without a broker and without the catalog**: they are optional dependencies that degrade.
- The `compose.yaml` starts PostgreSQL 17, Redis 7, RabbitMQ 4 and the `api-catalog` with its MySQL, but **it does not include the reservation service**: today it runs outside, on the development machine.

## Task

1. **Write the multi-stage `Dockerfile`**: a build stage with the JDK and the Maven wrapper, and a final runtime stage that contains **only** what is needed to run. No build tool can survive into the final image.
2. **Take advantage of the layer cache**: resolve the dependencies in their own layer, before copying the source code, so that a change in a class does not download the whole Maven repository again.
3. **Use the Spring Boot layered jar** (`layertools`) or justify why not: separating dependencies, loader and application classes means a redeploy uploads only the layer that changed.
4. **Unprivileged user**: create the user and the group, give them the minimum, and set `USER` before the `ENTRYPOINT`. The process does not run as `root`.
5. **`.dockerignore`**: exclude everything that must not enter the build context. At a minimum `target/`, `.git/`, `.idea/`, `docs/`, `.env` and any local credentials file. Say what is excluded for size and what is excluded for security.
6. **Configuration through the environment, nothing inside**: no credentials, no `ENV` with a sensitive value, no copied `.env`. Say which variables the image expects and which ones are mandatory for it to start.
7. **Signals and shutdown**: guarantee that the JVM receives the termination signal —the form of the `ENTRYPOINT` matters— so that the 25 s graceful shutdown really works inside the container.
8. **Startup and health**: expose the right ports, decide whether the image carries its own `HEALTHCHECK` or whether the orchestrator probes `/actuator/health/readiness`, and justify the decision.
9. **JVM settings for containers**: decide what is pinned (percentage of container memory, garbage collector, `-XX:+ExitOnOutOfMemoryError`) and what is left at the Java 21 default, justifying each one.
10. **Add the service to the `compose.yaml`** so the whole system can be started with a single command, without breaking the current flow of whoever runs the application from the IDE.

## Constraints

- **Lightweight final image**: no full JDK if a runtime is enough, no Maven, no `~/.m2` repository, no source code and no diagnostic tools that are not used. State the target size and the reason.
- **No build tools in the runtime.** If something from the build has to survive, it has to be justified.
- **The process does not run as `root`**, and the application filesystem does not need to be writable except where justified.
- **No secrets in the `Dockerfile`, in an `ENV` or in an intermediate layer.** A credential copied and deleted in a later `RUN` **is still there** in the previous layer.
- **Pinned base version**: no `:latest` in the `FROM`. The tag must identify the exact version.
- **Reproducible**: two builds of the same commit must produce the same functional image. The build cannot depend on anything from the development machine.
- **Free tier**: the image must be able to run on a free tier of a container deployment platform, and be built without paid services.
- **The image build does not run the integration tests**: they need Docker, and nesting Docker inside the build is a problem you do not need to have. Say in which stage of the pipeline they run.
- Consistency with what was already decided: configuration through environment variables, Actuator on a port that the deployment does not publish, and the ability to start without Redis, without a broker and without the catalog.

## Output format

1. **Complete, commented `Dockerfile`**, with the reason for each instruction written next to it.
2. **Complete `.dockerignore`**, with the reason for each exclusion.
3. **Decisions table**: decision (base image, stages, user, layered jar, JVM flags, healthcheck) | discarded alternative | why.
4. **Table of environment variables** the image expects: variable | mandatory/optional | what happens if it is missing.
5. **Changes to the `compose.yaml`** to start the whole system.
6. **Verification commands**: how to build the image, how to measure its size, how to confirm the user it runs as, how to start it against the `compose.yaml` dependencies and how to check that the readiness probe responds.
