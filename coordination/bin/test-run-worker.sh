#!/bin/bash
# Regression for run-worker.sh's guards, in a disposable repository (never touches the real checkout).
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"; RW="$HERE/run-worker.sh"
# Fixture git commands must never reach a real repository through inherited Git variables.
for v in $(env | sed -n 's/^\(GIT_[A-Z_]*\)=.*/\1/p'); do unset "$v"; done
TMP="$(mktemp -d)" && [ -d "$TMP" ] || { echo "cannot create a temporary directory" >&2; exit 2; }
T="$(cd "$TMP" && pwd -P)" && [ -n "$T" ] && [ "$T" != / ] || { echo "cannot resolve the temporary directory" >&2; exit 2; }
trap 'rm -rf "$T"' EXIT
R="$T/repo"; WTR="$T/custom [web] root"
{ mkdir -p "$WTR" && git init -q -b main "$R" && git -C "$R" commit -q --allow-empty -m init && git -C "$R" update-ref refs/remotes/origin/main HEAD; } || { echo "fixture setup failed" >&2; exit 2; }
mkdir -p "$R/tickets" "$R/docs/architect"; printf '# zz\n' > "$R/tickets/zz.md"
export PM_MAIN="$R" PM_ROOT="$R" PM_WTROOT="$WTR" PM_LOGS="$T/logs" DRY_RUN=1
P="$T/fix.md"; echo "fix it" > "$P"; fail=0
expect(){ want="$1"; msg="$2"; shift 2; out=$("$@" 2>&1); rc=$?
  if [ "$want" = ok ] && [ $rc -eq 0 ] && [[ "$out" == *"$msg"* ]]; then echo "ok: $out"
  elif [ "$want" = fail ] && [ $rc -ne 0 ] && [[ "$out" == *"$msg"* ]]; then echo "ok (rejected): $out"
  else echo "FAIL want=$want msg='$msg' rc=$rc out=$out"; fail=1; fi; }
expect fail "is not this ticket's"        env BRANCH=main bash "$RW" qwen zz "$P"
expect fail "fix round needs existing branch" bash "$RW" qwen zz "$P"
expect fail "unknown worker"              bash "$RW" gpt zz
expect ok   "design note: none"           env BASE=main bash "$RW" qwen zz
expect fail "not a git repository"        env PM_ROOT="$T/nope" bash "$RW" qwen zz
expect fail "base nope does not exist"    env BASE=nope bash "$RW" qwen zz
echo "uncommitted design" > "$R/docs/architect/zz.md"
expect ok   "design note: included"       env BASE=main bash "$RW" qwen zz
env BASE=main DRY_RUN_PROMPT=1 bash "$RW" qwen zz 2>/dev/null | grep -qF "$(head -1 "$R/docs/architect/zz.md")" && echo "ok: worker prompt carries the note text" || { echo "FAIL: note text not in prompt"; fail=1; }
chmod 000 "$R/docs/architect/zz.md"
expect fail "not a readable, non-empty file" env BASE=main bash "$RW" qwen zz
chmod 644 "$R/docs/architect/zz.md"
git -C "$R" branch -q feat/zz; git -C "$R" branch -q other
git -C "$R" worktree add -q "$WTR/feat-zz" other
expect fail "is not on feat/zz"           bash "$RW" qwen zz "$P"
WORKER_WORKTREE_ROOT=/somewhere/else expect fail "is not on feat/zz" bash "$RW" qwen zz "$P"
git -C "$WTR/feat-zz" checkout -q --detach
expect fail "is not on feat/zz"           bash "$RW" qwen zz "$P"
git -C "$WTR/feat-zz" checkout -q feat/zz
expect ok   "on feat/zz in $WTR/feat-zz"  bash "$RW" qwen zz "$P"
git -C "$R" worktree remove --force "$WTR/feat-zz"; git -C "$R" worktree add -q "$T/elsewhere" feat/zz
expect fail "checked out elsewhere"       bash "$RW" qwen zz "$P"
git -C "$R" worktree remove --force "$T/elsewhere"; mkdir "$WTR/feat-zz"
expect fail "exists but is not a worktree" bash "$RW" qwen zz "$P"
# default new-ticket path: no BASE, dry run must not fetch or create directories
git -C "$R" remote add origin "$T/no-such-remote" 2>/dev/null
printf '# zz2\n' > "$R/tickets/zz2.md"
expect ok "would fetch origin main" env PM_WTROOT="$T/not-yet" bash "$RW" qwen zz2
[ ! -e "$T/not-yet" ] && echo "ok: dry run created no worktree root" || { echo "FAIL: dry run created $T/not-yet"; fail=1; }
# unusable worktree root: real (non-dry) launch must fail before starting a worker
touch "$T/afile"
out=$(env -u DRY_RUN PM_WTROOT="$T/afile/root" BASE=main PATH="$T/nobin:/usr/bin:/bin" bash "$RW" qwen zz 2>&1); rc=$?
if [ $rc -ne 0 ] && [[ "$out" == *"cannot create worktree root"* ]]; then echo "ok (rejected): $out"; else echo "FAIL unusable root rc=$rc out=$out"; fail=1; fi
expect fail "worktree root is not a directory" env PM_WTROOT="$T/afile" BASE=main bash "$RW" qwen zz
# real launch with a stub worker: worktree root with brackets, reuse, and a bullet-first fix prompt
mkdir -p "$T/bin"; printf '#!/bin/bash\nprintf "%%s\\n" "PWD=$PWD" "$@" > "%s/args.txt"\n' "$T" > "$T/bin/work-qwen"; chmod +x "$T/bin/work-qwen"
printf -- '- first line is a bullet\n' > "$T/bullet.md"
git -C "$R" branch -q task/zz-br main
for round in 1 2; do
  env -u DRY_RUN PATH="$T/bin:$PATH" BRANCH=task/zz-br BASE=main bash "$RW" qwen zz "$T/bullet.md" >/dev/null 2>&1 || { echo "FAIL: real launch round $round"; fail=1; }
done
grep -qxF "PWD=$WTR/task-zz-br" "$T/args.txt" && ! grep -qxF -- "-w" "$T/args.txt" && grep -qxF "## Fix instructions (bullet.md)" "$T/args.txt" && grep -qF "override the ticket wherever they specify scope, tests or the commit message" "$T/args.txt" \
  && echo "ok: worker ran inside the bracketed worktree twice, no -w, fix prompt starts with a heading" || { echo "FAIL: stub args: $(cat "$T/args.txt")"; fail=1; }
awk 'NR>1 && /^-/ && prev=="-f"{bad=1} {prev=$0} END{exit bad}' "$T/args.txt" || { echo "FAIL: an argument after -f starts with -"; fail=1; }
# another checkout's GIT_DIR / GIT_INDEX_FILE must not redirect the launcher or the worker
O="$T/other"; git init -q -b main "$O" && git -C "$O" commit -q --allow-empty -m other && git -C "$O" checkout -q -b decoy
printf '#!/bin/bash\nprintf "%%s\\n" "HEAD=$(git symbolic-ref --short HEAD)" "GIT_DIR=${GIT_DIR:-}" > "%s/genv.txt"\n' "$T" > "$T/bin/work-qwen"
env -u DRY_RUN PATH="$T/bin:$PATH" GIT_DIR="$O/.git" GIT_INDEX_FILE="$O/.git/index" BRANCH=task/zz-br BASE=main bash "$RW" qwen zz "$T/bullet.md" >/dev/null 2>&1
grep -qxF "HEAD=task/zz-br" "$T/genv.txt" && grep -qxF "GIT_DIR=" "$T/genv.txt" && echo "ok: inherited GIT_DIR/GIT_INDEX_FILE cleared for launcher and worker" || { echo "FAIL: git env leaked: $(cat "$T/genv.txt" 2>&1)"; fail=1; }
# a second launch on a busy worktree is rejected (simultaneous start too); a launch after exit succeeds; each run gets its own log
printf '#!/bin/bash\nhead -1 "$4" > "%s/ticket-seen.txt"; touch "%s/started"; while [ ! -e "%s/release" ]; do sleep 0.1; done\n' "$T" "$T" "$T" > "$T/bin/work-qwen"
L(){ env -u DRY_RUN PATH="$T/bin:$PATH" BRANCH=task/zz-br BASE=main bash "$RW" qwen zz "$T/bullet.md"; }
rm -f "$T/started" "$T/release"
L > "$T/l1.out" 2>&1 & p1=$!; L > "$T/l2.out" 2>&1 & p2=$!
# Bounded waits; on any exit, release and reap the background launchers so the suite can never hang.
trap 'touch "$T/release"; kill $p1 $p2 2>/dev/null; wait 2>/dev/null; rm -rf "$T"' EXIT
n=0; while [ ! -e "$T/started" ] && [ $n -lt 100 ]; do sleep 0.1; n=$((n+1)); done
[ -e "$T/started" ] || { echo "FAIL: no worker started within 10 s"; fail=1; }
# The contending launch runs in the background with a deadline: if the lock were broken it would block on release.
L > "$T/l3.out" 2>&1 & p3=$!
n=0; while kill -0 $p3 2>/dev/null && [ $n -lt 100 ]; do sleep 0.1; n=$((n+1)); done
if kill -0 $p3 2>/dev/null; then echo "FAIL: a third launch ran while the worktree was busy"; fail=1; touch "$T/release"; wait $p3
else wait $p3; r3=$?; [ $r3 -ne 0 ] && grep -q "a worker is already running" "$T/l3.out" && echo "ok (rejected): third launch while busy" || { echo "FAIL: third launch rc=$r3 $(cat "$T/l3.out")"; fail=1; }; fi
touch "$T/release"; wait $p1; r1=$?; wait $p2; r2=$?
[ $(( (r1==0) + (r2==0) )) -eq 1 ] && grep -q "already running" "$T/l1.out" "$T/l2.out" && echo "ok: simultaneous launches: exactly one ran" || { echo "FAIL: simultaneous launches r1=$r1 r2=$r2"; fail=1; }
expect ok "log: $T/logs/qwen-zz-" L
[ "$(ls "$T/logs" | grep -c '^qwen-zz-')" -ge 2 ] && echo "ok: separate log per run" || { echo "FAIL: logs reused: $(ls "$T/logs")"; fail=1; }
# relative overrides still work after the launcher moves into the worktree
( cd "$T" && env -u DRY_RUN PATH="$T/bin:$PATH" PM_MAIN=repo PM_ROOT=repo PM_LOGS=rel-logs BRANCH=task/zz-br BASE=main bash "$RW" qwen zz "$T/bullet.md" >/dev/null 2>&1 )
grep -qxF "# zz" "$T/ticket-seen.txt" && ls "$T/rel-logs" | grep -q '^qwen-zz-' && echo "ok: relative PM_MAIN/PM_LOGS resolved before cd" || { echo "FAIL: relative overrides"; fail=1; }
# paths containing spaces
git -C "$R" worktree add -q "$T/with space/held" feat/zz 2>/dev/null || { rm -rf "$WTR/feat-zz"; git -C "$R" worktree add -q "$T/with space/held" feat/zz; }
expect fail "checked out elsewhere: $T/with space/held" bash "$RW" qwen zz "$P"
exit $fail
