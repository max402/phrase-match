#!/bin/bash
# Pre-push check for the public repo: refuse a ref whose tip, or any commit not yet on BASE (merges included,
# against each parent), adds or changes private eval data. Deletions are allowed. Any Git failure fails the check.
# Usage: check-public-branch.sh <ref> [base, default origin/main]
set -u -o pipefail
REF="${1:?ref}"; BASE="${2:-origin/main}"
# Files that quote the private wiki corpus (phrase titles, Gemini references, model answers, grades).
die(){ echo "check failed: $*" >&2; exit 2; }
# Run from the repository root with literal repository-relative paths, so no pathspec magic, user config
# (diff.relative) or GIT_*_PATHSPECS setting can change what is scanned.
for v in $(git rev-parse --local-env-vars 2>/dev/null) GIT_LITERAL_PATHSPECS GIT_GLOB_PATHSPECS GIT_NOGLOB_PATHSPECS GIT_ICASE_PATHSPECS; do unset "$v"; done
TOP="$(git rev-parse --show-toplevel)" || die "not inside a Git checkout"
cd "$TOP" || die "cannot cd to $TOP"
export GIT_LITERAL_PATHSPECS=1
PATHS=('coordination/eval/results' 'coordination/eval/page/data.json')
TIP="$(git rev-parse --verify -q "$REF^{commit}")" || die "unknown ref $REF"
B="$(git rev-parse --verify -q "$BASE^{commit}")" || die "unknown base $BASE"
bad=0
inside="$(git ls-tree -r -z --name-only "$TIP" -- "${PATHS[@]}" | tr '\0' '\n')" || die "cannot list the tree of $REF"
if [ -n "$inside" ]; then printf '%s\n' "$inside" >&2; echo "tip of $REF contains private eval files (listed above)" >&2; bad=1; fi
commits="$(git rev-list "$B..$TIP")" || die "cannot list commits $BASE..$REF"
for c in $commits; do
  parents="$(git rev-list --parents -n 1 "$c")" || die "cannot read parents of $c"
  set -- $parents; shift
  [ $# -eq 0 ] && set -- "$(git hash-object -t tree /dev/null)"   # root commit: compare with the empty tree
  for p in "$@"; do
    # --diff-filter=d: every change except deletions; -z avoids pathname quoting.
    changed="$(git diff --no-relative --no-ext-diff --name-only -z --diff-filter=d "$p" "$c" -- "${PATHS[@]}" | tr '\0' '\n')" || die "cannot diff $c against $p"
    if [ -n "$changed" ]; then echo "commit $(git log --oneline -1 "$c") adds or changes private eval files (vs parent ${p:0:7})" >&2; bad=1; break; fi
  done
done
[ $bad -eq 0 ] && echo "ok: $REF carries no private eval files (tip and commits since $BASE)"
exit $bad
