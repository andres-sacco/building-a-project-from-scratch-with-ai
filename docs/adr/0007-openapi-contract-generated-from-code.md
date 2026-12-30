# 0007 — The OpenAPI contract is generated from the code and versioned in the repository

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [06 — API contract (OpenAPI 3.0)](../prompts/06-openapi-contract.md)
- **Implemented in:** [07 — Inbound REST adapter](../prompts/07-inbound-rest-adapter.md)
- **Detail:** [`docs/api/README.md`](../api/README.md)
- **Guarded by:** `OpenApiContractTest` (surefire) and the workflow step *"Verify that `docs/api/openapi.yaml` is not stale"*

> Written retroactively on 2026-09-25. The number reflects the order in which the
> decision was made, not the order in which the document was written.

## Context

The API was going to be consumed by our own frontends and potentially by external partners:
it needed a contract that was publishable, stable and did not expose the internal model.
The first OpenAPI document was written by hand, before a single
controller existed.

After implementing the REST adapter there were **two documents**: the hand-written
YAML and what springdoc generated from the code. Nothing guaranteed that
they said the same thing, and in fact they did not — the file declared OpenAPI 3.0.3
because someone had converted it by hand from the 3.1 that springdoc emits by
default. A contract that has to be synchronized by hand is a stale contract;
the only question is since when.

## Decision

**The code is the source of truth for the contract. The publishable file is generated
from it with one command, versioned in `docs/api/openapi.yaml`, and the pipeline
fails if it falls behind.**

1. **springdoc generates it** from the controller mappings, the types
   of the DTOs, their Bean Validation annotations and the `@Operation` / `@Schema`.
   What the code cannot infer —title, version, license, the explanation of
   idempotency and concurrency— lives in `OpenApiConfiguration`, which is
   code too.
2. **The format version is pinned to `openapi_3_0`.** It is not a compatibility
   whim: it is what removes the manual conversion step that made the
   runtime and the published copy say different things.
3. **The versioned file is regenerated with one command**
   (`./mvnw test -Dtest=OpenApiDocumentDumpTest -Dopenapi.dump=true`) and that test
   is **off by default**: a test that writes to the repository cannot
   run on every build.
4. **Two guardians, and they verify different things.** `OpenApiContractTest` compares
   the generated document against the code in both directions —registered routes,
   status codes returned by the `@RestControllerAdvice`, security
   schemes— and runs on every build. The workflow step regenerates the file and
   fails if `git diff` is not clean: that is what prevents
   `docs/api/openapi.yaml` from drifting away from the code without anyone noticing.
5. **The schemas are adapter DTOs, not the aggregate.** `ReservationResponse`,
   `ItineraryRequest` and friends live in `infrastructure.adapter.in.rest.dto` and
   are mapped by hand. The contract can evolve without dragging the model along, which is
   half the reason [0001](0001-hexagonal-architecture-in-a-single-module.md) exists.
6. **The error body is uniform and it is `ProblemDetail` (RFC 7807)** on all five
   operations, without stack traces or internal messages.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Contract-first: the YAML is the source and generates the code** | It is the right option when the contract is negotiated before it is implemented, with several teams at the table. Here the contract is written by the same team that implements it, and the generator adds one more build step and classes nobody can touch. The risk it prevents —the code drifting from the contract— is covered by `OpenApiContractTest` at a much lower cost | An external partner starting to negotiate contract changes before they exist; then the order flips and it pays off |
| **Keeping the YAML by hand and nothing else** | That is what existed, and it was already out of date: different format version, different status codes. A contract without automatic verification is documentation | Nothing |
| **Versioning no file and publishing only `/v3/api-docs`** | It would require the runtime to be up to read the contract, and the endpoint to be exposed in production, which is exactly what [0003](0003-authentication-authorization-and-sensitive-data.md) §5 closed. Besides, there is no diff to review in a pull request | A partner portal that publishes the document from a CI artifact; then the repository file stops being the channel, but it is still the input |
| **Keeping OpenAPI 3.1, the springdoc default** | Several partner tools still cannot read it, and the manual conversion to 3.0 was exactly the origin of the divergence | The tools in the consumers' ecosystem supporting it; the change is one line of `application.yml` and a regeneration |
| **Serializing the domain aggregate directly** | It ties the contract to the model: renaming an internal field breaks every client, and any new domain field is published unintentionally | Nothing |

## Consequences

### Pros

- **The contract cannot go stale without the build saying so.** It is verifiable:
  changing a status code in the `@RestControllerAdvice` without regenerating the
  file turns the `unit` job red, with the diff printed in the workflow
  summary and the fix command next to it.
- **The file has a reviewable diff**, because `writer-with-order-by-keys: true`
  makes two generations from the same code produce identical bytes. A contract
  change is discussed in the pull request where it happens.
- **Changing the shape of a response does not touch the domain.** The `304`s, the
  `X-Correlation-Id` header and `X-Degraded` were added in the adapter without
  `Reservation` noticing.

### Cons, and accepted

- **The contract is written in annotations.** A `@Schema(description = …)` is
  less readable than the YAML it produces, and the description of an operation ends up
  ten lines away from its handler. It is the cost of having a single source.
- **There is a manual step you have to remember to do**, and its safety net is the pipeline.
  Whoever changes the contract and does not regenerate the file finds out in CI, not on their
  machine.
- **springdoc is pinned to the 2.8.x line.** 3.x targets Spring Boot 4 and
  does not start with this parent: the Boot upgrade and the springdoc upgrade become the
  same piece of work.
- **`OpenApiContractTest` does not compare against the published file**, only against the
  code. That gap is covered by the workflow step, which is a pipeline gate and
  not a test: whoever runs `./mvnw verify` on their machine does not see it.
- **The switch for the document and Swagger UI was left defaulting to `true`**
  (`API_DOCS_ENABLED`, `SWAGGER_UI_ENABLED` in `application.yml`), so that
  `compose.yaml` and starting from the IDE work without a `.env`.
  [0003](0003-authentication-authorization-and-sensitive-data.md) §5 and
  [`docs/api/README.md`](../api/README.md) describe the decision —off except
  in local and sandbox—, and the decision does not change: what has to happen is that the
  environment defines the variable. **A deployment that does not define it exposes the full
  map of the API**, and that is the accepted risk, recorded here so that
  whoever operates the deployment knows it.
