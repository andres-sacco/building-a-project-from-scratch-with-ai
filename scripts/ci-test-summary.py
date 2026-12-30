#!/usr/bin/env python3
"""Readable summary of a test run, for the workflow panel.

    python3 scripts/ci-test-summary.py target/surefire-reports [target/failsafe-reports ...]

WHAT PROBLEM IT SOLVES

The log of a `mvn verify` in this repository is ~800 tests and several
thousand lines. When one fails, the information you need (which one, and why)
is in there, and finding it means opening the full log, waiting for the
browser to render it and searching. That is enough friction for the default
reaction to be "rerun" instead of "read".

This writes to `$GITHUB_STEP_SUMMARY` (the panel GitHub shows ON TOP of the
run, without opening any log) a table with the status of each suite and, for
what failed, the assertion message.

THE TWO GUARDS

`HexagonalArchitectureTest` and `OpenApiContractTest` get separate treatment,
at the top of the summary and with the full message. They are not more
important tests on a whim: they are the two that guard invariants no other
test detects and that, when broken, do not show up as an error but as
erosion. An infrastructure dependency that leaked into the domain compiles and
passes every other test; so does an endpoint that no longer matches the
published contract. If the summary buries them among eighty other suites, the
build still goes red but nobody understands why, and the quickest way out
becomes deleting the rule.

It also emits `::error::`, which is what makes GitHub put the annotation on
the run tab and on the PR.

EXIT CODE
Always 0. This script reports; Maven is what fails the build, in the previous
step. If it exited with something other than 0 it would duplicate the reason
for the failure and, worse, it could turn a green run red because of a
malformed XML.
"""

import glob
import os
import sys
import xml.etree.ElementTree as ET

# The classes whose failure is highlighted at the very top, with the full message.
GUARDS = {
    "HexagonalArchitectureTest": (
        "ArchUnit: infrastructure leaked inward. "
        "The domain or the application layer is importing something it must not see."
    ),
    "OpenApiContractTest": (
        "The OpenAPI document that springdoc generates no longer describes this API "
        "(endpoints, status codes or security schemes)."
    ),
}

MAX_MSG_LINES = 25


def parse(path):
    """Reads a surefire/failsafe TEST-*.xml and returns (class, totals, failures)."""
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError:
        return None

    suite = root.get("name") or os.path.basename(path)
    simple = suite.rsplit(".", 1)[-1]

    # Count the <testcase> elements and NOT the attributes of the root
    # <testsuite>. The concrete reason: for a class with @Nested (there are
    # eleven in this repository) surefire writes tests="0" at the root and puts
    # the real cases in nested <testsuite> elements. Trusting the root
    # attribute reports 595 of the 803 cases the suite runs, and leaves 208
    # tests out of the summary: among them, ALL of ReservationControllerTest
    # (44). A summary that does not show a test does not show that it failed.
    cases = list(root.iter("testcase"))
    totals = {
        "tests": len(cases),
        "failures": sum(1 for c in cases if c.find("failure") is not None),
        "errors": sum(1 for c in cases if c.find("error") is not None),
        "skipped": sum(1 for c in cases if c.find("skipped") is not None),
        "time": float(root.get("time") or 0.0),
    }

    failures = []
    for case in cases:
        for kind in ("failure", "error"):
            node = case.find(kind)
            if node is None:
                continue
            body = (node.get("message") or node.text or "").strip()
            lines = body.splitlines()[:MAX_MSG_LINES]
            failures.append(
                {
                    "test": case.get("name") or "?",
                    "classname": case.get("classname") or suite,
                    "kind": kind,
                    "message": "\n".join(lines).strip(),
                    "truncated": len(body.splitlines()) > MAX_MSG_LINES,
                }
            )
    return simple, suite, totals, failures


def main(dirs):
    suites = []
    for d in dirs:
        for f in sorted(glob.glob(os.path.join(d, "TEST-*.xml"))):
            parsed = parse(f)
            if parsed:
                suites.append(parsed)

    out = []
    if not suites:
        out.append("## Tests\n\nNo results XML was found in: "
                   + ", ".join(f"`{d}`" for d in dirs) + "\n")
        write(out)
        return

    agg = {k: 0 for k in ("tests", "failures", "errors", "skipped")}
    total_time = 0.0
    for _, _, t, _ in suites:
        for k in agg:
            agg[k] += t[k]
        total_time += t["time"]

    broken = [s for s in suites if s[3]]
    ok = agg["failures"] == 0 and agg["errors"] == 0

    out.append("## {} Tests — {} run, {} failures, {} errors, {} skipped ({:.0f} s)\n".format(
        "✅" if ok else "❌", agg["tests"], agg["failures"], agg["errors"], agg["skipped"], total_time))

    # --- Guards, first and complete ----------------------------------------
    for simple, fqn, _, failures in broken:
        if simple not in GUARDS:
            continue
        out.append("\n### 🛑 `{}`\n".format(simple))
        out.append("\n> {}\n".format(GUARDS[simple]))
        for f in failures:
            out.append("\n**{}**\n".format(f["test"]))
            out.append("\n```text\n{}{}\n```\n".format(
                f["message"] or "(no message)",
                "\n… (message truncated; the full one is in the log and in the artifact)" if f["truncated"] else ""))
            first = (f["message"].splitlines() or ["failed"])[0]
            print("::error title={}::{}".format(simple, sanitize(first)))

    # --- Everything else that failed -----------------------------------------
    others = [s for s in broken if s[0] not in GUARDS]
    if others:
        out.append("\n### Other red suites\n")
        for simple, fqn, _, failures in others:
            out.append("\n<details><summary><code>{}</code> — {} case(s)</summary>\n\n".format(
                simple, len(failures)))
            for f in failures:
                out.append("**{}** ({})\n\n```text\n{}\n```\n\n".format(
                    f["test"], f["kind"], f["message"] or "(no message)"))
                print("::error title={}::{} — {}".format(
                    simple, f["test"], sanitize((f["message"].splitlines() or [""])[0])))
            out.append("</details>\n")

    # --- Table of all the suites ---------------------------------------------
    out.append("\n<details><summary>Detail by suite ({})</summary>\n\n".format(len(suites)))
    out.append("| | Suite | Tests | Failures | Errors | Skipped | Time |\n")
    out.append("|---|---|---:|---:|---:|---:|---:|\n")
    for simple, fqn, t, failures in sorted(suites, key=lambda s: (not s[3], s[0])):
        out.append("| {} | `{}` | {} | {} | {} | {} | {:.1f} s |\n".format(
            "❌" if failures else "✅", simple,
            t["tests"], t["failures"], t["errors"], t["skipped"], t["time"]))
    out.append("\n</details>\n")

    write(out)


def sanitize(text):
    """Annotations are one line long: line breaks and '::' break the command."""
    return text.replace("\r", " ").replace("\n", " ").replace("::", ":").strip()[:400]


def write(lines):
    body = "".join(lines)
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as fh:
            fh.write(body)
    else:
        # Outside Actions (local run) it is printed, which is what is useful there.
        sys.stdout.write(body)


if __name__ == "__main__":
    main(sys.argv[1:] or ["target/surefire-reports"])
