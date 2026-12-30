# 23 — Image audit: size, privileges, secrets and layers

**Stage:** Review

**Expected output:** Table of findings with risk, evidence, how to detect it and mitigation

---

## Role

Act as a container security reviewer, focused on what an image drags along without anyone noticing until it has already been published.

## Context

The flight reservation system (Java 21 + Spring Boot 3.5, hexagonal architecture, PostgreSQL + Redis + RabbitMQ) has a newly written multi-stage `Dockerfile` and `.dockerignore`, which are the input of this audit together with the image they produce.

**What is in the repository and shapes the image:**

- Built with the **Maven wrapper** (`./mvnw`) and **Java 21**; artifact `flight-reservations-0.0.1-SNAPSHOT.jar`.
- `mvn test` runs unit tests without Docker; `mvn verify` adds the `*IT` tests, which start PostgreSQL and RabbitMQ with **Testcontainers**.
- **A `.env` at the root, not versioned**, with real local credentials from the development machine: `DB_PASSWORD`, `REDIS_PASSWORD`, `RABBIT_PASSWORD`, `PII_ENCRYPTION_KEY`, `CATALOG_API_KEY`. The `application.yml` imports it with `spring.config.import: optional:file:./.env[.properties]`, so **if the file gets into the image, the application reads it inside the container**.
- `target/` with the jar and the compiled classes, `.git/` with the full history, `.idea/`, `docs/` and `.sdkmanrc` live in the same directory as the `Dockerfile`.
- `application.yml` comes with **recognizable development placeholders** that are not secrets but are dangerous if they stay active: `JWT_DEV_SECRET` (`dev-only-hmac-key-...`), the default `PII_ENCRYPTION_KEY` and `SECURITY_DEV_TOKENS=true`, which accepts HMAC tokens signed with a key published in the repository.
- `API_DOCS_ENABLED` and `SWAGGER_UI_ENABLED` are `true` by default, and `MANAGEMENT_PORT=9090` must not be published to the outside.
- The application needs `server.shutdown: graceful` with 25 s, and probes at `/actuator/health/{readiness,liveness}`.

**What the previous step provides:** the `Dockerfile` and the `.dockerignore` from [22 — Multi-stage Dockerfile and `.dockerignore`](22-multi-stage-dockerfile.md).

The input of this prompt is **both things**: the written files and the image built from them.

## Task

Audit the `Dockerfile`, the `.dockerignore` and the resulting image looking for the failures that go unnoticed in a normal review. At a minimum:

1. **Unfiltered build context**: does the `.dockerignore` actually exclude `target/`, `.git/`, `.idea/`, `docs/` and **the `.env`**? What takes up space, and what gets in that should not? A `COPY . .` without exclusions puts the repository's full history inside the image.
2. **Build tools in the final image**: does the full JDK, Maven, the wrapper, the `~/.m2` repository or the source code survive? Each one adds size and attack surface, and none of them is needed to run.
3. **Privileges**: does the process run as `root`? Is there a `USER` declared, and is it **after** everything that needed privileges? Does the filesystem need to be writable anywhere that is not justified?
4. **Secrets in the image**: look for credentials in `ENV` instructions, in build arguments, in copied files and **in intermediate layers**. A secret copied and deleted in a later `RUN` is still in the layer where it was copied, and `docker history` shows it.
5. **Active development placeholders**: verify which values the image takes if the environment defines nothing. An image that starts with `SECURITY_DEV_TOKENS=true` accepts tokens signed with a key that is published in the repository; one that starts with the default `PII_ENCRYPTION_KEY` encrypts with a known key; one that starts with Swagger UI turned on publishes the full surface of the API.
6. **Base image version**: is the `FROM` pinned to an exact version, or does it use a moving tag? Does the base have known vulnerabilities, and is there a way to find out when new ones appear?
7. **Signals and shutdown**: verify that the form of the `ENTRYPOINT` delivers the termination signal to the JVM and not to an intermediate shell. If it does not arrive, the 25 s graceful shutdown does not happen and every deploy cuts off in-flight requests.
8. **Startup and health**: does the container expose what it has to expose and nothing else? Does it publish Actuator's port `9090`, which should not go out? Does the probe point to the right endpoint, and does it tolerate the time Flyway takes to migrate on the first startup?
9. **Reproducibility**: do two builds of the same commit produce the same functional image, or does the result depend on something on the machine that built it?

For **each finding**, in addition to the problem, define **how to detect it concretely** —a command that can be run, not a reading of the file—. For example, and without being limited to this:

- measure the final size of the image and compare it against the declared target, and look at the size layer by layer;
- list the contents of the image looking for the source code, the `.git`, the `.env` and the build binaries;
- review the layer history looking for credentials that are no longer in the final filesystem;
- confirm which user the process runs as inside the container, from inside the container;
- start the image **without any environment variable** and see which configuration it starts with, or whether it refuses to start;
- send it the termination signal and measure whether it respects the graceful shutdown or dies abruptly.

## Constraints

- **Only findings with evidence**: each one must point to a line of the `Dockerfile` or the `.dockerignore`, to a concrete layer of the image or to the output of a command. No generic textbook risks.
- Distinguish **a real failure** from **an accepted and documented limitation** (the integration tests not running inside the build, for example): the latter is listed separately, not as a finding.
- **Secrets and privilege findings have maximum severity by default.** An image is published to a registry and is no longer under control.
- Prioritize by **real impact**: whatever exposes a credential or allows privilege escalation weighs more than whatever only adds megabytes.
- Do not propose the solution code yet: this step identifies and orders.
- The checks must be runnable with Docker and the repository's `compose.yaml`, without paid tools. If a vulnerability scanner is suggested, it must be free to use.

## Output format

1. **Findings table**: # | finding | category (context / size / privileges / secrets / default configuration / base image / signals / reproducibility) | evidence (line, layer or command output) | impact | severity.
2. **Detection table**: finding | concrete command that exposes it | expected result if it is right | expected result if it is wrong.
3. **Image measurement**: total size, breakdown per layer and comparison against the target declared in the previous step.
4. **Inventory of what the image contains and should not**: file or directory | why it got there | how it is excluded.
5. **Proposed mitigation** per finding, in one or two lines, without writing the corrected file.
6. **Accepted limitations**, listed separately with the reason why they are not findings.
7. **Suggested remediation order**, with the criterion used to order it.
