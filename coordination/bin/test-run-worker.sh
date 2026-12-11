#!/bin/bash
# Regression for run-worker.sh's guards, in a disposable repository (never touches the real checkout).
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"; RW="$HERE/run-worker.sh"
T="$(cd "$(mktemp -d)" && pwd -P)"; trap 'rm -rf "$T"' EXIT
R="$T/repo"; WTR="$T/custom-root"; mkdir -p "$WTR"
git init -q -b main "$R" && git -C "$R" commit -q --allow-empty -m init && git -C "$R" update-ref refs/remotes/origin/main HEAD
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
# paths containing spaces
git -C "$R" worktree add -q "$T/with space/held" feat/zz 2>/dev/null || { rm -rf "$WTR/feat-zz"; git -C "$R" worktree add -q "$T/with space/held" feat/zz; }
expect fail "checked out elsewhere: $T/with space/held" bash "$RW" qwen zz "$P"
exit $fail
