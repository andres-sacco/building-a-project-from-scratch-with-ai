# Audit of the C4 diagrams

**Date:** 2026-09-25 · **Source step:** [29 — Audit of the C4 diagrams](../prompts/29-c4-diagrams-audit.md)
**Scope:** the two Mermaid blocks in [`c4.md`](c4.md) —the C1 context diagram (`c4.md:86-116`)
and the C2 container diagram (`c4.md:121-157`)— with their elements table (§1) and their
relationships table (§2), checked against the code in `infrastructure/adapter/in` and `out`,
`application.yml`, `compose.yaml`, the 19 ADRs in [`docs/adr/`](../adr/README.md), the
[messaging topology](../messaging/topology.md) and the [`openapi.yaml`](../api/openapi.yaml) contract.

- §1 [Rendering result](#1-rendering-result)
- §2 [Findings table](#2-findings-table)
- §3 [What the diagram actually draws](#3-what-the-diagram-actually-draws)
- §4 [How to detect each one](#4-how-to-detect-each-one)
- §5 [Proposed mitigation](#5-proposed-mitigation)
- §6 [Deliberate simplifications](#6-deliberate-simplifications--not-findings)
- §7 [Suggested order of correction](#7-suggested-order-of-correction)

> **How to read the severities.** The criterion is *how much damage believing the diagram does*, not
> how much it costs to fix it. A discrepancy between the diagram and the system is maximum
> severity by default: a diagram is used to make decisions and it is the first document someone
> new reads. A diagram that does not render is blocking even if its content is correct
> —not the case here—. What is a deliberate simplification of the level —C1 not
> showing the database, the catalog's MySQL not being drawn— is in §6 and **is not a finding**.

---

## 1. Rendering result

Verified with Mermaid 11 installed from npm, which is the same engine GitHub and
mermaid.live use: first `mermaid.parse()` and then a full `mermaid.render()`, on the two
blocks extracted as is from the file. All with free tools.

| Block | Parses? | Renders? | Output | Error / line |
|---|---|---|---|---|
| **C1** — `C4Context`, `c4.md:86-116` | Yes, `diagramType=c4` | **Yes** | 40,816-byte SVG: 6 shapes, 6 relationships, each with label and technology | — |
| **C2** — `C4Container`, `c4.md:121-157` | Yes, `diagramType=c4` | **Yes** | 51,827-byte SVG: 9 shapes plus the `System_Boundary`, 10 relationships, each with label and technology | — |

**There is no syntax finding.** Two more things the render proves and are worth
recording, because they are the ones a parse alone does not prove:

- Mermaid's C4 renderer stops with `C4 rel "X" -> "Y" references an unknown shape` on a
  relationship alias that does not exist. Neither block triggers it: **every alias in
  `Rel(...)` resolves against a declared `Person`, `System`, `System_Ext` or `Container`**.
- The 6 + 10 `label` + `[techn]` pairs appear in the SVG. **There is not a single arrow without a label
  or without a protocol.** The part of criterion 5 that does have findings is the other one: labels that
  say something different from what the code does.

---

## 2. Findings table

| # | Finding | Category | Where | Contrary evidence | Impact | Sev. |
|---|---|---|---|---|---|---|
| **H-01** | The system is described and drawn as **confirming reservations**. The passenger cannot confirm: the use case exists and is not exposed | Extra element | C1 `c4.md:93` (`System` description) and `c4.md:103` (`Rel` passenger→reservations); elements table `c4.md:29` and `c4.md:31`; relationship 2, `c4.md:59` | [`ReservationController.java:115`](../../src/main/java/com/twa/reservations/infrastructure/adapter/in/rest/ReservationController.java#L115) exposes only `POST` (`:217`), `GET /{id}` (`:389`), `GET` (`:497`), `PUT /{id}` (`:549`) and `DELETE /{id}` (`:639`). `ConfirmReservationUseCase` only appears outside `application/` in [`ReservationsApplicationIT.java:58`](../../src/test/java/com/twa/reservations/ReservationsApplicationIT.java#L58). [`openapi.yaml`](../api/openapi.yaml) does not have the operation. `README.md:668`, in **Out of scope**: «it exists and is tested, but **it is not exposed**» | The first document someone new reads attributes to the system a business capability it does not have. `c4.md:14-17` itself forbids drawing intentions | **Critical** |
| **H-02** | «Publishes **the four** business facts», and one of the four —`reservation.confirmed`— is unreachable at runtime | Extra element | C1 `c4.md:93` and `c4.md:108`; C2 `c4.md:136`; elements table `c4.md:31` and `c4.md:38`; relationship 6, `c4.md:63` | [`ConfirmReservationService.java:71`](../../src/main/java/com/twa/reservations/application/service/ConfirmReservationService.java#L71) is the only emitter of `ReservationConfirmed`, and its use case has no inbound adapter (same evidence as H-01). The other three do: [`CreateReservationTransaction.java:121`](../../src/main/java/com/twa/reservations/application/service/CreateReservationTransaction.java#L121), [`ModifyReservationTransaction.java:72`](../../src/main/java/com/twa/reservations/application/service/ModifyReservationTransaction.java#L72), [`CancelReservationService.java:80`](../../src/main/java/com/twa/reservations/application/service/CancelReservationService.java#L80) | A consumer built against this diagram subscribes to `reservation.confirmed` and waits forever for a fact nobody emits. It is the kind of error that is paid for in another team's repository | **Critical** |
| **H-03** | The broker's optionality **disappears in the drawing**: the two AMQP arrows do not carry the mark their siblings do | Optionality | C2 `c4.md:146` («The relay publishes the facts») and `c4.md:147` («Delivers to the reference consumer») | Relationship 9, `c4.md:66`, declares «**Degrades**: without a broker the facts pile up in `outbox_message`»; relationship 10, `c4.md:67`, «**Optional**: can be turned off». Code: `application.yml:466` (`MESSAGING_ENABLED`), `:483` (`consumer-enabled`), `:733` (`management.health.rabbit.enabled: false`), `compose.yaml:443` (`rabbitmq: service_started`, not `service_healthy`). Compare with C2 `c4.md:143` «Degrades» and `c4.md:145` «Degrades to memory», which do carry it | It is criterion 8 in its exact form. The `app → rabbit` arrow reads the same as `app → postgres`, and the central degradation decision ([ADR 0013](../adr/0013-explicit-and-visible-degradation.md)) is invisible exactly where people look the most | **High** |
| **H-04** | The two automated actors that call the management port are missing, the only **outbound** observability signal is missing, and the note that excludes them reverses the direction | Missing element / direction | C1 `c4.md:105` and C2 `c4.md:141` —`operations → app` is the only operations arrow—; note in §5, `c4.md:223-227` | `docker/prometheus/prometheus.yml:24,34`: Prometheus **scrapes** `:9090/actuator/prometheus`; it is a system calling the system, not the «Operations» person. `compose.yaml:456`: the orchestrator healthcheck hits `/actuator/health/readiness`, and `application.yml:676` says the probes are «for **the orchestrator**». `application.yml:729-731` (`management.otlp.tracing.endpoint`) is an **outbound push**, decided in [ADR 0017](../adr/0017-distributed-tracing-with-limited-scope.md). The note claims the stack is «the destination of the signals that already go out through the Operations relationship»: that relationship points **inward** and the OTLP export points **outward** | Whoever sizes the exposure of 9090 or the blast radius of the collector reads a map where neither the scraper, nor the orchestrator, nor the collector exist | **High** |
| **H-05** | C2 draws **two coexisting consumers of the same queue**: the reference one and the notification system | Optionality / readability | C2 `c4.md:147` next to `c4.md:148`, with no mutual exclusion mark | [`MessagingTopology.java:24`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/messaging/MessagingTopology.java#L24): there is **one** queue, `notifications.reservation-events`, with binding `reservation.*` (`:57`). [`topology.md`](../messaging/topology.md) §3 assigns the notification service as its consumer, and its note about the reference consumer says it is «off outside local». `c4.md:210-211` itself admits that, turned on, it «**competes for the messages** with the legitimate consumer». And the default is on: `application.yml:483` and `compose.yaml:402` | The drawing shows a fan-out the topology forbids. The two arrows are two alternative configurations, not two simultaneous flows: a new consumer connects believing the circuit already fans out | **High** |
| **H-06** | In C2 the four arrows that end at the **process** say `HTTPS`, and the process does not speak TLS. The edge that does terminate it is missing | Label / missing element | C2 `c4.md:139`, `c4.md:141`, `c4.md:142`, `c4.md:143` | There is no `server.ssl` nor `management.server.ssl` in `application.yml` —the grep is empty—. [`SecurityConfiguration.java:157`](../../src/main/java/com/twa/reservations/infrastructure/security/SecurityConfiguration.java#L157): «Transport is terminated at the edge». `README.md:675`: «TLS is terminated by the ingress and real rate limiting goes in the gateway». `compose.yaml:378` publishes plain `8080:8080` and `:456` uses `http://127.0.0.1:9090`. In **C1** the label is correct: there the target is the system, not the process | One concludes that the application terminates TLS and that the configured rate limiting quota is the effective one. Both are false and both are in the threat model | **Medium-high** |
| **H-07** | The Operations relationship says «with token» and the probes are **anonymous**; and it does not make clear that 9090 cannot be reached from outside | Label | Relationship 3, `c4.md:60`, reflected in C1 `c4.md:105` and C2 `c4.md:141` | [`SecurityConfiguration.java:74`](../../src/main/java/com/twa/reservations/infrastructure/security/SecurityConfiguration.java#L74): `PROBES = {"/actuator/health", "/actuator/health/**"}`, with `.permitAll()` at `:167`. `/actuator/prometheus` (`:104`) is anonymous when `METRICS_SCRAPE_OPEN=true` (`application.yml:396`). `compose.yaml:372-378`: 9090 **is not published**, on purpose | It overestimates the protection of the management port and underestimates its reach restriction. They are the two halves of the same security decision, and the diagram gets both wrong | **Medium** |
| **H-08** | The broker is **inside** the `System_Boundary`, and its queues belong to another system | Abstraction level / direction | C2 `c4.md:136`, inside the boundary opened at `c4.md:132` | [`topology.md`](../messaging/topology.md) §3: «These queues **belong to the notification service**, not to us». [`MessagingTopology.java:8`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/messaging/MessagingTopology.java#L8): «the only thing the producer needs to know is the exchange». `application.yml:479` (`declare-consumer-topology`) is on only locally | Ownership reads the wrong way: the diagram says this system owns the broker and the consumer topology; the design says it only owns the exchange. It is the decoupling [ADR 0004](../adr/0004-asynchronous-messaging-and-broker.md) bought, drawn as if it had not been bought | **Medium** |
| **H-09** | Label drift between C1 and C2 for the same relationship | Contradiction between levels | passenger→system: C1 `c4.md:103` with five verbs versus C2 `c4.md:139` with four. passenger→idp: C1 `c4.md:104` «and obtains the token» versus C2 `c4.md:140` «Authenticates». operations→system: C1 `c4.md:105` «the **two** dead letters» versus C2 `c4.md:141` «dead letters». Notification description: C1 `c4.md:101` includes «the templates», C2 `c4.md:129` does not | In the first pair C2 is the correct one (see H-01); in the other two, C1: the token is the object of the arrow to the IdP, and «two» is the word that carries [ADR 0005](../adr/0005-messaging-delivery-guarantees-and-remediation.md) | Minor individually. Together it is what makes the two levels stop being a model and become two drawings. And the first pair **hides** H-01 instead of exposing it | **Medium-low** |
| **H-10** | C2 does not let you know **where the two dead letters live**, which are in two different containers | Label / readability | C2 `c4.md:141`, «Probes, metrics and dead letters», pointing only to `app` | `c4.md:191-195` itself: `outbox_message` with `status = 'FAILED'` lives in **postgres**; `notifications.reservation-events.dlq` ([`MessagingTopology.java:37`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/messaging/MessagingTopology.java#L37)) lives in **rabbit**. [ADR 0005](../adr/0005-messaging-delivery-guarantees-and-remediation.md) | The reason for the design —that the producer's dead letter is outside the broker so it can be reached when the broker is precisely what is down— cannot be read in the only diagram where both containers are drawn | **Medium-low** |
| **H-11** | §6 does not declare the **deployment level** out of scope, which 0018 and 0019 made real, and the container technology does not mention the image | Readability | §6, `c4.md:238-254` —declares C3, frontends, queues and «nothing planned»—; elements table `c4.md:35` and C2 `c4.md:133` | [ADR 0018](../adr/0018-multi-stage-container-image.md) and [ADR 0019](../adr/0019-ci-pipeline-publishing-a-versioned-image.md) are **Accepted**; `compose.yaml:371` has `image: flight-reservations:0.0.1-SNAPSHOT`; the [`Dockerfile`](../../Dockerfile) exists | Low, but it is criterion 9: there is a recent decision that changed the map and the document neither reflects it nor excludes it, which is exactly what the rest of §6 does with everything else | **Low** |

---

## 3. What the diagram actually draws

The two tables below do not come from reading the Mermaid code: they come from **rendering it and extracting
the shapes and relationships from the SVG**. That is what makes it possible to compare three things at once: what is
drawn, what is declared in the `c4.md` tables and what is in the system.

### Elements

| Element (as it comes out of the render) | In the diagram? | In the system? | Do name, role and level match? |
|---|---|---|---|
| Passenger (`Person`) — C1 and C2 | Yes | Yes: `/v1/reservations` with `Bearer` JWT | Yes |
| Operations (`Person`) — C1 and C2 | Yes | Partial: the person yes; **the orchestrator and the scraper are missing**, and they are systems | Incomplete role — **H-04** |
| Flight reservations system (`System` in C1, `System_Boundary` in C2) | Yes | Yes | Identical name between levels. **Extra responsibility: «confirms»** — **H-01** |
| Identity provider (IdP) (`System_Ext`) — C1 and C2 | Yes | Yes: `JWT_JWK_SET_URI`, `application.yml:405` | Yes. Correct direction: it is only queried |
| City catalog (`api-catalog`) (`System_Ext`) — C1 and C2 | Yes | Yes: [`RestCityCatalogClient.java:171`](../../src/main/java/com/twa/reservations/infrastructure/adapter/out/airport/catalog/RestCityCatalogClient.java#L171), `GET /city/{code}` | Yes, and with the same name in both levels |
| Notification system (`System_Ext`) — C1 and C2 | Yes | As an external system of the design, yes; **coexisting with the reference consumer, no** | Name yes; the description loses «templates» in C2 — **H-05**, **H-09** |
| Reservations application (`Container`) — C2 | Yes | Yes: ports 8080 and 9090 verified (`application.yml:2` and `:655`) | Yes |
| Reservations database (`ContainerDb`) — C2 | Yes | Yes: PostgreSQL 17, `compose.yaml:53` | Yes |
| Distributed cache (`ContainerDb`) — C2 | Yes | Yes: Redis 7, `compose.yaml:79` | Yes, with «OPTIONAL» in the technology |
| Event broker (`ContainerQueue`) — C2 | Yes | Yes: RabbitMQ 4, `compose.yaml:135` | Name and technology yes; **the boundary puts it on the wrong side** — **H-08** |
| Observability platform / OTLP collector | **No** | **Yes**: `application.yml:731`, [ADR 0017](../adr/0017-distributed-tracing-with-limited-scope.md) | **Missing** — **H-04** |
| Orchestrator (readiness/liveness probes) | **No** | **Yes**: `compose.yaml:456` | **Missing** — **H-04** |
| Edge ingress / gateway | **No** | **Yes** as a decision: `README.md:675`, [`SecurityConfiguration.java:157`](../../src/main/java/com/twa/reservations/infrastructure/security/SecurityConfiguration.java#L157) | **Missing**, and its absence makes four labels lie — **H-06** |

**Against the declared table:** all 10 elements in §1 are drawn and the levels
match; none is extra with respect to the table. Criterion 4 is clean in that direction. What
is extra is extra with respect to the **system**.

### Relationships

| Drawn relationship | In the diagram? | In the system? | Do name, protocol and direction match? |
|---|---|---|---|
| C1 passenger → reservations `c4.md:103` | Yes | Partial | **Name no**: «confirms» does not exist. Direction and protocol, yes — **H-01** |
| C1 passenger → idp `c4.md:104` | Yes | Yes | Yes |
| C1 operations → reservations `c4.md:105` | Yes | Yes | Direction yes. **Scope no**: «with token» does not apply to the probes — **H-07** |
| C1 reservations → catalog `c4.md:106` | Yes | Yes, `CityCatalogClient` | Yes. Correct direction (criterion 6): this system calls it |
| C1 reservations → idp `c4.md:107` | Yes | Yes, JWKS | Yes. Correct direction: it is queried, it does not call |
| C1 reservations → notifications `c4.md:108` | Yes | Yes, as an abstraction of the pair 9 + 11 | Direction yes. **Content**: includes an unreachable fact — **H-02** |
| C2 passenger → app `c4.md:139` | Yes | Yes | Direction yes. **Protocol**: HTTPS belongs to the edge, not to the process — **H-06**, **H-09** |
| C2 passenger → idp `c4.md:140` | Yes | Yes | Direction yes. The label loses «the token» — **H-09** |
| C2 operations → app `c4.md:141` | Yes | Partial | The orchestrator and the scraper **are missing** as source; protocol; and it does not say where the two dead letters are — **H-04**, **H-06**, **H-10** |
| C2 app → idp `c4.md:142` | Yes | Yes | Yes, except for the protocol — **H-06** |
| C2 app → catalog `c4.md:143` | Yes | Yes | Yes, except for the protocol. It is the only synchronous outbound arrow that does carry «Degrades» |
| C2 app → postgres `c4.md:144` | Yes | Yes: `ReservationPersistenceAdapter`, `JdbcEventOutbox`, `JdbcAuditTrailAdapter`, `JdbcProcessedMessageStore` | Yes: name, protocol (JDBC) and direction |
| C2 app → redis `c4.md:145` | Yes | Yes: `RedisCacheStore` | Yes, including the degradation mark |
| C2 app → rabbit `c4.md:146` | Yes | Yes: `RabbitEventPublisher` via `OutboxDispatchScheduler` | Correct direction —**publishes**—. **The degradation mark is missing** — **H-03** |
| C2 rabbit → app `c4.md:147` | Yes | Yes: `ReservationEventListener` | Correct direction —**receives**—. **The optional mark is missing**, and coexisting with the next one is impossible — **H-03**, **H-05** |
| C2 rabbit → notifications `c4.md:148` | Yes | Yes, in the design | Direction yes — **H-05** |
| app → OTLP collector | **No** | **Yes** | **Missing** — **H-04** |
| Prometheus → app (pull) and orchestrator → app (probes) | **No** | **Yes** | **Missing** — **H-04** |

**Against the declared table:** the 11 rows in §2 split into 6 C1 relationships and 10 C2 ones,
and the render returns exactly 6 and 10. **No relationship is missing or extra with respect to the
table.** All the mismatch is against the system, which is the part that looking at a drawing does not expose.

---

## 4. How to detect each one

| Finding | Concrete check | If it is right | If it is wrong |
|---|---|---|---|
| Syntax of the two blocks | `npm i mermaid@11` and run `mermaid.parse()` **and** `mermaid.render()` on the extracted block; or paste each one in mermaid.live and open the `.md` on GitHub. All free | Complete drawing, no red band | `Parse error on line N`: write down N and the exact token |
| Dangling aliases in `Rel(...)` | The same render: the C4 renderer throws `C4 rel "X" -> "Y" references an unknown shape` | Render OK | Exception naming the exact pair |
| **H-01** and **H-02** | `grep -n '@GetMapping\|@PostMapping\|@PutMapping\|@DeleteMapping\|@PatchMapping' ReservationController.java` and the routes in `openapi.yaml`; then, for each verb in the C1 label, look for its endpoint | Every verb in the label has its method and its operation in the contract | There is an extra verb with no endpoint. Second step: `grep -rn "ConfirmReservationUseCase" src/main/java` — if it only appears under `application/`, there is no inbound adapter and the fact is unreachable |
| **H-03** | Go through the «Optional or degrades?» column in §2 and, for each marked row, look for that word in the drawn label of the same relationship | Every marked row also has the mark in the drawing | Relationships 9 and 10 are marked in the table and not in the drawing. Cross-check: `grep -n "ENABLED\|enabled:" application.yml` and `grep -n "condition: service_" compose.yaml` |
| **H-04** | List everything that opens or receives a connection: `grep -n "ports:\|healthcheck:\|targets:" compose.yaml docker/prometheus/prometheus.yml` and `grep -n "otlp\|endpoint:" application.yml`. Each one needs its arrow | Every inbound and outbound connection has an arrow, with a source of the right type: person or system | Three sources or targets without an arrow show up. Direction check: if the config on the other side says `targets:`, the arrow goes **toward** the app, not from it |
| **H-05** | Count consumers per queue: `grep -rn "CONSUMER_QUEUE\|@RabbitListener" src/main/java`, and compare with the arrows leaving the broker | One arrow per truly concurrent consumer | Two arrows leaving the broker toward two targets that compete for the same queue |
| **H-06** and **H-07** | `grep -rn "ssl:" src/main/resources/application.yml`, and read the `SecurityConfiguration` matchers with `grep -n "permitAll\|authenticated()" -B2` | There is `server.ssl` and every `/actuator/**` requires a token | Empty grep: no arrow ending at the container can say HTTPS. `PROBES` with `permitAll`: «with token» is false for the probes |
| **H-08** | For each container inside the boundary, ask who declares and who governs its configuration: `grep -n "declare-consumer-topology" application.yml` and `grep -n "belong to" docs/messaging/topology.md` | Everything inside is governed by this repository | The topology explicitly says «not ours» about something drawn inside |
| **H-09** | Diff element by element and relationship by relationship between the two blocks: extract the `Rel(a, b, "...")` from each and compare the pairs that appear in both levels | Same label, or one that is a strict cut of the other | A verb, a noun or a numeral that exists in one level and not in the other |
| **H-10** | Show **only C2** to someone who did not work on the project and ask them where the two dead letters are | They point to `postgres` and `rabbit` | They cannot answer: each question they need to ask is a missing label |
| **H-11** | Go through [`docs/adr/README.md`](../adr/README.md) and, for each **Accepted** ADR, ask whether it changes C1, C2 or neither; the ones that change the map and are not drawn have to be in §6 | Every accepted ADR is reflected or explicitly excluded | 0018 and 0019 are neither in the drawing nor in the exclusion list |

---

## 5. Proposed mitigation

One or two lines per finding. This step identifies and orders: **the corrected diagrams are not
written here**.

| # | Mitigation |
|---|---|
| **H-01** | Remove «confirms» and «confirmation» from the system description, from the relationship label and from both tables. C2 is already right and sets the standard; if you want to keep a record, it goes in §6 with a link to `README.md:668`, not in the drawing |
| **H-02** | Replace «the four facts» with the three the system can emit today, and note `reservation.confirmed` as defined in the contract and unreachable until confirmation is exposed |
| **H-03** | Add to the two AMQP labels the same short mark the Redis and catalog labels already use, so the three degradable dependencies read the same and only `postgres` is left without a mark |
| **H-04** | Add an observability platform `System_Ext` with two arrows —OTLP traces going out, Prometheus scrape coming in— and a source for the orchestrator probes; and fix the note in §5, which today claims a direction the code contradicts |
| **H-05** | Leave a single consuming arrow and mark the other as a local environment alternative, or note on both that they are mutually exclusive. The text in §5 already says it: it has to move up into the label |
| **H-06** | Change `HTTPS` to `HTTP` on the C2 arrows that end at the process, and add the edge where TLS is terminated and real rate limiting lives, or exclude it explicitly in §6 citing `README.md:675` |
| **H-07** | Rewrite relationship 3 as «anonymous probes, metrics and operations endpoints with token, on the management port that is not published», which is what `PROBES`, `METRICS_SCRAPE` and `compose.yaml` say |
| **H-08** | Take the broker out of the `System_Boundary`, or split it —exchange inside, consumer queues outside—, which is what the topology says, and let the boundary express the real ownership |
| **H-09** | Set the rule that the C2 label is the C1 label word for word or a strict cut of it, and run the C1/C2 diff as part of reviewing the file's diff |
| **H-10** | Split the operations label into two arrows —one to `postgres` for the producer's dead letter and another to `rabbit` through `app` for the consumer's—, or name both containers in the label |
| **H-11** | Add a line to §6 that excludes the deployment level and refers to 0018 and 0019, and add the `flight-reservations` image to the container technology |

---

## 6. Deliberate simplifications — not findings

| Simplification | Why it is correct |
|---|---|
| C1 does not show PostgreSQL, Redis or RabbitMQ | It is the level, and it is the rule of the C4 model. Declared in `c4.md:238-243` |
| C2 does not go down to packages or classes | Same reason. C3 does not exist and the document says so |
| The web and mobile frontends are not containers | They are not in this repository; they are mentioned in the `Person` description |
| The `api-catalog` MySQL is not drawn | It is internal to an external system. Drawing it would violate the boundary |
| Prometheus, Grafana, Loki, Tempo and Alloy from `compose.yaml` are not containers of the system | Correct: they are the development environment, behind the `observability` profile. **What is a finding is the argument used to exclude them and the absence of their deployed counterpart** (H-04) |
| The consumer queues are not drawn one by one | They are internal detail of the broker container and owned by the consumer. They are in [`topology.md`](../messaging/topology.md) §3 |
| The drawing labels are shorter than the §2 rows: «users» and the inbox are missing, AMQP's `0-9-1` is missing, the pool and the timeouts are missing | Rule declared in `c4.md:76-79`: the drawing says what travels and over which protocol, the detail lives in the table. What can be checked is that they do not say **different** things, and they do not |
| «Reservations database» instead of «PostgreSQL» | The name is the role and the product goes in the technology. The translation table toward the ADRs and the code is in `c4.md:40-51` |
| The `app → rabbit` label names the outbox relay, which is an internal component | It is C3 leaking into C2, but it is the only thing that tells apart two arrows between the same pair of boxes. Without it, `app ↔ rabbit` is ambiguous |
| `OutboxDispatchScheduler` and `MessagingPurgeScheduler` have no source actor | They are inbound adapters triggered by a clock, and a clock is not an external actor |
| There is no exported image of the diagram | Declared in `c4.md:265-267`, and it is the right decision: that way it is reviewed in the diff |
| The in-memory catalog stub and the `InMemoryCacheStore` are not elements | They are code paths inside the container, not containers. The fallback is in the label |
| C1 drawing the IdP without an optionality mark even though the repository default uses HMAC development tokens | The diagram describes the deployed system, and the local deviation is stated in `c4.md:216-219`. It is the same convention already applied to the catalog |

---

## 7. Suggested order of correction

**Criterion:** how much damage believing the diagram does, not how much it costs to fix it. First what
leads someone outside the team to a wrong decision; then what leads to misreading the
coupling; last what only makes reading slower. **None is blocking because of rendering: both
blocks draw.**

| Order | Finding | Why it goes here |
|---|---|---|
| **1** | **H-01** | A nonexistent business capability, in the main C1 box. It is the first thing someone new reads and the first thing quoted in a scope meeting |
| **2** | **H-02** | A contract event nobody can emit. It is the kind of error that is paid for in another team's repository, not in this one |
| **3** | **H-05** | Two consumers drawn on a queue that allows one. A new consumer connects believing the fan-out already works, and steals messages |
| **4** | **H-03** | The broker's degradation, invisible. It is the central decision of the system and the explicit criterion of this audit |
| **5** | **H-04** | The two automated actors that call the management port and the only outbound signal are missing. It changes how the exposure of 9090 is sized |
| **6** | **H-06** | TLS attributed to the process, and the edge missing. It moves the trust boundary of the threat model |
| **7** | **H-08** | The broker on the wrong side of the boundary. It reverses who owns what, which is what the diagram exists to answer |
| **8** | **H-07** | «With token» on anonymous probes. A one-off label error, but on a security surface |
| **9** | **H-10** | Where the two dead letters live. It costs whoever operates a round of questions, not a wrong decision |
| **10** | **H-09** | Label drift between levels. Cheap to fix, and fixing it is what prevents H-01 from coming back |
| **11** | **H-11** | The deployment level, neither drawn nor excluded. Documentation debt, with no misled reader |
