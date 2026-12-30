# API contract

The OpenAPI contract **is generated from the code**. There is no file to
maintain: springdoc builds it from the controller mappings, the DTO types,
their Bean Validation annotations and the `@Operation` / `@Schema` annotations
that describe them.

| Resource | URL | Status |
|---|---|---|
| Document (JSON) | `GET /v3/api-docs` | Off by default (`API_DOCS_ENABLED`) |
| Document (YAML) | `GET /v3/api-docs.yaml` | Same |
| Swagger UI | `GET /swagger-ui/index.html` | Off by default (`SWAGGER_UI_ENABLED`) |

```bash
curl http://localhost:8080/v3/api-docs.yaml
```

## Why they are turned off instead of asking for a token

The document is the complete map of the API: which routes exist, which fields each
one accepts and which bounds each field has. Publishing it openly saves half the work
for anyone probing the API. Swagger UI is even worse, because it also **executes real
requests** from the browser. So they have to be closed — the question is how.

**Asking for a token does not work: it breaks them.** A browser navigation request
cannot carry an `Authorization` header, so the 401 would arrive *before* the screen
where you click *Authorize* exists; and the UI fetches the document over XHR without
credentials, so it would end up in «Failed to load API definition». The result is a UI
that cannot be used, with a false sense of being protected.

**The control is the switch.** `springdoc.api-docs.enabled` and
`springdoc.swagger-ui.enabled` are `false` by default: in production these
endpoints do not exist —they answer 404— and there is no authorization rule to get
right. They are turned on locally and in sandbox (`API_DOCS_ENABLED=true`,
`SWAGGER_UI_ENABLED=true`), and there they are served without credentials, which is the
only way they can be used.

**What the UI executes stays closed.** The *Try it out* button hits `/v1/**` like
any other client: without a Bearer token loaded in *Authorize*, the response is 401.
The UI being reachable does not open the API, and `ReservationApiIT` verifies it.

The document partners read does not come from the runtime either: it comes from the
versioned file [`openapi.yaml`](openapi.yaml), which is regenerated from the code with
one command.

## Regenerating the versioned file

```bash
./mvnw test -Dtest=OpenApiDocumentDumpTest -Dopenapi.dump=true
```

Before, you had to start the application, point a `curl` at it and convert the result
from OpenAPI 3.1 to 3.0 by hand. The conversion is no longer needed:
`springdoc.api-docs.version` is pinned to `openapi_3_0`, so the file is
written as it comes out and the runtime and the published copy can no longer say
different things.

`OpenApiContractTest`, which does run on every build, verifies that the generated
document and the code do not drift apart: it compares the operations against the
registered routes in both directions and the status codes against the ones the
adapter actually returns.

The metadata the code cannot infer —title, version, license, the
explanation of idempotency and concurrency— lives in
[`OpenApiConfiguration`](../../src/main/java/com/twa/reservations/infrastructure/config/OpenApiConfiguration.java).

## Which host Swagger UI executes against

Against the host it is being viewed from. The document does not declare a
fixed list of `servers`: without one, springdoc fills one in with the origin of the
request, so in development *Try it out* hits
`http://localhost:8080` and in any deployment, that deployment.

This is deliberate. Swagger UI executes against the **first** server in the document,
so a list headed by production turns the "Try it
out" button in the local environment into real requests against production. And the
other way around, putting `localhost` first would break the published documentation.

An environment that needs to publish its list of servers declares it through
configuration, without touching code (there is a commented-out example in
[`application.yml`](../../src/main/resources/application.yml)):

```yaml
springdoc:
  open-api:
    servers:
      - url: https://api.twa.example
        description: Production
```

## What you need to know before touching it

Generating the documentation removes the risk of the file going stale, but
leaves another one in its place: **what is generated is only as good as the annotations**.
An endpoint without `@Operation` still shows up, empty. A status code that the
`@RestControllerAdvice` returns but nobody declared shows up nowhere.
None of that breaks the build on its own.

That is why `OpenApiContractTest` compares the document against three sources that are
not the annotations:

| Check | What it detects |
|---|---|
| Document operations ↔ routes registered in Spring | An undocumented endpoint, or one documented but not implemented |
| Declared status codes ↔ the ones `ReservationControllerTest` exercises | A 409 the API returns and the document does not mention |
| `Problem` schema ↔ the body of a real error | The error schema and what goes over the wire drifting apart |
| List query parameters, one by one | The parameter object being documented as an unexpanded blob |
| `operationId` per operation | Ambiguous names in generated clients |
| `minItems` of required collections | The document allowing empty lists that the API rejects with 400 |
| The declared server is the host that requested the document | *Try it out* pointing to production from the local environment |

Neither of the last cases is hypothetical:

- The list endpoint receives a `@ModelAttribute`, and without `@ParameterObject` springdoc
  documents it as a single parameter called `params` of type object. The
  document passes any OpenAPI validation and is, still, useless.
- With `@NotEmpty` alone, required collections are documented as
  `minItems: 0`: the document says a reservation without passengers is valid
  when the API rejects it with 400. The minimum has to be declared in
  `@Size(min = 1, ...)`, because the generator derives `minItems` from the
  validation constraints and overrides whatever `@ArraySchema` says.

## About the error schema

Error responses are Spring `ProblemDetail` (RFC 7807), which stores
extensions in a map: documenting it directly would give a schema without
properties. That is why
[`ApiProblem`](../../src/main/java/com/twa/reservations/infrastructure/adapter/in/rest/dto/ApiProblem.java)
exists, a record that is never serialized and only serves to give the generator
something concrete to describe. The test against a real error verifies that it
matches what actually goes out.

## History

The contract was designed first, by hand, in step
[`06-openapi-contract.md`](../prompts/06-openapi-contract.md); the endpoints were
implemented against it in
[`07-inbound-rest-adapter.md`](../prompts/07-inbound-rest-adapter.md). The
next step replaced the hand-written file with dynamic generation
with springdoc. The earlier design was not lost: the descriptions, examples and
status codes the YAML had now live in the annotations.
