# 29 — C4 diagrams audit: syntax, consistency and fidelity to the system

**Stage:** Review

**Expected output:** Table of findings with risk, evidence, how to detect it and mitigation

---

## Role

Act as an architecture documentation reviewer, focused on the diagrams that draw a system that is not the one that is running.

## Context

The flight reservation system (Java 21 + Spring Boot 3.5, hexagonal architecture, PostgreSQL + Redis + RabbitMQ) has newly generated C4 Context and Container diagrams in Mermaid, and that is the input of this audit together with the system they claim to represent.

**The material to audit:**

- The **two Mermaid blocks** from the previous step, [28 — C4 Context and Container diagrams](28-c4-diagrams-in-mermaid.md), with their elements table and their relationships table.

**What they are checked against, which is what makes this audit different from looking at the drawing:**

- The **code and the configuration**: `compose.yaml` (PostgreSQL 17, Redis 7, RabbitMQ 4, `api-catalog` and its MySQL), `application.yml` (ports `8080` and `9090`, `MESSAGING_ENABLED`, `CACHE_REDIS_ENABLED`, `CATALOG_BASE_URL`, `JWT_JWK_SET_URI`) and the adapters in `infrastructure/adapter/in` and `infrastructure/adapter/out`, which are the real list of where information comes in and goes out.
- The **ADRs** in [`docs/adr/`](../adr/README.md) and the ones written in [26](26-adrs-for-the-decisions.md), audited in [27](27-adrs-audit.md).
- The **messaging topology** in [`docs/messaging/topology.md`](../messaging/topology.md): the `reservations.events` exchange, the four business facts, the wait queue and the two dead letters.
- The **earlier prompts** in this repository, which record what was decided in each step: cache ([09](09-cache-bottlenecks.md), [10](10-cache-implementation.md)), security ([11](11-stride-security-audit.md), [12](12-security-remediation.md)), messaging ([13](13-events-and-queues-topology.md)–[15](15-messaging-implementation.md)), resilience ([16](16-resilience-design.md)–[18](18-resilience-implementation.md)), observability ([19](19-observability-design.md)–[21](21-observability-implementation.md)) and deployment ([22](22-multi-stage-dockerfile.md)–[25](25-pipeline-audit.md)).

## Task

Audit the two diagrams looking for the failures that go unnoticed when you look at a drawing that "makes sense". At a minimum:

1. **Invalid Mermaid syntax**: verify that both blocks render. A diagram that never gets drawn is a text file nobody is going to fix, and the error is usually in a single line.
2. **Elements that do not match what was decided in previous steps**: compare each container, each external system and each relationship against the code and the ADRs. Mark what is in the diagram and not in the system, and what is in the system and not in the diagram.
3. **C1 and C2 contradict each other**: an external system that appears in one and not in the other, a name that changes between levels, a relationship that goes one way in the context diagram and the other way in the container diagram, or an actor that disappears without explanation.
4. **Components mentioned in the text that are missing from the diagram**: go through the elements and relationships tables from the previous step and verify that everything they list is actually drawn, and the other way around.
5. **Unlabeled or mislabeled relationships**: arrows that do not say what travels or over which protocol, or with a protocol that is not the one the code uses.
6. **Wrong direction**: verify against the adapters who calls whom. The relay publishes to the broker and the consumer receives; this system calls the catalog; the IdP's JWKS is queried. An inverted arrow completely changes what is understood about the coupling.
7. **Mixed level of abstraction**: databases or brokers in the context diagram, or packages and classes in the container diagram.
8. **Optional things drawn as mandatory**: Redis and the broker are dependencies the system does not need in order to respond. A diagram that shows them the same way as PostgreSQL lies to the reader about the system's central degradation decision.
9. **System out of date with respect to the diagram**: check whether any recent decision —the container deployment, the reference consumer, the operations endpoints— changed the map and was not reflected.
10. **Readability without context**: verify that someone who does not know the project understands what the system does and who it talks to by reading only the diagram.

For **each finding**, in addition to the problem, define **how to detect it concretely**. For example, and without being limited to this:

- render the code in a Mermaid viewer before considering it valid, and note the exact line of the error if it does not render;
- ask the AI to list in a table the components and relationships that **the diagram actually draws**, and compare that table against the declared elements table and against the code;
- go through `compose.yaml` and the adapters in `infrastructure/adapter/in` and `out` and verify that every input and every output has its arrow;
- compare C1 against C2 element by element, looking for names, roles and directions that do not match;
- review the diagram with someone who did not work on the project and see which questions they need to ask to understand it: each question is a missing label.

## Constraints

- **Only findings with evidence**: each one must cite the line of the Mermaid block and —when the finding is a discrepancy with the system— the file, the property or the ADR that contradicts it. No aesthetic remarks.
- Distinguish **a real failure** from **a deliberate simplification of the level** (C1 not showing the database, for example, is correct and not a finding): the latter is listed separately.
- **A discrepancy between the diagram and the system has maximum severity by default**: a diagram is used to make decisions, and it is the first document a newcomer reads.
- **A diagram that does not render is blocking**, even if its content is correct.
- Prioritize by **how much damage it does to believe the wrong diagram**, not by how easy it is to fix.
- Do not write the corrected diagrams yet: this step identifies and orders.
- The syntax check must be possible with a free Mermaid viewer or with the repository's own rendering, without paid tools.

## Output format

1. **Rendering result** for each block: does it render? | exact error and line if not.
2. **Findings table**: # | finding | category (syntax / missing element / extra element / contradiction between levels / label / direction / level of abstraction / optionality / readability) | where (block and line) | contrary evidence (file, property or ADR) | impact | severity.
3. **Table of components and relationships extracted from the diagram**, compared against the code and against the declared table: element or relationship | is it in the diagram? | is it in the system? | do the name, protocol and direction match?
4. **Detection table**: finding | concrete check that exposes it | expected result if it is right | expected result if it is wrong.
5. **Proposed mitigation** per finding, in one or two lines, without rewriting the diagram.
6. **Deliberate simplifications**, listed separately with the reason why they are not findings.
7. **Suggested correction order**, with the criterion used to order it.
