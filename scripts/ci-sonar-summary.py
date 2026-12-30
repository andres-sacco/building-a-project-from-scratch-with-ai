#!/usr/bin/env python3
"""Checks that the Sonar analysis measured something, and summarizes it in the panel.

    python3 scripts/ci-sonar-summary.py

Reads from the environment: SONAR_PROJECT_KEY, SONAR_HOST_URL, SONAR_TOKEN
(optional for public projects), SONAR_BRANCH or SONAR_PULL_REQUEST, and
REPO_DEFAULT_BRANCH.

WHAT PROBLEM IT SOLVES

'sonar.qualitygate.wait=true' makes the job wait for the quality gate verdict
and fail if it comes out red. That turns the analysis into a real gate... as
long as the gate has something to judge.

The "Sonar way" profile judges NEW CODE. If Sonar cannot work out what is new
(because the branch it analyzed is registered as short-lived against a
baseline that does not exist, or because the analysis arrived degraded) the
result is "0 New Lines of Code" and ALL conditions pass vacuously. The panel
says "Passed", the job goes green, and nobody measured anything.

That already happened in this repository: SonarCloud had 'master' as the main
branch (a branch that does not exist in the repository) and registered 'main'
as a short-lived branch pointing to it. Coverage was uploaded perfectly
(86.3%) and the gate did not evaluate a single line.

A green that means nothing is worse than a red: a red gets fixed.

WHAT IT CHECKS, AND WHY EACH THING

  A. That the analyzed branch is Sonar's main branch, when the repository's
     default branch was analyzed. If it is not, the gate is judging a diff
     against a baseline that may not exist.
  B. That the coverage measure exists. It is the literal check that the
     jacoco.xml arrived: if the artifact did not bring the report, or the path
     in the pom does not match, it shows here.
  C. That the analysis left no warnings. A Sonar warning almost always means
     "I analyzed, but degraded", and a degraded analysis presented as a
     passing gate is exactly the failure mode this script exists to close.

EXIT CODE
0 if the analysis measured what it had to measure; 1 if not. Unlike the other
two summary scripts, THIS ONE DOES FAIL: it is not reporting on a gate that
already ran, it is checking that the gate was a gate.
"""

import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

TIMEOUT = 30

METRICS = [
    "coverage",
    "line_coverage",
    "branch_coverage",
    "ncloc",
    "tests",
    "new_coverage",
    "new_lines",
    "duplicated_lines_density",
]


def fetch(host, path, params, token):
    url = "{}/api/{}?{}".format(host.rstrip("/"), path, urllib.parse.urlencode(params))
    request = urllib.request.Request(url)
    # The token goes in the header, not in the query: a URL ends up in the logs
    # of any proxy in between, and this process runs on a shared runner.
    if token:
        request.add_header("Authorization", "Bearer {}".format(token))
    with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
        return json.load(response)


def measure_value(measure):
    """The value of a measure, which Sonar returns in two different shapes.

    New-code metrics do not carry 'value' but 'period'/'periods': the same
    JSON, two shapes depending on the metric and the server version. Reading
    only 'value' would make the whole new-code column show up empty.
    """
    if "value" in measure:
        return measure["value"]
    period = measure.get("period")
    if isinstance(period, dict) and "value" in period:
        return period["value"]
    periods = measure.get("periods") or []
    if periods and "value" in periods[0]:
        return periods[0]["value"]
    return None


def main():
    project_key = os.environ.get("SONAR_PROJECT_KEY", "")
    host = os.environ.get("SONAR_HOST_URL", "https://sonarcloud.io")
    token = os.environ.get("SONAR_TOKEN", "")
    branch = os.environ.get("SONAR_BRANCH", "")
    pr = os.environ.get("SONAR_PULL_REQUEST", "")
    default_branch = os.environ.get("REPO_DEFAULT_BRANCH", "main")

    if not project_key:
        return fail(["`SONAR_PROJECT_KEY` is missing. Without the project key there is nothing to query."])

    # In a pull request the analysis does not go to a branch but to the PR, and
    # the metrics are requested with another parameter. Mixing them up returns
    # those of the base branch, which is a real number from another commit:
    # the worst kind of error.
    scope = {"pullRequest": pr} if pr else {"branch": branch}

    try:
        raw_measures = fetch(host, "measures/component",
                             dict(component=project_key, metricKeys=",".join(METRICS), **scope), token)
        status = fetch(host, "ce/analysis_status", dict(component=project_key, **scope), token)
        branches = fetch(host, "project_branches/list", dict(project=project_key), token) if not pr else None
    except (urllib.error.URLError, json.JSONDecodeError, OSError) as exc:
        return fail(["Could not query the Sonar API (`{}`): {}".format(host, exc),
                     "",
                     "The analysis may have been fine; what failed is the check. "
                     "This script exits 1 anyway: a check that could not run is not a check that passed."])

    measures = {m["metric"]: measure_value(m) for m in raw_measures.get("component", {}).get("measures", [])}
    warnings = status.get("component", {}).get("warnings", []) or []

    problems = []

    # --- A. Is the analyzed branch the main one? -------------------------------
    main_branch = None
    if branches:
        for b in branches.get("branches", []):
            if b.get("isMain"):
                main_branch = b.get("name")
        if branch == default_branch and main_branch and main_branch != branch:
            problems.append(
                "**Sonar does not consider `{branch}` the main branch: for Sonar it is `{main_branch}`.**\n\n"
                "That registers `{branch}` as a short-lived branch and makes the quality gate judge "
                "only the *diff* against `{main_branch}`. If that branch does not exist in the repository, "
                "the diff is empty, **all conditions pass vacuously** and the gate stops blocking "
                "anything.\n\n"
                "It is fixed in SonarQube Cloud, not here:\n\n"
                "```bash\n"
                "# 1. Delete the short-lived branch that holds the name\n"
                "curl -u \"$SONAR_TOKEN:\" -X POST \\\n"
                "  '{host}/api/project_branches/delete?project={project_key}&branch={branch}'\n"
                "\n"
                "# 2. Rename the main branch\n"
                "curl -u \"$SONAR_TOKEN:\" -X POST \\\n"
                "  '{host}/api/project_branches/rename?project={project_key}&name={branch}'\n"
                "```\n\n"
                "Then run this workflow again on `{branch}`."
                .format(branch=branch, main_branch=main_branch, host=host.rstrip("/"), project_key=project_key))

    # --- B. Did the coverage arrive? -------------------------------------------
    if measures.get("coverage") is None:
        problems.append(
            "**Sonar has no coverage measure for this analysis.**\n\n"
            "Sonar does not measure coverage: it imports it. Its absence means it did not read the "
            "`jacoco.xml`: either it did not arrive in the `sonar-input` artifact, or the path in "
            "`<sonar.coverage.jacoco.xmlReportPaths>` in `pom.xml` is not where JaCoCo "
            "wrote it. You can check with:\n\n"
            "```bash\n./mvnw verify && ls -la target/site/jacoco-merged/jacoco.xml\n```")

    # --- C. Did the analysis come out clean? ---------------------------------
    for warning in warnings:
        text = warning if isinstance(warning, str) else warning.get("message", str(warning))
        # Sonar sends HTML inside its warnings; here it only gets in the way.
        text = text.replace("<br>", " ")
        for markup in ('<a href="', '" rel="noopener noreferrer" target="_blank">', "</a>"):
            text = text.replace(markup, " ")
        problems.append("**Sonar left an analysis warning:** {}".format(" ".join(text.split())))

    write(render_panel(project_key, branch or "PR #{}".format(pr), measures, problems))
    return 1 if problems else 0


def render_panel(project_key, scope, measures, problems):
    out = []
    out.append("## {} SonarQube Cloud — `{}`\n".format("❌" if problems else "📊", scope))

    def row(label, metric, suffix=""):
        v = measures.get(metric)
        return "| {} | {} |\n".format(label, "—" if v is None else "{}{}".format(v, suffix))

    out.append("\n| | |\n|---|---:|\n")
    out.append(row("Coverage", "coverage", " %"))
    out.append(row("Line coverage", "line_coverage", " %"))
    out.append(row("Branch coverage", "branch_coverage", " %"))
    out.append(row("Tests", "tests"))
    out.append(row("Lines of code", "ncloc"))
    out.append(row("New lines", "new_lines"))
    out.append(row("New code coverage", "new_coverage", " %"))
    out.append(row("Duplication", "duplicated_lines_density", " %"))

    if problems:
        out.append("\n### The analysis ran, but it did not measure what it had to measure\n")
        for p in problems:
            out.append("\n{}\n".format(p))
            print("::error title=Degraded Sonar analysis::{}".format(
                " ".join(p.replace("*", "").split("\n")[0].split())[:400]))
    return out


def fail(lines):
    write(["## ❌ SonarQube Cloud\n\n"] + ["{}\n".format(l) for l in lines])
    print("::error title=Sonar check::{}".format(lines[0][:400]))
    return 1


def write(lines):
    body = "".join(lines)
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as fh:
            fh.write(body)
    else:
        sys.stdout.write(body)


if __name__ == "__main__":
    sys.exit(main())
