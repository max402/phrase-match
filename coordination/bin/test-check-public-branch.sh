#!/bin/bash
# Regression for check-public-branch.sh in a disposable repository.
set -u
for v in $(git rev-parse --local-env-vars 2>/dev/null); do unset "$v"; done
CK="$(cd "$(dirname "$0")" && pwd)/check-public-branch.sh"
TMP="$(mktemp -d)" && T="$(cd "$TMP" && pwd -P)" && [ -n "$T" ] && [ "$T" != / ] || { echo "temp setup failed" >&2; exit 2; }
trap 'rm -rf "$T"' EXIT
cd "$T" && git init -q -b main r && cd r && git commit -q --allow-empty -m base || exit 2
fail=0
want(){ exp="$1"; shift; "$@" >/dev/null 2>&1; rc=$?; if { [ "$exp" = pass ] && [ $rc -eq 0 ]; } || { [ "$exp" = fail ] && [ $rc -ne 0 ]; }; then echo "ok: $exp: $*"; else echo "FAIL: expected $exp (rc=$rc): $*"; fail=1; fi; }
want fail "$CK" nope main
want fail "$CK" main nope
# deletion-only cleanup passes
git checkout -q -b leak && mkdir -p coordination/eval/results && echo x > coordination/eval/results/a.jsonl && git add -A && git commit -qm leak
git branch base-with-leak
git checkout -q -b cleanup && git rm -q -r coordination/eval/results && git commit -qm cleanup
want pass "$CK" cleanup base-with-leak
# non-ASCII filename under results/
git checkout -q -b uni main && mkdir -p coordination/eval/results && echo x > "coordination/eval/results/фразы.md" && git add -A && git commit -qm uni
want fail "$CK" uni main
# data added only in a merge commit, then deleted before the tip
git checkout -q -b side main && echo s > s.txt && git add s.txt && git commit -qm side
git checkout -q -b viamerge main && echo m > m.txt && git add m.txt && git commit -qm m
git merge -q --no-commit side && mkdir -p coordination/eval/page && echo '{}' > coordination/eval/page/data.json && git add -A && git commit -qm "merge with data"
git rm -q coordination/eval/page/data.json && git commit -qm "delete it again"
want fail "$CK" viamerge main
want pass "$CK" main main
exit $fail
