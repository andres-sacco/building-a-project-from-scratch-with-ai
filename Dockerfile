# =============================================================================
# flight-reservations — runtime image
# =============================================================================
#
#   docker build -t flight-reservations:0.0.1-SNAPSHOT .
#
# Two stages. The first one has the JDK, the Maven wrapper and the source
# code; the second one has a JRE and the already compiled classes, and nothing
# else. Nothing from the first stage reaches the final image except what is
# copied explicitly: no Maven, no ~/.m2, no .java files and no compiler.
#
# No credential enters here. All configuration arrives through environment
# variables when the container starts (see the table in the README). A secret
# written in an ENV, or copied and deleted later, stays in the layer where it
# was, and `docker history` shows it: that is why it is never written, not
# even temporarily.

# -----------------------------------------------------------------------------
# Stage 1: build
# -----------------------------------------------------------------------------
# Full JDK (javac is needed) on the SAME Alpine 3.22 base as the runtime, so
# that both stages share the operating system layer in the local cache and so
# that the bytecode is produced with the same vendor and the same Java update
# (Temurin 21.0.12+8) it will run with.
#
# EXACT tag, never ':latest' or ':21': it pins the JDK version (21.0.12_8) and
# the base system version (alpine-3.22). Without that, two builds of the same
# commit a month apart compile with different JDKs and "it works on my
# machine" becomes a valid explanation again.
FROM eclipse-temurin:21.0.12_8-jdk-alpine-3.22 AS builder

WORKDIR /build

# Maven repository INSIDE the build tree and not in ~/.m2.
# This is what makes the result of the resolution land in an image layer
# (cacheable and shareable) instead of in the container user's home, and what
# guarantees that the build neither touches nor reads the ~/.m2 of the
# development machine: nothing is mounted from outside, so two different
# machines resolve exactly the same thing.
ENV MAVEN_REPO=/build/.m2 \
    MAVEN_ARGS="-B -ntp"

# --- Dependencies layer -------------------------------------------------------
# Only the wrapper and the POM, BEFORE the source code. The order is what buys
# the cache: as long as pom.xml does not change, Docker reuses the next layer
# (the whole Maven repository download, ~400 MB) even if every class in the
# project changed. The other way around (code first), every one-line edit
# would download all of Spring Boot again.
#
# The wrapper is copied as versioned in the repository: the Maven version is
# pinned by .mvn/wrapper/maven-wrapper.properties (3.9.9, with an absolute URL
# to repo.maven.apache.org), not by whatever the builder has installed. The
# build does not depend on any Maven on the machine.
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./

# go-offline resolves dependencies and plugins in one go.
# '|| true' is NOT used on purpose: if the resolution fails, the build must
# fail here and not twelve minutes later in the middle of compilation.
RUN ./mvnw ${MAVEN_ARGS} -Dmaven.repo.local=${MAVEN_REPO} \
        dependency:go-offline

# --- Compilation layer --------------------------------------------------------
# Only now the code. A change in a class invalidates from here down and
# nothing else.
COPY src/ src/

# -DskipTests: the image does NOT run tests.
#   · The unit tests (*Test, surefire) do not need Docker and already ran in
#     the pipeline before getting here; repeating them in the build only makes
#     the image take longer and breaks the cache for a reason that is not the
#     code.
#   · The integration tests (*IT, failsafe) start PostgreSQL and RabbitMQ with
#     Testcontainers, so they need a Docker daemon. Running them in the build
#     would force Docker-in-Docker or mounting the host socket: two security
#     holes and a source of flakiness, in exchange for nothing the pipeline
#     cannot do better.
#
#   Where they run: in the pipeline, in a step BEFORE the image build
#   ('./mvnw verify' on a runner with Docker, which also triggers the PII gate
#   in the verify phase). The image is built only if that step passed, and
#   from the SAME commit. The artifact that gets deployed is never an untested
#   artifact: it is an artifact tested in another step.
#
# 'offline' is NOT forced (-o) because go-offline does not resolve 100% of the
# plugins; whatever is left is downloaded here and is marginal.
RUN ./mvnw ${MAVEN_ARGS} -Dmaven.repo.local=${MAVEN_REPO} \
        -DskipTests package

# --- Splitting into layers ----------------------------------------------------
# The executable jar weighs ~86 MB and 95% of it is third-party dependencies
# that change once a quarter. Copied whole, every deployment (even one that
# touches a single line) uploads and downloads 86 MB.
#
# 'jarmode=tools extract --layers' splits it according to the change order
# declared by Spring Boot:
#
#     dependencies/           ~82 MB   changes when the pom changes
#     spring-boot-loader/     ~0.6 MB  changes when Boot is upgraded
#     snapshot-dependencies/   0 MB    (empty here)
#     application/            ~1.7 MB  changes on every commit
#
# Copied in that order as four separate COPY instructions, a code change
# invalidates only the last one: the redeploy uploads 1.7 MB instead of 86.
#
# '--launcher' also extracts the JarLauncher, which is what allows starting
# with 'java <class>' instead of 'java -jar': without the jar in between, the
# classpath is built from the filesystem and startup is somewhat faster.
#
# 'jarmode=tools' is used and not the old 'jarmode=layertools': in Spring Boot
# 3.3+ layertools is deprecated and 'tools' is its replacement.
WORKDIR /layers
RUN java -Djarmode=tools -jar /build/target/flight-reservations-*.jar \
        extract --layers --launcher --destination /layers


# -----------------------------------------------------------------------------
# Stage 2: runtime
# -----------------------------------------------------------------------------
# JRE, not JDK: the image compiles nothing. The Temurin 21 JDK weighs ~330 MB
# and the JRE ~190 MB; the ~140 MB difference is javac, jlink, jcmd, jstack,
# jmap and the rest of the toolkit, which besides size are attack surface and
# CVEs you have to answer on every scan without using any of them.
#
# Alpine and not Ubuntu (jammy/noble) for the same reason: the equivalent
# '-jre-jammy' variant is around 280 MB. Musl is not free (some native
# libraries do not run) but this service uses none: the whole stack (Tomcat,
# Hibernate, Lettuce, the AMQP client) is pure Java.
#
# Declared size target: < 300 MB. Measured: 293 MB, split into 206 MB of base
# (Alpine + Temurin JRE) and 87 MB of application, of which 85 MB are
# third-party dependencies. The reason for the target is not aesthetic: it is
# the cold pull. The free tiers of container platforms charge startup in time,
# and 300 MB downloads in tens of seconds where 1 GB downloads in minutes,
# made worse by the fact that scaling to zero pays for that pull on EVERY
# start.
#
# Where the next cut would come from, if needed: a custom runtime with 'jlink'
# in stage 1 instead of the full JRE. It saves ~100 MB, but you have to
# declare the modules (Spring Boot resolves a lot through reflection) and a
# missing module goes unnoticed until a rarely used path asks for it in
# production. It is not done here because 293 MB already fits comfortably in
# the target and the risk does not pay off.
FROM eclipse-temurin:21.0.12_8-jre-alpine-3.22

# --- Unprivileged user --------------------------------------------------------
# Numeric and FIXED GID and UID (10001), not auto-assigned. Two reasons:
#   · Kubernetes 'runAsNonRoot' validates the USER in the image manifest and
#     REJECTS the pod if it is a name, because it cannot resolve it without
#     starting the container. With a number, the validation passes.
#   · A stable UID makes the permissions of any mounted volume predictable.
#
# '-S' creates a system user and group (no password, no aging).
# '-D' creates no home (none is needed) and '-s /sbin/nologin' leaves the user
# without a shell: if someone gets execution inside the container, there is no
# interpreter to answer them.
RUN addgroup -S -g 10001 app \
 && adduser  -S -u 10001 -G app -H -s /sbin/nologin app

WORKDIR /app

# --- The four layers, from the one that changes least to the one that changes most
# The order matters: Docker invalidates a layer and all the ones after it.
# With 'application' last, a code commit leaves the first three untouched.
#
# '--chown=app:app' in the COPY and not a later 'chown -R': a recursive chown
# over 82 MB of jars creates a NEW 82 MB layer (the files are duplicated with
# the changed metadata) and doubles the image size without adding anything.
COPY --from=builder --chown=app:app /layers/dependencies/          ./
COPY --from=builder --chown=app:app /layers/spring-boot-loader/    ./
COPY --from=builder --chown=app:app /layers/snapshot-dependencies/ ./
COPY --from=builder --chown=app:app /layers/application/           ./

# --- Network surface ----------------------------------------------------------
# Declarative: EXPOSE publishes nothing, it documents what the process listens on.
#   8080  the API. It is the only one the deployment publishes.
#   9090  Actuator (MANAGEMENT_PORT). It is declared so the orchestrator knows
#         where to probe INSIDE the cluster network, and it is NOT published
#         outside: '/actuator/metrics' reveals business volumes and
#         'http.server.requests' reveals the real API surface, including the
#         endpoints the contract does not document.
EXPOSE 8080 9090

# --- The process does not run as root -----------------------------------------
# Set BEFORE the ENTRYPOINT, which is the only thing that guarantees the
# process starts with this user. Numeric for the reasons given above.
#
# From here on the image filesystem is read-only in practice: /app belongs to
# app:app but nothing in the runtime writes there. The only directory the JVM
# needs writable is /tmp (Tomcat's temp and the JIT class files), so the
# container can run with '--read-only' and a 'tmpfs /tmp'. That is how it is
# configured in compose.yaml.
USER 10001:10001

# --- Startup ------------------------------------------------------------------
# EXEC form (JSON array), not shell. It is the difference between PID 1 being
# 'java' and being '/bin/sh -c java ...':
#   · With the shell form, sh swallows the signal (it does not forward it) and
#     the JVM never sees the SIGTERM. The shutdown hook does not run, the 25 s
#     graceful shutdown does not happen, and after 10 s Docker sends SIGKILL:
#     in-flight requests are cut in half and open transactions are left to the
#     database timeout.
#   · With the exec form, PID 1 is the JVM, it receives the SIGTERM directly,
#     Spring Boot closes the Tomcat connector, lets it drain up to
#     'timeout-per-shutdown-phase: 25s' and only then exits.
#
# The orchestrator must give it that time. With Docker, the 'docker stop'
# default is 10 s and it must be raised (--time 35 / 'stop_grace_period' in
# compose); in Kubernetes, 'terminationGracePeriodSeconds: 35'. Without that,
# graceful shutdown is configured in the application and still does not
# happen.
#
# 'java -jar' is not used: the jar was extracted into layers and the
# JarLauncher builds the classpath from the filesystem.
#
# JVM flags that are SET here, and why:
#
#   -XX:MaxRAMPercentage=75.0
#     The Java 21 default in a container larger than 256 MB is 25%: in a 512 MB
#     free-tier container that is 128 MB of heap and ~380 MB of RAM paid for
#     and unused. 75% leaves the rest for metaspace, the carrier thread
#     stacks, the Netty/Lettuce direct buffers and the runtime itself. It is a
#     PERCENTAGE and not a fixed -Xmx precisely so the same image behaves well
#     in 512 MB and in 4 GB without rebuilding it.
#
#   -XX:+ExitOnOutOfMemoryError
#     Without this, an OutOfMemoryError kills the thread that hit it and
#     leaves the process alive: the liveness probe keeps answering 200 and the
#     orchestrator restarts nothing, while the instance serves requests that
#     fail one by one. A process that dies and restarts in 30 s is better than
#     a process that stays alive and broken for hours.
#
# What is NOT set, which is also a decision:
#
#   The garbage collector. Java 21 ergonomics picks SerialGC with <2 CPUs or
#   <1792 MB (which is exactly the free tier, and where SerialGC is the right
#   answer: G1 spends extra threads and memory for nothing) and G1 as soon as
#   the container grows. Setting '-XX:+UseG1GC' would force on the free tier
#   a collector that hurts it. The default gets both cases right.
#
#   -XX:+UseContainerSupport: on by default since Java 10.
#   -XX:InitialRAMPercentage: it only avoids a couple of resizes at startup,
#   in exchange for reserving the memory before it is needed; too much for a
#   small container.
#   -Dfile.encoding=UTF-8: it is the default since Java 18.
#   -Djava.security.egd=...: it only made sense before Java 8u162.
#   Pool sizes: with 'spring.threads.virtual.enabled: true' there is no pool
#   to size. What gets sized is the database connection pool, which is
#   application configuration and not JVM configuration.
#
# To add flags in a specific environment (a -XX:+HeapDumpOnOutOfMemoryError,
# an agent) there is NO need to rebuild or break the exec form: the JVM reads
# the JAVA_TOOL_OPTIONS environment variable on its own.
ENTRYPOINT ["java", \
            "-XX:MaxRAMPercentage=75.0", \
            "-XX:+ExitOnOutOfMemoryError", \
            "org.springframework.boot.loader.launch.JarLauncher"]

# --- Health -------------------------------------------------------------------
# NO HEALTHCHECK, on purpose. The orchestrator probes
# '/actuator/health/readiness' on the management port. Reasons:
#
#   · The management port is configurable (MANAGEMENT_PORT). A baked-in
#     HEALTHCHECK has to write a literal port, and the day someone moves
#     Actuator to another port the image reports 'unhealthy' without anything
#     being wrong. A probe that lies is worse than no probe.
#   · Kubernetes, Cloud Run, Fly and Railway IGNORE the image HEALTHCHECK: they
#     use their own readinessProbe/livenessProbe. In the only place where it is
#     used ('depends_on: condition: service_healthy' in compose) the probe is
#     declared in compose.yaml, which is where the real port is known.
#   · Readiness and liveness are two different questions ("do I send it
#     traffic?" vs "do I restart it?") and Docker has only one. Flattening them
#     makes a slow startup with Flyway migrating look like a hung process, and
#     it gets restarted in a loop.
#
# The OCI labels are declared anyway; they are what a scanner and a registry
# read to attribute the image.
LABEL org.opencontainers.image.title="flight-reservations" \
      org.opencontainers.image.description="Flight reservation system (hexagonal architecture)" \
      org.opencontainers.image.source="https://github.com/andres-sacco/building-a-project-from-scratch-with-ai" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.base.name="docker.io/library/eclipse-temurin:21.0.12_8-jre-alpine-3.22"
