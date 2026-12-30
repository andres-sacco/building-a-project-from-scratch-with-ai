# 27 — ADR consistency audit

**Stage:** Review

**Expected output:** Table of findings with risk, evidence, how to detect it and mitigation

---

## Role

Act as an architecture documentation reviewer, focused on the ADRs that say something different from what the system does.

## Context

The flight reservation system (Java 21 + Spring Boot 3.5, hexagonal architecture, PostgreSQL + Redis + RabbitMQ) has a newly completed set of ADRs, and that is the input of this audit together with the code the ADRs claim to describe.

**The material to audit:**

- The ADRs that **already existed** when this work started: [0003](../adr/0003-authentication-authorization-and-sensitive-data.md) (authentication, per-resource authorization and sensitive data), [0004](../adr/0004-asynchronous-messaging-and-broker.md) (events over RabbitMQ with an outbox in PostgreSQL) and [0005](../adr/0005-messaging-delivery-guarantees-and-remediation.md) (idempotency, two dead letters and classified retries).
- The ADRs **written in the previous step**, [26 — ADRs for the project's decisions](26-adrs-for-the-decisions.md): hexagonal architecture, data model, API contract, integration with the external catalog, cache, resilience, observability and deployment.
- The **format and conventions** in [`docs/adr/README.md`](../adr/README.md): Nygard format, sequential four-digit numbering, immutability, and the link to the source prompt.

**What each ADR is checked against, which is what makes this audit different from a reading:**

- The **code**: `HexagonalArchitectureTest` guards the dependency rule, `OpenApiContractTest` guards the contract, the classes in `infrastructure/adapter/out` hold the declared timeouts and retries, and `application.yml` contains the concrete values for cache, outbox, messaging and security.
- The **design and audit documents** that fed the decisions: [`docs/security/threat-model.md`](../security/threat-model.md), [`docs/performance/cache-bottlenecks.md`](../performance/cache-bottlenecks.md), [`docs/messaging/topology.md`](../messaging/topology.md) and [`docs/messaging/audit.md`](../messaging/audit.md).
- The **prompts** in `docs/prompts/`, which record what was asked for and under which constraints.

## Task

Audit the full set of ADRs looking for the failures that go unnoticed in a normal reading. At a minimum:

1. **Contradictory decisions between ADRs**: two documents that state incompatible things about the same topic, without either of them saying that it supersedes the other. Pay special attention to the topics that cut across several ADRs —retries, idempotency, degradation when a dependency is down, handling of sensitive data, what is exposed to the outside— because those are the ones that get decided twice.
2. **ADR that does not reflect what was really decided**: compare each written decision against the code and the configuration. An ADR that declares a value, a mechanism or a guarantee that the code does not implement is worse than not having one, because people believe it.
3. **Vague consequences or consequences unrelated to the decision**: mark every consequence that cannot be verified. "Improves maintainability", "reduces coupling" or "makes testing easier" say nothing unless they point to what can be done now that could not be done before, or what becomes more expensive from now on.
4. **Missing negative consequences**: an ADR that only lists benefits did not document the decision, it sold it. Identify, for each decision, the technical debt or the risk that was accepted and verify that it is written down by name.
5. **Discarded alternatives that are not recorded**: what was evaluated and set aside, why, and under which condition it would be back on the table. Without that, the decision cannot be revisited and someone is going to argue it again from scratch.
6. **Context polluted with the solution**: context sections that already narrate what was decided, instead of the forces that existed before deciding.
7. **Decisions made without an ADR**: go through the code and the configuration looking for significant choices that nobody documented. Every value that someone chose by hand —a TTL, a threshold, a retry limit, a port that is not published, a switch turned off by default— is a candidate.
8. **Superfluous ADRs**: documents that record implementation details instead of architectural decisions, and only add noise to the set.
9. **Broken conventions**: numbering with gaps or duplicates, outdated statuses, broken links, superseded ADRs that are still listed as active, or missing entries in the index.

For **each finding**, in addition to the problem, define **how to detect it concretely**. For example, and without being limited to this:

- compare each ADR against the real decision made in the corresponding step, prompt by prompt;
- ask the AI to audit the consistency across all the ADRs at once, topic by topic, and list the pairs that contradict each other;
- verify that each consequence is concrete and verifiable, pointing to the file, the metric or the test where it is checked;
- confirm that each ADR explicitly lists its discarded alternatives;
- take each numeric value declared in an ADR and look for it in `application.yml` or in the code, checking that it matches;
- verify that the internal links resolve and that the README index has no extra or missing rows.

## Constraints

- **Only findings with evidence**: each one must cite the ADR and the section and —when the finding is a discrepancy with the system— the file, the line or the property that contradicts it. No style remarks.
- Distinguish **a real failure** from **a deliberate decision that is already documented** (an ADR describing a temporary stub, for example, or a decision made because of a free-tier constraint): the latter is listed separately, not as a finding.
- **A discrepancy between an ADR and the code has maximum severity by default**: someone is going to make a decision because they believe the document.
- Prioritize by **how much damage it does to believe the wrong document**, not by how easy it is to fix.
- **Respect immutability**: the mitigation for an incorrect ADR can be a new ADR that supersedes it, or a status correction, but not rewriting the published document as if it had always said something else. When the mitigation is a rewrite, it has to be justified.
- Do not write the corrected ADRs yet: this step identifies and orders.
- Do not invent decisions: if something in the code has no decision behind it but simply ended up that way, say so.

## Output format

1. **Findings table**: # | finding | category (contradiction / discrepancy with the code / vague consequence / missing negative consequence / unrecorded alternative / polluted context / decision without an ADR / superfluous ADR / convention) | ADR and section | contrary evidence (file, line or property) | impact | severity.
2. **Consistency matrix between ADRs**: cross-cutting topic | what each ADR that touches it says | do they match? | which one prevails.
3. **Verification table against the code**: ADR statement | where it is checked | does it hold? | what the code really says.
4. **Decisions without an ADR** found in the code and the configuration, with where they are and why they would deserve one.
5. **Proposed mitigation** per finding, in one or two lines, respecting immutability.
6. **Accepted limitations**, listed separately with the reason why they are not findings.
7. **Suggested correction order**, with the criterion used to order it.
