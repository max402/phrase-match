#!/bin/bash
# Pre-push check for the public repo: refuse a ref whose tip, or any commit not yet on BASE, contains private eval data.
# Usage: check-public-branch.sh <ref> [base, default origin/main]
set -u
REF="${1:?ref}"; BASE="${2:-origin/main}"
# Files that quote the private wiki corpus (phrase titles, Gemini references, model answers, grades).
PRIVATE='^coordination/eval/(results/|page/data\.json)'
bad=0
if git ls-tree -r --name-only "$REF" | grep -E "$PRIVATE"; then echo "tip of $REF contains private eval files (listed above)" >&2; bad=1; fi
for c in $(git rev-list "$BASE..$REF"); do
  # name-status lines are "<status>\t<path>"; only additions and modifications publish data (deletions are fine).
  if git diff-tree --no-commit-id --name-status -r --root "$c" | awk -F'\t' '$1 !~ /^D/ {print $NF}' | grep -qE "$PRIVATE"; then
    echo "commit $(git log --oneline -1 "$c") adds or changes private eval files" >&2; bad=1
  fi
done
[ $bad -eq 0 ] && echo "ok: $REF carries no private eval files (tip and commits since $BASE)"
exit $bad
