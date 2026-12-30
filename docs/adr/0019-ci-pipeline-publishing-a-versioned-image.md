# 0019 — CI pipeline that tests, measures and publishes an identifiable image — and does not deploy

- **Status:** Accepted
- **Date:** 2026-09-25
- **Source prompt:** [24 — CI pipeline](../prompts/24-ci-cd-pipeline.md)
- **Audit:** [`docs/ci/audit.md`](../ci/audit.md) ([25](../prompts/25-pipeline-audit.md))
- **Builds the image from:** [0018 — Multi-stage container image](0018-multi-stage-container-image.md)
- **Guarded by:** `.github/workflows/ci-cd.yml`

## Context

There was no workflow at all: there was no `.github/` directory. **Nobody ran the
tests except by hand**, nothing measured coverage, nothing analyzed the code and nothing
checked the dependency tree against known vulnerabilities. The
[Dockerfile](0018-multi-stage-container-image.md) existed since the previous
step and was built by hand.

The suite already had the shape that defines the pipeline's: `./mvnw test` is ~650
tests without Docker and without network, in ~13 s; `./mvnw verify` adds ~148 integration
tests that start PostgreSQL and RabbitMQ with Testcontainers and **do
need Docker**. Two tests guard invariants and are in surefire, that is,
in the short cycle: `HexagonalArchitectureTest` and `OpenApiContractTest`.

And there was a known gap: `OpenApiContractTest` compares the document against
the **code**, not against `docs/api/openapi.yaml`. The file partners read
could fall behind without any test failing.

## Decision

**Six jobs, a graph where nothing is published without green tests, and a scope
that ends at the published artifact.**

```
unit ─────────┬──▶ image   (always builds; publishes only from main)
              │
integration ──┴──▶ sonar   (analysis and quality gate)

lint                     ┐ they wait for nobody
security-scan            ┘ and nobody waits for them
```

1. **The scope excludes deployment, on purpose.** Where and how the
   image runs is another problem, with another lifecycle and other permissions: mixing them
   would make every change in the execution strategy touch the file that
   tests the code. What this pipeline guarantees is that **the published image
   is exactly the one from a commit whose tests passed**, and that you can tell which
   commit it came from.
2. **`image` and `sonar` declare `needs: [unit, integration]`.** A job with
   `needs` does not start if any of the ones it waits for failed: there is no way to publish
   an image from a commit whose tests did not pass.
3. **Not a single `continue-on-error` in the file.** It turns a red step into a
   green job: the graph moves on and the image gets published anyway. A pipeline like that is
   worse than no pipeline, because on top of that it gives a success signal.
4. **Where each gate stops is stated.** The Sonar quality gate and the vulnerability
   threshold do **not** block publication —neither static analysis nor the
   NVD database have any reason to delay an artifact whose 798 tests already passed, and
   an external service outage should not prevent publishing—. They stop things at the
   **pull request**, declared as *required status checks*: that is where a quality or
   security decision is discussed and fixed before it gets into `main`.
5. **The contract gap is closed in the pipeline**: a step regenerates
   `docs/api/openapi.yaml` and fails if `git diff` is not clean, with the diff
   printed in the summary and the fix command next to it
   ([0007](0007-openapi-contract-generated-from-code.md)).
6. **Registry: `ghcr.io`, authenticated with the run's ephemeral `GITHUB_TOKEN`**.
   There is no long-lived credential to create, rotate or revoke, and the
   token dies when the job ends. The only secret in the workflow is
   `SONAR_TOKEN`.
7. **Tagging: `sha-<12>`, the `pom` version and `main`. Never `latest`.** A
   moving tag does not answer the only question that matters during an incident:
   which code is running. And the unambiguous reference is not a tag but
   the **digest**, which is read from the metadata of the push itself —not from a later
   `inspect`, which would resolve a tag again.
8. **Third-party actions are referenced by commit SHA**, not by tag:
   a tag can be repointed by anyone with push access to that repository, and the
   action runs on the same runner as the code. Token permissions are
   declared per job and kept to the minimum (`contents: read` globally; `packages: write`
   only in the one that publishes).
9. **Coverage is measured over both phases.** JaCoCo instruments unit and
   integration tests —it is the integration tests that exercise the adapters against
   real PostgreSQL and RabbitMQ— and Sonar imports it: without a `jacoco.xml` to
   read, the analysis publishes 0.0%, which is worse than publishing nothing because it is a
   number that looks measured.
10. **The vulnerability threshold is `failBuildOnCVSS 7`** and the right way out
    of a false positive is to suppress it **in writing** in
    `owasp-suppressions.xml`, with its reason and its date. The wrong way out is
    raising the number.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Including deployment in the same workflow** | It joins two lifecycles and two sets of permissions: the file that tests the code would end up changing every time the execution strategy changes, and it would need production environment credentials | A defined target environment; and even then, as a separate workflow triggered by the publication |
| **Also publishing `latest`** | During an incident it does not say which code is running, and it gives any consumer a reference that moves under their feet | Nothing; whoever wants a moving pointer has `main`, which at least names the branch |
| **A long-lived PAT for the registry** | A credential someone has to create, store and rotate, and that outlives the run. The ephemeral `GITHUB_TOKEN` does the same without existing afterward | Publishing to a registry other than GitHub's |
| **Docker Hub as the registry** | Its free tier has per-IP pull limits that affect precisely the runners and the environments; `ghcr.io` does not have them for packages of the same repository, and it inherits the visibility and permissions that already exist | An external consumer requiring Docker Hub |
| **Actions referenced by tag (`@v4`)** | A tag can be repointed to another commit, and the action runs on the same runner as the code and the secrets | Nothing; there is a script (`scripts/pin-actions.sh`) to maintain the SHAs |
| **Running the integration tests inside the image build** | They need Docker, and nesting Docker inside the build is a problem we do not need to have | Nothing |
| **Quality gates blocking publication** | An outage of `sonarcloud.io` or the NVD would prevent publishing an already tested artifact. We chose to have them stop things at the pull request, which is where a quality discussion makes sense | A compliance requirement that demands the scan before publishing |
| **A single sequential job** | Simpler and slower: the most frequent failure —a unit test, an ArchUnit rule— would show up after ~4 minutes instead of ~2 | Paid runners where compiling twice costs money |

## Consequences

### Pros

- **An image from a commit whose tests did not pass cannot be published**, and not
  because of discipline: because of the shape of the graph.
- **From a published image you get to the commit** through the `sha-` tag and the
  OCI labels, and from a commit to its image through the digest in the run summary.
- **`docs/api/openapi.yaml` cannot go stale** without turning the pipeline red.
- **There is a coverage number and there is a vulnerability threshold**, both
  measured over what actually goes into the image: resolved dependencies
  —transitive ones included— and both test phases.
- **A pull request from a fork is safe without this file doing anything**: GitHub
  gives it a read-only token with no access to the secrets, and the step that
  publishes does not even run.

### Cons, and accepted

- **The pipeline does not deploy, so deployment is still manual.** It is a
  scope decision, not an oversight, and it means that today there is no automatic
  traceability between a published image and what is running somewhere.
- **A red quality gate does not prevent publishing the image.** It depends on the
  *required status checks* being configured in branch protection, which is
  repository configuration and **does not live in this file**: someone can
  disable them without any commit recording it.
- **Compiling twice** —`unit` and `integration` in parallel— costs runner
  minutes. It is paid because in a public repository they are free and because it shortens the
  time to the first verdict; in a private repository the math has to be redone.
- **The action SHAs have to be maintained by hand.** A pinned SHA does not
  receive security fixes by itself, just like the image base.
- **`dependency-check` depends on the NVD**, which is slow and sometimes fails; without
  `NVD_API_KEY` the initial download takes between thirty and sixty minutes. It is the
  longest job in the file and that is why it starts first.
- **Vulnerability suppressions are a file that ages.** Every
  entry in `owasp-suppressions.xml` is a decision that has to be reviewed, and
  nothing forces anyone to review it.
