#!/bin/sh
# Sensitive-data gate over the captured output of the suite.
#
# It runs as a `verify` step (see the exec-maven-plugin in pom.xml) and also
# by hand:
#
#   ./mvnw verify                      # runs it on its own, at the end
#   ./scripts/pii-log-gate.sh target   # over an earlier run
#
# WHAT IT DOES
# It greps the output files that surefire and failsafe write
# (`target/*-reports/*-output.txt`, thanks to `redirectTestOutputToFile`)
# against the set of forbidden patterns. A single match fails the build.
#
# WHY IT IS NEEDED, ON TOP OF THE TESTS
# The tests with `ListAppender` assert on the records that ONE test triggers.
# This looks at EVERYTHING the suite wrote, including what no assertion is
# looking at: the context startup, the error paths nobody triggered on
# purpose, and any line added tomorrow. The audit reproduced the leak with a
# grep exactly like this one; the difference between that inspection and this
# is that this fails the build.
#
# WHAT IT DOES NOT COVER, AND WHY
#
# 1. It covers what we know how to recognize. A piece of personal data in a
#    format that is not on the list goes through without anyone noticing: it
#    is a net, not a guarantee. What really closes the vector is that the
#    default path (`Throwables.redact`, `PiiMasker`, `LogSanitizer`) is the
#    safe one.
#
# 2. It only looks at OUR records. With Spring and Hibernate DEBUG turned on,
#    the framework writes whole JPA entities and the serialized body of every
#    response (`Writing [ReservationResponse[...]]`, with the email inside,
#    because the API contract exposes the email as `userId`). That is
#    personal data in a log and it is NOT fixed by writing our lines better:
#    it is fixed by not turning those packages on in production, which is
#    what `logging.level` in `application.yml` already sets. The exclusion is
#    here, explicit, instead of being an omission.
set -eu

REPORTS="${1:-target}"
FOUND=0

if [ ! -d "$REPORTS" ]; then
    echo "pii-gate: there is no '$REPORTS'; run './mvnw verify' first." >&2
    exit 0
fi

OUTPUTS=$(find "$REPORTS" -name '*-output.txt' -path '*-reports/*' 2>/dev/null || true)
if [ -z "$OUTPUTS" ]; then
    echo "pii-gate: no test output was captured (redirectTestOutputToFile?). Nothing to check." >&2
    exit 0
fi

# Records from third-party loggers: see point 2 above. They are filtered by the
# `logger` field of the JSON schema itself, which is exactly the data the
# schema exists to make filterable.
FOREIGN='"logger":"(o\.|io\.|org\.|com\.zaxxer|com\.github|net\.|jakarta\.|ch\.qos|_org\.)'

FILES=$(mktemp)
# `find -exec` and not `cat $OUTPUTS`: an unquoted list splits on the spaces
# of the path, and a lone `-` in it makes `cat` wait on stdin forever.
find "$REPORTS" -name '*-output.txt' -path '*-reports/*' -exec cat {} + 2>/dev/null \
    | grep -vE "$FOREIGN" > "$FILES" || true
trap 'rm -f "$FILES"' EXIT

echo "pii-gate: checking $(echo "$OUTPUTS" | wc -l | tr -d ' ') file(s), $(wc -l < "$FILES" | tr -d ' ') line(s) of our own…"

# name|pattern, one per line. They are read with `read` and NOT with a `for`: a
# `for` over a variable splits the patterns on every space, and `[- ]` has one
# inside. The document pattern ended up split in two and matched nothing,
# which is the worst way for a gate to fail: green.
check() {
    name="$1"
    pattern="$2"
    hits=$(grep -nE "$pattern" "$FILES" 2>/dev/null || true)
    if [ -n "$hits" ]; then
        FOUND=1
        echo ""
        echo "pii-gate: FAIL — pattern '$name' found in the suite output:"
        echo "$hits" | cut -c1-240 | head -5
        total=$(echo "$hits" | wc -l | tr -d ' ')
        [ "$total" -gt 5 ] && echo "  … and $((total - 5)) more match(es)"
    fi
}

check email       '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}'
check jwt         'eyJ[A-Za-z0-9_-]{10,}'
check authorization '[Aa]uthorization[[:space:]]*[:=][[:space:]]*Bearer[[:space:]]+[^[:space:]]+'
check pii-key     'ZGV2LW9ubHk'
check passenger-name '(P[eé]rez|D[ií]az)'
check document    'DNI[- ]?[0-9]{7,9}'
check pg-detail   '[Dd]etail:[[:space:]]*Key[[:space:]]*\([^)]*\)[[:space:]]*=[[:space:]]*\([^)]+\)'

if [ "$FOUND" -ne 0 ]; then
    echo ""
    echo "Sensitive data in a log is data replicated to an indexed system, with a"
    echo "different retention and a different perimeter than the database. It is fixed"
    echo "at the SOURCE (the message must not carry it), not by filtering in the collector."
    exit 1
fi

echo "pii-gate: no matches."
