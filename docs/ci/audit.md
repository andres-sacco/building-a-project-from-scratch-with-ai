# Pipeline audit

> Output of step [25 — Pipeline audit](../prompts/25-pipeline-audit.md).
> Inputs: the [workflow from step 24](../../.github/workflows/ci-cd.yml), the `Dockerfile` from 22
> audited in 23, and the changes the pipeline introduced in `pom.xml`.

This audit covers the two things the original requirements asks for: the workflow as written and its actual
behavior when it runs. All references to `L<n>` are lines of
`.github/workflows/ci-cd.yml` unless they say `pom.xml`.

**Four numbers that come from measuring, not reading, and that shape everything that follows:**

- **`main` is not protected and the workflow has never run.** `protected = false`, zero rulesets,
  `total_count = 0` runs. The two gates the file declares as *required status checks*
  (L26-27, L320-321, L440-441) stop absolutely nothing, and none of the timing figures the
  workflow states in its comments has ever been measured.
- **Coverage is measured correctly: 89.8% of lines.** Versus 67.2% measuring only the unit tests.
  The two JaCoCo agents and the `merge` in the pom work: that is **22.6 points** a badly built
  pipeline would have lost. It is the only one of the three new numbers that tells the truth today.
- **The security summary does not tell "clean" from "empty".** With a report of zero
  dependencies it prints `✅ … none with known vulnerabilities`.
- **Two files the pipeline needs are not under version control.** `owasp-suppressions.xml` and
  `scripts/ci-security-summary.py` show up as `??` in `git status`: the CI checkout will not have
  them, and the security job cannot end green or red for a security reason.

Contents:

- §1 [Findings table](#1-findings-table)
- §2 [How to detect each one](#2-how-to-detect-each-one)
- §3 [Timing measurements](#3-timing-measurements)
- §4 [Artifact traceability](#4-artifact-traceability)
- §5 [Actual state of each gate](#5-actual-state-of-each-gate)
- §6 [Proposed mitigation](#6-proposed-mitigation)
- §7 [What was verified and is fine](#7-what-was-verified-and-is-fine)
- §8 [Accepted limitations](#8-accepted-limitations)
- §9 [Remediation order](#9-remediation-order)

---

## 1. Findings table

| # | Finding | Category | Evidence | Impact | Severity |
|---|---|---|---|---|---|
| **H1** | No gate stops anything: `main` is not protected, there are no required status checks and the workflow has never run | gates | `GET /repos/.../branches/main` → `protected = false`; `GET /repos/.../rulesets` → `[]`; `GET /repos/.../actions/runs` → `total_count = 0`. Against L26-27, L320-321, L440-441 | The quality gate and `failBuildOnCVSS` do not block publishing (a stated decision) **nor the merge** (missing configuration): they stop nothing anywhere. Worse: without branch protection, code without a single executed test gets into `main` through a direct push | **Critical** |
| **H2** | The pipeline references two files that are not under version control | tests | `git ls-files --error-unmatch owasp-suppressions.xml` and `… scripts/ci-security-summary.py` fail; they are consumed by `pom.xml:650` and L515. Measured: `python3 scripts/DOES-NOT-EXIST.py` → exit 2 | On the first clean checkout the summary step (`always()`, L514-515) exits 2 and leaves `security-scan` red on every run, because of a missing file and not because of a CVE. The security gate is unusable from day one | **High** |
| **H3** | The Testcontainers image pre-pull discards the exit code | tests | L260-263: `docker pull … & docker pull … & wait`. Measured: `bash -e -c '( exit 7 ) & wait'` → `wait` returns **0**, the step stays green | A failed `docker pull` (Docker Hub rate limit, moved tag) goes unnoticed and shows up minutes later as a Testcontainers startup timeout: exactly the intermittent failure the comment in L256-259 says it prevents, and the one people answer with "rerun" | **High** |
| **H4** | The security summary reports green when nothing was scanned | metrics | Measured: `ci-security-summary.py` with `{"dependencies": []}` → `## ✅ Dependency security / 0 dependencies analyzed, none with known vulnerabilities.`, exit 0 (`scripts/ci-security-summary.py:116-119`) | A scan that did not resolve the tree produces the same panel as a clean scan. It is the number someone quotes in a meeting to say there are no vulnerabilities | **High** |
| **H5** | The sensitive data gate exits 0 when it has nothing to check | gates | `scripts/pii-log-gate.sh:43-52`. Measured: empty directory → `exit 0`; nonexistent directory → `exit 0` | `./mvnw verify -DskipTests`, or removing `redirectTestOutputToFile` from the pom, turns the gate off **in green**. A gate that can be disabled without leaving a trace is not a gate | **High** |
| **H6** | The caches are invalidated incorrectly and overwrite each other | time | L479: `key: nvd-${{ runner.os }}-${{ github.run_id }}` — `run_id` is unique per run, so the primary key **never** hits. The comment in L470-475 says the key "carries the date of the day". Also, the cached path (L478, inside `~/.m2/repository`) overlaps with the `setup-java` cache (L459-463) | The NVD cache writes a new multi-gigabyte entry on **every** run, the Maven cache drags the NVD database inside it, and both compete for the 10 GB quota with the buildx `type=gha` cache (L659-660, ~500 MB `mode=max`). Mutual eviction turns "cached" into "cold" without warning | **High** |
| **H7** | `security-scan` is not skipped on a PR from a fork: it fails | secrets | L442-449: the job has no `if:`, unlike `sonar` (L331-333). Without secrets, `NVD_API_KEY` arrives empty and the job dies in L494-497 | The external PR gets a red check its author cannot fix. The asymmetry with `sonar`, which does skip cleanly, shows it is an oversight and not a decision | **Medium** |
| **H8** | Of the three image tags, two are mutable | versioning | L653-666 tags `sha-<12>`, `${POM_VERSION}` and `main`. `POM_VERSION` is **`0.0.1-SNAPSHOT`** (verified against `pom.xml`) and never changes | The comment in L626-630 is proud of not publishing `latest`, but `0.0.1-SNAPSHOT` is functionally `latest`: it is repointed on every push to `main`. Only `sha-<12>` answers which commit an artifact came from | **Medium** |
| **H9** | When the PII gate fails, the run panel says everything went fine | pipeline observability | `pii-log-gate.sh:97` exits 1 without writing to `$GITHUB_STEP_SUMMARY` or emitting `::error::`. The next step (L274-276, `always()`) writes — measured on the real run — `## ✅ Tests — 803 executed, 0 failures, 0 errors` | Red job, green panel and no annotation. The real reason is buried in the log of a build with 798 tests. This is exactly how people stop reading a pipeline | **Medium** |
| **H10** | A failure on `main` reaches nobody | pipeline observability | There is no notification step in the 704 lines of the file; and since `main` is not protected (H1), there is no PR where the red check would be visible either | The only warning is GitHub's default email to the commit author. A broken `main` can stay broken without the team noticing | **Medium** |
| **H11** | Every commit on a branch with an open PR runs the pipeline twice | time | `on.push.branches` includes the work branches pattern (L52-55) and `on.pull_request` targets `main` (L68-70). The `concurrency` group includes `github.ref` (L79), and `refs/heads/<work-branch>` ≠ `refs/pull/N/merge`: they are not merged | `unit`, `integration`, `sonar` and `security-scan` run twice per commit — including the job with a 30-minute timeout. It doubles runner minutes and queue contention exactly when the author is iterating | **Medium-low** |
| **H12** | The actions are pinned by SHA but nothing will ever update them | workflow dependencies | All 17 `uses:` references are pinned and the 7 distinct ones resolve to the tag stated in the comment (verified against the GitHub API, 17/17 OK). But `.github/` contains only `workflows/`: there is no `dependabot.yml` or `renovate.json` | A pin without an update mechanism is a freeze: the fix for a vulnerability in `actions/checkout` never arrives. The risk is inverted, not removed | **Low** |
| **H13** | The Dockerfile source `LABEL` points to another repository | versioning | `Dockerfile:279`: `org.opencontainers.image.source="https://github.com/andres-sacco/building-a-project-from-scratch-with-ai"`. In the pipeline it is overridden by the CLI `--label` (verified on the built image: it shows `andres-sacco/building-a-project-from-scratch-with-ai`) | Correct traceability depends on the build going through the workflow. A manual `docker build` produces an image that declares a false source, and on ghcr.io that label is what ties the package to the repository | **Low** |
| **H14** | The test count in the summary includes skipped tests | metrics | `scripts/ci-test-summary.py:130-131` adds up the `<testcase>` elements without subtracting `skipped`. Measured on the real run: the panel says `803 executed … 5 skipped`; Maven prints `650` + `148` = **798** executed | It shows them separately, so it hides nothing, but the big number — the one people quote — is not the number of tests that ran | **Low** |

---

## 2. How to detect each one

All checks run with the repository, Docker and the free tier of GitHub, SonarQube Cloud
and the NVD. The ones marked **[executed]** were already run in this audit and their result is in §1.

| # | Concrete check | If it is fine | If it is wrong |
|---|---|---|---|
| H1 | `curl -s https://api.github.com/repos/andres-sacco/building-a-project-from-scratch-with-ai/branches/main \| jq .protected` and, with a token, `gh api repos/:owner/:repo/branches/main/protection/required_status_checks`. Then: open a PR that lowers the coverage of a new file and see whether the merge button is blocked **[executed]** | `protected: true` and the four checks listed as required; the merge is blocked | `protected: false`, `[]` in rulesets, the merge available with red checks — **what was observed** |
| H2 | `git stash -u && git clone . /tmp/clean && cd /tmp/clean && ls owasp-suppressions.xml scripts/ci-security-summary.py`; then run the summary step exactly as L515 invokes it **[executed]** | Both files exist in the clone and the step exits 0 | `No such file`; the step exits 2 and the job turns red — **what was observed** |
| H3 | `bash -e -c '( exit 7 ) & ( exit 0 ) & wait; echo "still alive: $?"'` **[executed]**. In CI: temporarily change a pre-pull tag to one that does not exist (`postgres:99-doesnotexist`) and push | The step fails immediately with "manifest unknown" | The step stays green and the job dies ~10 min later with a Testcontainers timeout — **what was observed** |
| H4 | `echo '{"dependencies": []}' > /tmp/r.json && python3 scripts/ci-security-summary.py /tmp/r.json` **[executed]** | The summary shows that nothing was scanned and the step flags it as an anomaly | `## ✅ … 0 dependencies analyzed, none with known vulnerabilities.` — **what was observed** |
| H4 (end to end) | Add `commons-collections:commons-collections:3.2.1` (CVE-2015-6420, CVSS 9.8) to `pom.xml`, push and look at `security-scan` | The job turns red and the panel names the dependency, the CVE and the score | The job stays green, or fails because of the missing suppressions file (H2) before evaluating anything |
| H5 | `sh scripts/pii-log-gate.sh /tmp/empty` and `./mvnw verify -DskipTests` **[the first one executed]** | The gate tells "I checked and found nothing" from "I had nothing to check" and fails in the second case | `exit 0` in both: the gate turns off without leaving a trace — **what was observed** |
| H5 (mutation) | Add a `log.info("email: juan.perez@example.com")` on a path the suite exercises and run `./mvnw verify` | The gate fails and names the `email` pattern and the line | The build stays green |
| H6 | Run the pipeline three times in a row and list `gh cache list --limit 50`; compare the size of the `setup-java` entry in the first `security-scan` run with the one from the `unit` job | A single `nvd-…` entry that is renewed daily; the Maven entry is around 400 MB in every job | Three different `nvd-…` entries; the Maven entry of the security job weighs gigabytes; the buildx `type=gha` cache disappears through eviction and the image build takes ~3 min again |
| H7 | Open a PR from a fork and look at the job matrix and its logs | `security-scan` is skipped cleanly, just like `sonar`; no job reaches a secret | `security-scan` red with "The NVD_API_KEY secret is missing" |
| H8 | After two pushes to `main`: `docker buildx imagetools inspect ghcr.io/andres-sacco/flight-reservations:0.0.1-SNAPSHOT --format '{{.Manifest.Digest}}'` before and after | The digest tied to a version tag does not change between different releases | The same digest changed: the "semantic version" is a mutable pointer |
| H9 | Deliberately add the `log.info` with the email from the H5 check, push, and open **only** the run's *Summary* tab, without opening the log | The panel says the PII gate failed and which pattern matched | The panel says `✅ Tests — 803 executed, 0 failures` and the job is red — **measured locally** |
| H9 (guardians) | Break a `HexagonalArchitectureTest` rule (import `org.springframework` from the domain) and look only at the panel **[verified by reading `ci-test-summary.py:133-145`]** | The guardian appears at the very top, with the full message and an `::error::` annotation | — this path works; see §7 |
| H10 | Break a test, push to `main`, and wait without looking at GitHub | A warning arrives through the team channel | Nothing arrives except the default email to the commit author |
| H11 | Open a PR from a work branch and count the runs triggered by a single `git push` | One run per commit | Two: one for `push` and another for `pull_request`, with the four jobs duplicated |
| H12 | `ls .github/dependabot.yml renovate.json` **[executed]**; and compare the pinned SHA of `actions/checkout` with the latest `v5` published three months from now | The configuration exists and there are automatic PRs that move the SHAs | Neither exists: the SHAs stay where they are forever — **what was observed** |
| H13 | `docker build -t test . && docker image inspect test --format '{{index .Config.Labels "org.opencontainers.image.source"}}'` **[executed, with the CLI `--label`]** | The label points to this repository with or without the pipeline | Without the CLI `--label`, it points to `github.com/andres-sacco/building-a-project-from-scratch-with-ai` |
| H14 | `./mvnw verify \| grep "Tests run:"` against the header of `ci-test-summary.py` **[executed]** | Both numbers match | `798` versus `803` — **what was observed** |

---

## 3. Timing measurements

**The stated budget was never checked against anything: the workflow has zero runs**
(`total_count = 0`). The figures in its comments are desk estimates. What follows separates
what was measured from what was stated instead of mixing them.

The measurements were taken on this machine, not on a GitHub runner: `ubuntu-24.04` has 4 shared
vCPUs and these numbers are a **floor**, not a prediction. They serve their purpose: to set the
order of magnitude of each stage and to leave a baseline to compare against the first
real run.

| Stage | Cold (CI) | Cached (CI) | Stated budget | Measured locally (warm) |
|---|---|---|---|---|
| `unit` → `./mvnw test` (650 tests) | not measured | not measured | "~2 minutes" (L115) | **11.1 s** |
| `unit` → regenerate and compare the OpenAPI contract | not measured | not measured | not stated | **5.2 s** |
| `unit` → restore the Maven cache | not measured | not measured | ~90 s cold / ~15 s warm (L140-141) | n/a |
| `integration` → `./mvnw verify` (798 tests + PII + JaCoCo) | not measured | not measured | "~4 minutes" (L115, L292) | **46.4 s** |
| `integration` → Postgres and RabbitMQ pre-pull | not measured | not measured | "a few seconds" (L234) | already in local cache |
| `sonar` → analysis + quality gate wait | not measured | not measured | 30-90 s wait (L413) + ~20 s of analyzer (L362) | **not measurable** without `SONAR_TOKEN` |
| `security-scan` → `dependency-check:check` | not measured | not measured | full database the first time (30 min timeout, L445-447); "~2 minutes" afterwards | **not measurable** without `NVD_API_KEY` |
| `image` → `docker buildx build` | not measured | not measured | "~2:50 cold to ~40 s" with cache (L650) | **2 m 58 s** without layer cache — matches the stated cold figure |
| **Full path `push` → `main`** | **not measured** | **not measured** | implicit: `max(unit, integration) + image` ≈ 6 min | — |

Three observations about time that do not depend on measuring in CI:

1. **The critical path is well designed.** `security-scan` starts at `t=0` with no `needs`, `image` and
   `sonar` run in parallel, and `sonar` reuses the classes compiled by `integration` instead of
   recompiling (L289-313). The topology is not the problem.
2. **H6 eats the benefit.** With the caches evicting each other, "cached" tends toward "cold"
   run after run, and the only symptom is that the pipeline slowly gets slower.
3. **H11 doubles everything.** With an open PR, the real budget per commit is twice the
   stated one, including the job with a 30-minute timeout.

---

## 4. Artifact traceability

**Which image was published: none.** The workflow records `total_count = 0` runs, so the
`docker buildx build --push` in L665-669 never ran. There is no digest to resolve and no
OCI tags to check against a commit: the chain between artifact and commit cannot be
verified yet because it does not exist yet.

What was verified is that **the mechanism works**, by reproducing locally the exact
arguments of the build step (L651-669) without `--push`:

| What | How it is checked | Result obtained |
|---|---|---|
| The build reproduces what the pipeline does | `docker buildx build --file Dockerfile --label org.opencontainers.image.revision=$(git rev-parse HEAD) … --provenance=false --metadata-file /tmp/m.json .` | `EXIT=0` in 2 m 58 s |
| The digest comes from the push and not from a later query | `jq -r '."containerimage.digest"' /tmp/m.json` | `sha256:27f9f3f88934162ddd48560acdf92aa3337bb5fa555fa7546a1a69cb2ac7dcb4` — the key exists and the mechanism in L685-687 is valid |
| **Image → commit** | `docker image inspect <img> --format '{{index .Config.Labels "org.opencontainers.image.revision"}}'` | `29d0322526b5ecf11d063858d2bc4bae35ca50a1` = `git rev-parse HEAD`. ✅ |
| The source label is correct despite the one in the Dockerfile | `docker image inspect <img> --format '{{index .Config.Labels "org.opencontainers.image.source"}}'` | `https://github.com/andres-sacco/building-a-project-from-scratch-with-ai` — the CLI `--label` overrides the Dockerfile `LABEL`, as the comment in L632-637 claims. ✅ (but see H13) |
| **Commit → image** | `docker buildx imagetools inspect ghcr.io/andres-sacco/flight-reservations:sha-$(git rev-parse --short=12 HEAD)` | **not verifiable**: nothing published |
| The reference to consume is immutable | `docker buildx imagetools inspect <repo>@<digest>` | The digest works by construction; the problem is that **two of the three published tags are mutable** (H8) |

Conclusion for the scope set by the original requirements — *"be able to state that the published image came
from a commit whose tests passed, and prove which commit it came from"*:

- **"It came from a commit whose tests passed": yes, by construction.** `image` declares
  `needs: [unit, integration]` (L540) and in Actions a job with `needs` does not start if any of them failed.
  There is no `continue-on-error` in the file. This half is well solved.
- **"Prove which commit it came from": yes, through `revision` and the `sha-<12>` tag.** Verified on
  the built image. The contamination is that two mutable pointers are published next to that tag,
  one of them disguised as a semantic version.

---

## 5. Actual state of each gate

| Control | Can it turn the run red? | What exactly does it stop? | How it was checked |
|---|---|---|---|
| Unit tests (650) | **Yes** | It stops `image` and `sonar` through `needs` (L540, L324). **It does not stop the merge** (H1) or a direct push to `main` | `./mvnw test` executed: 650 tests, `BUILD SUCCESS`; `needs` read in L540 |
| Integration tests (148, Testcontainers) | **Yes** | Same. They really run: the pipeline uses `verify`, not `test` (L272) | `./mvnw verify` executed: `Tests run: 148` from failsafe on top of the 650 from surefire |
| `HexagonalArchitectureTest` (ArchUnit) | **Yes** | It is in surefire, runs in `unit`, and its failure is highlighted at the top of the panel with `::error::` | Executed as part of the 650 (`Hexagonal architecture`, 18 tests); special handling in `ci-test-summary.py:45-53,133-145` |
| `OpenApiContractTest` | **Yes** | Same | Executed as part of the 650; same special handling |
| Drift of `docs/api/openapi.yaml` | **Yes** | It fails the `unit` job, with the fix command in the panel (L170-193) | **Mutation test**: the file was tampered with in the git index, the step was run as is, and `git diff --quiet` detected the drift. The gate works |
| Sensitive data gate (PII) | **Yes, but it turns itself off** | It fails `integration` when it finds a pattern. It exits **0** if there is no captured output (H5), and its reason does not reach the panel (H9) | Executed: `pii-gate: checking 39 file(s), 1343 line(s) of our own… no matches`. And `sh pii-log-gate.sh /tmp/empty` → exit 0 |
| Coverage (JaCoCo, unit + integration) | It is not a gate by itself | It feeds the Sonar quality gate | Measured: **89.8%** of lines merged vs **67.2%** unit tests only. It works |
| SonarQube Cloud quality gate | **Yes, in principle** (`-Dsonar.qualitygate.wait=true`, L415) | **Nothing.** It does not block `image` (a stated decision) and it does not block the merge (H1) | Flag read in L415; absence of branch protection verified through the API. It has never run |
| OWASP Dependency-Check | **Not today**: it fails earlier because of H2 | **Nothing.** Same case as Sonar, plus the missing file | `failBuildOnCVSS=7` in `pom.xml:648`; `owasp-suppressions.xml` not versioned; the summary step exits 2 |
| Publishing only from `main` | **Yes** | `if` on the login step (L600) and conditional `--push` (L665-666) | Read; consistent in all three places (job `if` in L541-543, login, and build) |

---

## 6. Proposed mitigation

| # | Mitigation |
|---|---|
| **H1** | Protect `main` with a ruleset: the four jobs as required status checks, mandatory PR and direct push forbidden. Until that exists, no other fix in this list changes anything in practice. |
| **H2** | `git add owasp-suppressions.xml scripts/ci-security-summary.py` and commit. Then, a check in the workflow itself that verifies that what it is about to invoke exists before invoking it. |
| **H3** | Store the PIDs and run `wait $pid` for each one, or just use two sequential `docker pull` commands: the parallelism saves seconds and costs the failure detection. |
| **H4** | Make the summary fail — or at least flag an anomaly — when the report contains zero dependencies: a Spring Boot project resolves more than a hundred, and a plausibility floor turns "I scanned nothing" into red instead of ✅. |
| **H5** | Invert the default: with no output files to check, the gate fails and says why. Turning the gate off has to require an explicit, visible change, not an omission. |
| **H6** | NVD cache key with the date (`nvd-${{ runner.os }}-${{ steps.date.outputs.today }}`), which is what the comment already describes; and move the data directory out of `~/.m2/repository` (the plugin's `<dataDirectory>`) so the two caches stop overlapping. |
| **H7** | Give `security-scan` the same `if` that `sonar` has (L331-333): skip cleanly on PRs from forks instead of dying because of a secret GitHub will never provide. |
| **H8** | Publish a version tag only when there is a real version (a git tag), and do not derive it from a pom `-SNAPSHOT` that never changes. In the meantime, keep the digest as the recommended reference in the panel — as it already is (L699-703). |
| **H9** | Make `pii-log-gate.sh` write its finding to `$GITHUB_STEP_SUMMARY` and emit `::error::`, as the two Python scripts already do; and make the test summary not show ✅ when the job is going to end red because of another step. |
| **H10** | An `if: failure() && github.ref == 'refs/heads/main'` step that notifies the team channel with the link to the run and the name of the job that failed. |
| **H11** | Restrict the `push` trigger to `main` and let work branches be covered by the `pull_request` event; or unify the `concurrency` group by PR number when there is one. |
| **H12** | Add `.github/dependabot.yml` with `package-ecosystem: github-actions`: it keeps the SHAs pinned and opens the PR that moves them, which is what makes pinning sustainable. |
| **H13** | Fix the Dockerfile `LABEL` so it points to this repository, and keep the pipeline `--label` as a reinforcement and not as the only line of defense. |
| **H14** | Subtract the `skipped` tests from the total in the header, or use the title "cases" instead of "executed". |

---

## 7. What was verified and is fine

A report that only lists what fails does not tell what was looked at. This was tested and came out fine:

- **Coverage measures what it says it measures.** The two JaCoCo agents, the `merge` and the single report
  work (`pom.xml:546-606`). Measured with the JaCoCo CLI on the three `.exec` files of a real
  run: unit 67.2% of lines, integration 75.0%, **merged 89.8%**. The 22.6 points of
  difference are exactly what would have been lost by measuring a single phase.
- **It runs `verify`, not `test`.** The 148 integration tests run (`Tests run: 148` from
  failsafe), and `sonar.junit.reportPaths` names both report directories (`pom.xml:113`), so
  the count Sonar will see includes both.
- **The OpenAPI contract drift gate is not decorative.** `OpenApiDocumentDumpTest` exists,
  it is correctly conditioned with `@EnabledIfSystemProperty(named = "openapi.dump")`, the
  header it writes has no timestamp — so it does not produce spurious diffs — and the mutation
  test confirmed that it detects an outdated versioned contract.
- **The 17 action references are pinned by SHA and the 7 distinct SHAs are correct.**
  Verified one by one against `api.github.com/repos/<action>/git/ref/tags/<tag>`: 17/17 match
  the tag stated in the comment next to them. No action is referenced by branch or by a mutable tag.
- **No secrets are exposed.** No plain-text value in the YAML; `SONAR_TOKEN` and
  `NVD_API_KEY` come in through `env` and are not interpolated in `run` or passed with `-D` (L379-390, L484-490,
  `pom.xml:660`); `docker login` uses `--password-stdin` (L607); there is no `set -x` or any `echo` of
  a secret; `.env` is not versioned (`.gitignore:3-5`) and `.dockerignore` excludes it from the
  image (`.dockerignore:27-28`). The uploaded artifacts are test XML files, `target/classes` and
  the dependency report: none of them carries configuration with credentials.
- **No error is swallowed by configuration.** Zero `continue-on-error` in the 704 lines, and all six
  `if: always()` are on reporting or artifact upload steps, which is where they
  belong. The only exit code that gets lost is lost by a `wait` (H3), not by an `if`.
- **The token permissions are scoped.** `permissions: contents: read` at workflow level (L86-87)
  and repeated per job; `packages: write` appears only once, in `image` (L556), which is the only
  job that publishes.
- **A PR from a fork does not reach the secrets.** GitHub guarantees it, and besides, `sonar` is
  explicitly skipped (L331-333) and the registry login is conditioned to a `push` on `main` (L600).
  The exception is `security-scan` (H7).
- **The two guardians get highlighted treatment in the panel.** `ci-test-summary.py:45-53,133-145`
  puts them at the top of the summary, with the full message and an `::error::` annotation. The path
  "break a guardian and read the reason without opening the log" works; the one that does not work is
  the PII gate (H9).
- **The test summary counts `@Nested` tests correctly.** It adds up the `<testcase>` elements instead of reading
  the root attribute, which in this repository would leave 208 cases out of the report.

---

## 8. Accepted limitations

These are not findings: they are decisions, and they are documented where they are made.

| Limitation | Why it is not a finding |
|---|---|
| The `*IT` tests do not run inside the `docker build` (`-DskipTests`, `Dockerfile:68,87`) | Decision from step 22, audited in 23. The 148 tests run in the `integration` job on the same commit, and `image` does not start if that job failed. The image still comes from a tested commit |
| `sonar` and `security-scan` do not block publishing the image (L18-31, L437-441) | A stated and reasonable decision: an outage of sonarcloud.io or the NVD should not prevent publishing an artifact whose tests passed. **It stops being a limitation and becomes H1 only because they do not block the merge either**: if they were declared as required status checks, this row would stand on its own |
| `sonar` is skipped on PRs from forks (L325-333) | Correct and well explained: GitHub does not provide secrets to a fork, and a meaningless 401 is worse than a skipped job. The analysis happens anyway on merge |
| `skipTestScope` at its default (`pom.xml:616-621`) | A CVE in Testcontainers or JUnit does not get into the image. Flagging them red would be noise, and noise is the real way a security gate breaks |
| The pipeline does not deploy | Explicit scope of step 24: it ends at the published image |
| `packages: write` reaches every step of `image`, including `docker/setup-buildx-action` | Inherent to the per-job permission model of Actions. It is mitigated by what is already done: the permission is the minimum, the action is pinned by SHA, and the login only happens on a `push` to `main` |
| `--provenance=false` (L639-644) | A decision with a stated cost: there is no SLSA attestation, in exchange for the published digest being the image's and not an OCI index's. It is the right choice for this pipeline's traceability goal |
| Runs on `main` are not canceled (L76-80) | Deliberate: killing a run in the middle of a push to the registry leaves a tag pointing to an incomplete image |
| `MAVEN_ARGS` is applied twice | Maven 3.9.9 honors the environment variable on its own (verified: `MAVEN_ARGS='--nonexistent-flag' ./mvnw -v` → `Unrecognized option`), and the workflow also interpolates it in every `run`. With `-B -ntp --errors` it is idempotent and changes nothing; it is worth knowing before putting a flag there that is not |

---

## 9. Remediation order

The criterion, in this order: **first what makes everything else useful**, then **what
produces a green that lies**, then **what breaks trust in the pipeline** and finally
**what costs time or tidiness**. A fixed gate that stops nothing still stops nothing,
which is why H1 goes first even though it is not a YAML defect; and a badly measured metric goes before a
slow pipeline because the former gets quoted in a meeting.

| Order | Findings | Why here |
|---|---|---|
| **1** | **H1** — protect `main` with required status checks | It is the multiplier: without it, fixing the gates does not change anyone's behavior. It is also the cheapest fix on the list — configuration, not code |
| **2** | **H2** — version the two missing files | Today the security job cannot reach a verdict. One `git add` |
| **3** | **H4, H5** — the two metrics that report green without having measured | They produce the most dangerous signal: a reassuring number nobody will question again. H5 also turns off a personal data gate without leaving a trace |
| **4** | **H3** — the `wait` that discards the failure | A step that cannot fail in a pipeline that boasts about having no `continue-on-error`, and whose symptom — the intermittent failure — is what teaches people to distrust the suite |
| **5** | **H9, H10** — make the reason for a failure readable, and make sure someone finds out | A pipeline whose failures cost four thousand lines of log gets answered with "rerun". That is how it stops being used without anyone turning it off |
| **6** | **H7** — the job that is not skipped on a fork | It breaks external contributions with an error the author cannot fix. One line |
| **7** | **H6, H11** — the caches that evict each other and the double trigger | They degrade slowly: the pipeline gets slow without an event that signals it, and people work around a slow pipeline. It weighs more than it seems, but after what directly lies |
| **8** | **H8, H13** — the mutable tags and the wrong source label | They are paid for during an incident, when it is already too late, but the immutable half of the chain (`sha-<12>` + `revision`) already works |
| **9** | **H12, H14** — the pin without updates and the count with skipped tests | Debt, not present risk. H12 is solved with a ten-line file and is best done together with any other change to the workflow |
