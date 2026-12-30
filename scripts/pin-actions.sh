#!/usr/bin/env bash
# Resolves the actions in .github/workflows/*.yml to SHAs.
#
#   ./scripts/pin-actions.sh            # rewrites the files
#   ./scripts/pin-actions.sh --check    # only checks (for the CI itself)
#
# WHY PIN BY SHA AND NOT BY TAG
# A git tag is a movable pointer. 'uses: someone/action@v4' resolves to
# whatever THAT repository says v4 is at the moment the workflow runs, and
# whoever has push permission there can repoint it at any time. The action
# runs on the same runner as the code checkout and, in the jobs that deploy,
# with access to the OIDC token: repointing a tag is arbitrary code execution
# inside the pipeline. A SHA cannot be repointed.
#
# The comment next to the SHA is not decorative: it is the only thing that
# lets you read which version it is, and it is what this script uses to
# resolve it.
#
# With the actions already pinned, the normal use is "--check" from the CI
# itself.
#
# Expected format in the YAML:
#     uses: owner/repo@<sha40>   # vX.Y.Z — free-form comment
set -euo pipefail

CHECK=0
[ "${1:-}" = "--check" ] && CHECK=1

command -v gh >/dev/null || { echo "the 'gh' CLI is required, authenticated"; exit 1; }

rc=0
for file in .github/workflows/*.yml .github/workflows/*.yaml; do
    [ -e "$file" ] || continue

    # owner/repo, current sha and version from the comment, of each 'uses:' line.
    while IFS=$'\t' read -r repo current version; do
        [ -n "${repo:-}" ] || continue

        resolved="$(gh api "repos/${repo}/git/ref/tags/${version}" --jq '.object.sha' 2>/dev/null || true)"
        # An annotated tag points to a 'tag' object, not to the commit: it must
        # be dereferenced, or the tag's SHA gets pinned and 'uses' rejects it.
        type="$(gh api "repos/${repo}/git/ref/tags/${version}" --jq '.object.type' 2>/dev/null || true)"
        if [ "$type" = "tag" ]; then
            resolved="$(gh api "repos/${repo}/git/tags/${resolved}" --jq '.object.sha')"
        fi

        if [ -z "$resolved" ]; then
            echo "✗ ${repo}@${version}: could not be resolved"
            rc=1
            continue
        fi

        if [ "$current" = "$resolved" ]; then
            echo "✓ ${repo}@${version} already pinned"
            continue
        fi

        if [ "$CHECK" = "1" ]; then
            echo "✗ ${repo}@${version}: the file says ${current}, it should be ${resolved}"
            rc=1
        else
            # Replace only on THAT repo's line, so as not to overwrite another
            # action that had the same placeholder SHA.
            sed -i -E "s#(uses: ${repo//\//\\/})@[0-9a-f]{40}#\1@${resolved}#" "$file"
            echo "→ ${repo}@${version} = ${resolved}"
        fi
    done < <(grep -oE 'uses: [^@]+@[0-9a-f]{40} # v[0-9][^ ]*' "$file" \
             | sed -E 's/uses: ([^@]+)@([0-9a-f]{40}) # (v[^ ]+)/\1\t\2\t\3/' \
             | sort -u)
done

exit $rc
