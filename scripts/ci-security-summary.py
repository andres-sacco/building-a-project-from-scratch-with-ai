#!/usr/bin/env python3
"""Readable summary of the dependency vulnerability scan.

    python3 scripts/ci-security-summary.py target/trivy-report.json
    python3 scripts/ci-security-summary.py target/dependency-check/dependency-check-report.json

WHAT PROBLEM IT SOLVES

The two scanners produce reports that cannot be read from the browser: the
Trivy JSON has one entry per vulnerability with twenty fields each, and the
Dependency-Check HTML weighs several megabytes and you have to download the
run's artifact, unzip it and open it. That friction turns the gate into a
traffic light: green is ignored, red is retried.

This writes to `$GITHUB_STEP_SUMMARY` (the panel GitHub shows ON TOP of the
run, without opening any log or downloading anything) which dependency it is,
which CVE, which score and, when known, IN WHICH VERSION IT IS FIXED. That
last piece of data is what turns the report into an action.

WHY ONE SCRIPT FOR TWO FORMATS

They are two scanners on two schedules (Trivy on every pull request, OWASP
Dependency-Check every night) but a single question: what needs a version
bump. Two scripts that answer the same thing with two different tables drift
apart, and the one that runs at night is the one nobody looks at. The format
is detected from the shape of the JSON, not from the file name.

WHY ONLY THE WORST CVE PER DEPENDENCY IS COUNTED

A vulnerable dependency usually drags ten or fifteen CVEs of the same family,
and the action is ONE: bump the version. Listing all of them makes a single
problem take up half the screen and hides the other three problems. The full
detail is in the run's artifacts, which is why they are uploaded.

EXIT CODE
Always 0. This script reports; the scanner is what fails the build, in the
previous step ('exit-code: 1' in trivy.yaml, 'failBuildOnCVSS' in the pom). If
it exited with something other than 0 it would duplicate the reason for the
failure and, worse, it could turn a green run red because of a JSON it could
not parse.
"""

import json
import os
import sys

# The threshold that fails the build. In Trivy it is 'severity: [HIGH, CRITICAL]'
# (trivy.yaml); in Dependency-Check it is '<failBuildOnCVSS>7</failBuildOnCVSS>'
# (pom.xml). They are the same cut: 7.0 is the floor of "High" in CVSS v3.
#
# It is here only to mark in the table which ones break the build; changing it
# here does not change any gate.
FAIL_ON_CVSS = 7.0
FAIL_ON_SEVERITY = ("HIGH", "CRITICAL")

ORDER = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3, "": 4}
ICON = {"CRITICAL": "🟣", "HIGH": "🔴", "MEDIUM": "🟠", "LOW": "🟡"}


# =============================================================================
# Trivy
# =============================================================================

def trivy_score(vuln):
    """The CVSS score Trivy reports, preferring the NVD one.

    Trivy carries a score PER SOURCE ('nvd', 'ghsa', 'redhat', …) and they do
    not always match: the same CVE can be 9.8 for the NVD and 7.5 for Red Hat,
    which scores in the context of its distribution. The NVD one is preferred
    because it is the same frame of reference the threshold uses, and if it is
    missing the highest available one is taken: underestimating a score is the
    expensive mistake of the two.
    """
    sources = vuln.get("CVSS") or {}
    if not isinstance(sources, dict):
        return 0.0

    def score_of(node):
        for field in ("V40Score", "V3Score", "V2Score"):
            value = node.get(field)
            if isinstance(value, (int, float)):
                return float(value)
        return 0.0

    nvd = sources.get("nvd")
    if isinstance(nvd, dict):
        score = score_of(nvd)
        if score:
            return score

    scores = [score_of(n) for n in sources.values() if isinstance(n, dict)]
    return max(scores) if scores else 0.0


def read_trivy(report):
    """One row per vulnerable package, with its worst CVE.

    Trivy groups by 'Result' (one target per ecosystem). On the SBOM of a Maven
    project there is only one, but all of them are walked anyway: the day the
    same script looks at a container image, the operating system packages show
    up there in a separate Result.
    """
    by_package = {}
    total_cves = 0

    for result in report.get("Results") or []:
        for vuln in result.get("Vulnerabilities") or []:
            total_cves += 1
            name = vuln.get("PkgName") or "?"
            version = vuln.get("InstalledVersion") or ""
            key = "{}@{}".format(name, version) if version else name

            severity = (vuln.get("Severity") or "").upper()
            row = {
                "name": key,
                "cve": vuln.get("VulnerabilityID") or "?",
                "url": vuln.get("PrimaryURL") or "",
                "score": trivy_score(vuln),
                "severity": severity if severity in ORDER else "",
                # The version that fixes it. Empty when there is no patch yet,
                # and that is information too: it changes the answer from
                # "bump the version" to "mitigate or accept it in writing".
                "fix": vuln.get("FixedVersion") or "",
                "count": 1,
            }

            previous = by_package.get(key)
            if previous is None:
                by_package[key] = row
            else:
                previous["count"] += 1
                # Worst = highest severity and, at equal severity, highest score.
                if (ORDER.get(row["severity"], 4), -row["score"]) < \
                   (ORDER.get(previous["severity"], 4), -previous["score"]):
                    row["count"] = previous["count"]
                    by_package[key] = row
                elif not previous["fix"] and row["fix"]:
                    previous["fix"] = row["fix"]

    # Trivy does not say how many packages it looked at unless asked for the
    # full list, which would multiply the report size by twenty. What is known
    # is reported.
    return list(by_package.values()), total_cves, None


# =============================================================================
# OWASP Dependency-Check
# =============================================================================

def dc_score(vuln):
    """The CVSS score, preferring v3 over v2.

    The same CVE has different scores in the two versions of the standard and
    'failBuildOnCVSS' compares against the highest one available. Reading only
    v2 would underestimate almost everything published after 2016.
    """
    for key in ("cvssv4", "cvssv3"):
        node = vuln.get(key) or {}
        for field in ("baseScore", "cvssData"):
            value = node.get(field)
            if isinstance(value, dict):
                value = value.get("baseScore")
            if isinstance(value, (int, float)):
                return float(value)
    v2 = vuln.get("cvssv2") or {}
    if isinstance(v2.get("score"), (int, float)):
        return float(v2["score"])
    return 0.0


def dc_severity(vuln, score):
    raw = (vuln.get("severity") or "").upper()
    # 'raw and' is not redundant: ORDER has a "" key to sort the unknown last,
    # so without that guard a CVE with no 'severity' field would stop here and
    # return "" instead of being derived from the score. The symptom is
    # misleading: a CVSS 7.5 would show up as unknown severity and at the
    # bottom of the table, right below the ones that do matter.
    if raw and raw in ORDER:
        return raw
    # Some sources (OSSINDEX, RETIREJS) do not carry 'severity': it is derived
    # from the score with the CVSS v3 cuts.
    if score >= 9.0:
        return "CRITICAL"
    if score >= 7.0:
        return "HIGH"
    if score >= 4.0:
        return "MEDIUM"
    return "LOW" if score > 0 else ""


def read_dependency_check(report):
    rows = []
    total_cves = 0
    for dep in report.get("dependencies", []):
        vulns = dep.get("vulnerabilities") or []
        if not vulns:
            continue
        total_cves += len(vulns)
        worst = max(vulns, key=dc_score)
        score = dc_score(worst)
        cve = worst.get("name") or "?"
        rows.append({
            "name": dep.get("fileName") or "?",
            "cve": cve,
            "url": "https://nvd.nist.gov/vuln/detail/{}".format(cve),
            "score": score,
            "severity": dc_severity(worst, score),
            # Dependency-Check does not report the fixing version: what it knows
            # is which jar is vulnerable, not what the way out is.
            "fix": "",
            "count": len(vulns),
        })
    return rows, total_cves, len(report.get("dependencies", []))


# =============================================================================

def main(path):
    try:
        with open(path, encoding="utf-8") as fh:
            report = json.load(fh)
    except (OSError, json.JSONDecodeError) as exc:
        write(["## Dependency security\n\nCould not read `{}`: {}\n".format(path, exc)])
        return

    # The format is detected from the shape of the JSON and not from the file
    # name: a renamed report would still parse fine, and a file with the right
    # name but empty gives a clear message instead of "zero vulnerabilities",
    # which is exactly the lie to avoid.
    if "Results" in report or report.get("SchemaVersion"):
        scanner = "Trivy"
        rows, total_cves, scanned = read_trivy(report)
    elif "dependencies" in report:
        scanner = "OWASP Dependency-Check"
        rows, total_cves, scanned = read_dependency_check(report)
    else:
        write(["## Dependency security\n\n`{}` does not have the shape of a Trivy "
               "or Dependency-Check report. Nothing is summarized, so as not to accept "
               "what could not be read.\n".format(path)])
        return

    rows.sort(key=lambda r: (ORDER.get(r["severity"], 4), -r["score"]))
    blocking = [r for r in rows
                if r["score"] >= FAIL_ON_CVSS or r["severity"] in FAIL_ON_SEVERITY]

    if not rows:
        scope = ("{} dependencies analyzed, none".format(scanned)
                   if scanned else "No dependency")
        write(["## ✅ Dependency security — {}\n\n{} with known "
               "vulnerabilities.\n".format(scanner, scope)])
        return

    out = []
    out.append("## {} Dependency security — {}\n".format(
        "❌" if blocking else "⚠️", scanner))
    out.append("\n{} dependency(ies) with {} known CVE(s); {} {} the threshold "
               "and {} the build.\n".format(
                   len(rows), total_cves, len(blocking),
                   "exceeds" if len(blocking) == 1 else "exceed",
                   "fails" if len(blocking) == 1 else "fail"))
    out.append("\n| | Dependency | Worst CVE | CVSS | Fixed in | Total CVEs |\n")
    out.append("|---|---|---|---:|---|---:|\n")
    for r in rows:
        link = "[{}]({})".format(r["cve"], r["url"]) if r["url"] else "`{}`".format(r["cve"])
        out.append("| {} | `{}` | {} | {:.1f} | {} | {} |\n".format(
            ICON.get(r["severity"], "⚪"), r["name"], link, r["score"],
            "`{}`".format(r["fix"]) if r["fix"] else "—", r["count"]))

    for r in blocking:
        # One annotation per blocking dependency: GitHub shows them on top of
        # the run, before the log.
        print("::error title=Vulnerable dependency::{} — {} (CVSS {:.1f}){}".format(
            r["name"], r["cve"], r["score"],
            " — fixed in {}".format(r["fix"]) if r["fix"] else ""))

    if blocking:
        if scanner == "Trivy":
            out.append(
                "\n**What to do.** Bumping the dependency version is the default answer; "
                "the *Fixed in* column says to which one. If it is transitive, pin it "
                "with `<dependencyManagement>`. If it does not apply (the vulnerable path "
                "is not exercised) record it in `.trivyignore` **with its reason and date**, "
                "never by removing `HIGH` from `trivy.yaml`, which turns off the gate for "
                "everything else.\n"
                "\nTo reproduce it on your machine:\n"
                "\n```bash\n./mvnw cyclonedx:makeAggregateBom && trivy sbom target/bom.json\n```\n"
                "\nThe SBOM and the full report are in the artifacts of this run.\n")
        else:
            out.append(
                "\n**What to do.** Bumping the dependency version is the default answer; "
                "if it is transitive, pin it with `<dependencyManagement>`. If it is a "
                "false positive (Dependency-Check identifies by fingerprint and produces "
                "them more often than Trivy) suppress it in `owasp-suppressions.xml` **with "
                "its reason and date**, never by lowering `failBuildOnCVSS`, which turns "
                "off the gate for everything else.\n"
                "\nThe detail per CVE, with the evidence of why it identified each jar the "
                "way it did, is in the HTML report in the artifacts of this run.\n")

    write(out)


def write(lines):
    body = "".join(lines)
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as fh:
            fh.write(body)
    else:
        sys.stdout.write(body)


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "target/trivy-report.json")
