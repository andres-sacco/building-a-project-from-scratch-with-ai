# 0018 — Multi-stage, layered, unprivileged container image

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [22 — Multi-stage Dockerfile and `.dockerignore`](../prompts/22-multi-stage-dockerfile.md)
- **Audited in:** [23 — Image audit](../prompts/23-image-audit.md)
- **Guarded by:** `Dockerfile`, `.dockerignore`, and the workflow's `image` job, which builds it on every pull request

## Context

The application ran with `./mvnw spring-boot:run`: **there was no `Dockerfile` and no
`.dockerignore`**, and `compose.yaml` started the dependencies but not the
service. To be able to deploy it anywhere an artifact was needed, and
the build context had three things that made writing it badly dangerous:

- **A `.env` at the root, not versioned, with real credentials from the development
  machine.** And `application.yml` does
  `spring.config.import: optional:file:./.env[.properties]`, which means that **if the
  file gets into the image, the application reads it inside the container**.
- `target/`, `.git/` with the whole history, `.idea/` and `docs/` in the same
  directory.
- Recognizable development placeholders in `application.yml` —HMAC tokens with
  a key published in the repository, a default encryption key— that are not
  secrets but are dangerous if they stay active.

In addition, the application has behaviors the image cannot break:
a 25 s graceful shutdown, two ports where one is not published, Flyway running
at startup, and the ability to start without Redis, without a broker and without the catalog.

## Decision

**Two stages: one that compiles with the JDK and the wrapper, and a final one with only the
JRE, the jar extracted into layers and an unprivileged user.**

| Decision | What was done | Why |
|---|---|---|
| Stages | Compilation with `eclipse-temurin:21…-jdk-alpine`, execution with the `-jre-alpine` of the **same** exact version | No build tool survives: not Maven, not the wrapper, not `~/.m2`, not the source code |
| Layer cache | `COPY .mvn/ mvnw pom.xml` → `dependency:go-offline` → only then `COPY src/` | A change in one class does not download the whole Maven repository again |
| Layered jar | `java -Djarmode=tools … extract --layers --launcher`, and one `COPY` per layer in order of volatility | A redeploy uploads only the application layer, not the dependencies |
| User | `app` (uid/gid 10001), no home and no shell; `USER 10001:10001` **before** the `ENTRYPOINT` | The process does not run as `root`. The numeric uid lets an orchestrator verify it with `runAsNonRoot` |
| Signals | `ENTRYPOINT` in **exec form**, with no intermediate shell | The JVM is PID 1 and receives the `SIGTERM`. With a shell in between, the 25 s graceful shutdown does not happen and every deployment cuts in-flight requests |
| JVM | `-XX:MaxRAMPercentage=75.0` and `-XX:+ExitOnOutOfMemoryError`, nothing else | The percentage makes the heap follow the container limit without pinning a number; dying on an `OutOfMemoryError` is preferable to a live JVM that does not respond. Collector and sizes stay at the Java 21 defaults |
| Base version | Pinned to the exact version, never `:latest` | Two builds of the same commit produce the same image |
| Health | **No `HEALTHCHECK` of its own**: the orchestrator probes `/actuator/health/readiness` | A `HEALTHCHECK` in the image duplicates a decision that belongs to the environment, and the orchestrator is the only one that knows how long to wait for Flyway to migrate |
| Configuration | No `ENV` with a sensitive value, no `.env` copied | Everything comes in through environment variables |

**The `.dockerignore` excludes for two different reasons, and it is worth telling them apart:
for weight** (`target/`, `.git/`, `docs/`, `.idea/`) **and for security**
(`.env` and `.env.*` —with `!.env.example`—, `*.pem`, `*.key`, `*.p12`, `*.jks`,
`**/id_rsa*`, `.npmrc`, `.netrc`, `settings.xml`). The second group is the one that
matters: **a credential copied and then deleted in a later `RUN` is still there
in the previous layer**, and `docker history` shows it.

**The image build does not run the integration tests.** They need Docker, and
nesting Docker inside the build is a problem we do not need to have: the
tests run earlier, in the pipeline ([0019](0019-ci-pipeline-publishing-a-versioned-image.md)).

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **A single stage with the JDK** | It leaves Maven, `~/.m2` and the source code inside: much more weight and much more attack surface, with no contribution to the runtime | Nothing |
| **Copying the full jar without extracting it into layers** | A single ~60 MB layer that is replaced entirely on every deployment, even if only the application classes changed | A deployment where bandwidth does not matter |
| **Buildpacks / `spring-boot:build-image`** | They produce a good image without writing a `Dockerfile`, in exchange for not being able to audit what is inside or pin the base. Here the image audit was part of the deliverable | The team no longer wanting to control the base |
| ***Distroless* image** | Even less surface. It was discarded for diagnosis reasons: without a shell, getting into a container to look at something is no longer possible, and Alpine with a JRE is already small | A production environment with diagnosis handled by a sidecar |
| **`HEALTHCHECK` in the image** | It duplicates an environment decision in the artifact, and the first startup takes as long as Flyway takes: a healthcheck with the wrong margin restarts the container in a loop | A deployment with a plain `docker run`, without an orchestrator |
| **`ENTRYPOINT` in shell form** | The shell keeps PID 1 and the JVM does not receive the signal: graceful shutdown stops existing without anything warning about it | Nothing |
| **Pinning `-Xmx`** | An absolute number goes stale as soon as the container limit changes. The percentage follows it by itself | A very carefully measured memory profile |

## Consequences

### Pros

- **The `.env` with real credentials cannot get in**, and neither can the git
  history or local keys. It is the exclusion most worth writing.
- **The deployment uploads the layer that changed.** With the layered jar, a code
  change does not resend the dependencies.
- **Graceful shutdown really works inside the container**, so a
  deployment does not cut in-flight requests.
- **Two builds of the same commit produce the same functional image**: nothing in the
  build depends on the machine that runs it.
- **The process runs as 10001 and the orchestrator can enforce it.**

### Cons, and accepted

- **The development placeholders stay active if the environment does not define
  anything.** An image that starts without variables accepts HMAC tokens signed with
  a key published in the repository and encrypts with the default key. The
  image is **not** the control: the control is the environment, plus the warning the
  application prints on every startup when it is using a placeholder. It is the
  biggest risk of this decision and it is knowingly accepted
  ([0003](0003-authentication-authorization-and-sensitive-data.md) names it
  too).
- **Alpine uses musl.** It is the libc that makes the image small and the one that can bring
  surprises with native dependencies. Today there are none; the day one shows up,
  changing the base is a `FROM`.
- **The pinned base version has to be bumped by hand.** A pinned base does not receive
  security patches by itself: without someone watching, the image ages. The
  pipeline's dependency scan does not cover the base operating system.
- **The image does not validate itself.** Without a `HEALTHCHECK`, a plain `docker run`
  does not know whether the application ended up healthy.
- **`EXPOSE 9090` is documentation, not a control.** Whether the management port
  stays unexposed depends on `compose.yaml` and the deployment, not on the image.
