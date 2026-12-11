#!/bin/bash
# Regression for check-public-branch.sh in a disposable repository.
set -u
for v in $(git rev-parse --local-env-vars 2>/dev/null); do unset "$v"; done
CK="$(cd "$(dirname "$0")" && pwd)/check-public-branch.sh"
TMP="$(mktemp -d)" && T="$(cd "$TMP" && pwd -P)" && [ -n "$T" ] && [ "$T" != / ] || { echo "temp setup failed" >&2; exit 2; }
trap 'rm -rf "$T"' EXIT
cd "$T" && git init -q -b main r && cd r && git commit -q --allow-empty -m base || exit 2
fail=0
set -e   # every fixture mutation must succeed; the checks below run inside `want`, which tolerates their exit codes
# want <rc> <message substring> cmd...: exact exit code and diagnostic
want(){ exp="$1"; msg="$2"; shift 2; set +e; out="$("$@" 2>&1)"; rc=$?; set -e
  if [ "$rc" -eq "$exp" ] && [[ "$out" == *"$msg"* ]]; then echo "ok: rc=$rc: $*"; else echo "FAIL: expected rc=$exp '$msg', got rc=$rc: $out"; fail=1; fi; }
LEAK="adds or changes private eval files"
want 2 "unknown ref nope" "$CK" nope main
want 2 "unknown base nope" "$CK" main nope
# deletion-only cleanup passes
git checkout -q -b leak && mkdir -p coordination/eval/results && echo x > coordination/eval/results/a.jsonl && git add -A && git commit -qm leak
git branch base-with-leak
git checkout -q -b cleanup && git rm -q -r coordination/eval/results && git commit -qm cleanup
want 0 "ok:" "$CK" cleanup base-with-leak
# non-ASCII filename under results/
git checkout -q -b uni main && mkdir -p coordination/eval/results && echo x > "coordination/eval/results/фразы.md" && git add -A && git commit -qm uni
want 1 "contains private eval files" "$CK" uni main
# data added only in a merge commit, then deleted before the tip
git checkout -q -b side main && echo s > s.txt && git add s.txt && git commit -qm side
git checkout -q -b viamerge main && echo m > m.txt && git add m.txt && git commit -qm m
git merge -q --no-commit side >/dev/null; mkdir -p coordination/eval/page && echo '{}' > coordination/eval/page/data.json && git add -A && git commit -qm "merge with data"
git rm -q coordination/eval/page/data.json && git commit -qm "delete it again"
git rev-parse -q --verify viamerge >/dev/null
want 1 "merge with data adds or changes private eval files" "$CK" viamerge main
# settings that would hide paths must not change the result
want 1 "contains private eval files" env GIT_LITERAL_PATHSPECS=0 GIT_GLOB_PATHSPECS=1 "$CK" uni main
want 1 "merge with data adds or changes private eval files" env GIT_LITERAL_PATHSPECS=1 "$CK" viamerge main
mkdir -p docs && git config diff.relative true && (cd docs && want 1 "merge with data adds or changes private eval files" "$CK" viamerge main) && git config --unset diff.relative
want 0 "ok:" "$CK" main main
# stale base: a cleanup branch passes against the old published base, but fails against a rewritten clean base
git checkout -q --orphan clean main && git rm -q -r --cached . >/dev/null 2>&1 || true
git commit -q --allow-empty -m "rewritten clean main"
want 0 "ok:" "$CK" cleanup base-with-leak
want 1 "leak adds or changes private eval files" "$CK" cleanup clean
exit $fail
