#!/bin/bash
# Usage: run-worker.sh <flash|qwen> <ID> [fix prompt file]
#   New work: branch feat/<ID> from main. Fix round (prompt file given): the branch must already exist;
#   BRANCH=task/<ID>-<slug> selects a legacy branch that predates the feat/ convention.
# Maxim's rules (2026-12-11): one ticket ID everywhere: tickets/<ID>.md, branch feat/<ID>, -t <ID>.
# Starts work only through work-qwen / work-flash so the run is logged by `lw`.
# The architect's design note docs/architect/<ID>.md (committed or not) from the coordinator checkout
# is always included in the prompt. DRY_RUN=1 validates and prints the plan without launching.
# New branches start from origin/main (fetched first): local main is an integration checkout that can hold
# work still under review. BASE=<ref> overrides, e.g. to stack on another open PR's branch.
# PM_MAIN / PM_ROOT / PM_WTROOT / PM_LOGS override the paths (used by test-run-worker.sh).
set -u
# Repository-local Git variables (GIT_DIR, GIT_INDEX_FILE, GIT_WORK_TREE, ...) would redirect every Git command,
# here and in the worker, to another checkout. Clear them before the first Git command; the worker inherits this.
for v in $(git rev-parse --local-env-vars 2>/dev/null) GIT_CEILING_DIRECTORIES GIT_DISCOVERY_ACROSS_FILESYSTEM; do unset "$v"; done
W="${1:?worker}"; ID="${2:?ticket ID}"; EXTRA="${3:-}"
MAIN="${PM_MAIN:-/Users/max/IdeaProjects/phrase-match.worktrees/main}"
ROOT="${PM_ROOT:-/Users/max/IdeaProjects/phrase-match}"
WTROOT="${PM_WTROOT:-/Users/max/IdeaProjects/phrase-match.worktrees}"
LOGS="${PM_LOGS:-$WTROOT/logs}"
# Resolve overrides against the invocation directory now: the worker later runs inside the feature worktree.
abs(){ case "$1" in /*) printf '%s' "$1";; *) printf '%s/%s' "$PWD" "$1";; esac; }
MAIN="$(abs "$MAIN")"; ROOT="$(abs "$ROOT")"; WTROOT="$(abs "$WTROOT")"; LOGS="$(abs "$LOGS")"
git -C "$ROOT" rev-parse --git-dir >/dev/null 2>&1 || { echo "not a git repository: $ROOT" >&2; exit 2; }
case "$W" in flash|qwen) ;; *) echo "unknown worker: $W" >&2; exit 2;; esac
[[ "$ID" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || { echo "bad ticket ID: $ID" >&2; exit 2; }
TICKET="$MAIN/tickets/$ID.md"
[ -f "$TICKET" ] || { echo "missing ticket $TICKET" >&2; exit 2; }
BR="${BRANCH:-feat/$ID}"
case "$BR" in
  "feat/$ID"|"task/$ID-"*) ;;
  *) echo "branch $BR is not this ticket's (feat/$ID or task/$ID-*)" >&2; exit 2 ;;
esac
PROMPT_ADD=""
NOTE="$MAIN/docs/architect/$ID.md"
if [ -e "$NOTE" ]; then
  [ -f "$NOTE" ] && [ -r "$NOTE" ] && [ -s "$NOTE" ] || { echo "design note exists but is not a readable, non-empty file: $NOTE" >&2; exit 2; }
  NOTE_TEXT="$(cat "$NOTE")" || { echo "cannot read design note $NOTE" >&2; exit 2; }
  PROMPT_ADD="## Architect design note (docs/architect/$ID.md)
$NOTE_TEXT"
fi
if [ -n "$EXTRA" ]; then
  FIX="$(cat "$EXTRA")" || { echo "cannot read fix prompt $EXTRA" >&2; exit 2; }
  [ -n "$FIX" ] || { echo "empty fix prompt $EXTRA" >&2; exit 2; }
  git -C "$ROOT" rev-parse --verify -q "refs/heads/$BR" >/dev/null || { echo "fix round needs existing branch $BR" >&2; exit 2; }
  PROMPT_ADD="${PROMPT_ADD:+$PROMPT_ADD

}## Fix instructions ($(basename "$EXTRA"))
These fix instructions override the ticket wherever they specify scope, tests or the commit message.

$FIX"   # fixed heading first: the prompt can never start with "-" and be read as a CLI flag
fi
# The worker puts its worktree at <WORKER_WORKTREE_ROOT>/<branch with / and space -> ->; we pass that root explicitly.
# Physical path, as git reports worktrees. Dry runs only resolve what already exists (no mkdir).
if [ -e "$WTROOT" ] && [ ! -d "$WTROOT" ]; then echo "worktree root is not a directory: $WTROOT" >&2; exit 2; fi
if [ -d "$WTROOT" ]; then
  WTROOT="$(cd "$WTROOT" && pwd -P)" || { echo "cannot resolve worktree root $WTROOT" >&2; exit 2; }
elif [ -n "${DRY_RUN:-}" ]; then
  P="$(cd "$(dirname "$WTROOT")" 2>/dev/null && pwd -P)" || { echo "unusable worktree root $WTROOT" >&2; exit 2; }
  WTROOT="$P/$(basename "$WTROOT")"
else
  mkdir -p "$WTROOT" || { echo "cannot create worktree root $WTROOT" >&2; exit 2; }
  WTROOT="$(cd "$WTROOT" && pwd -P)" || { echo "cannot resolve worktree root $WTROOT" >&2; exit 2; }
fi
export WORKER_WORKTREE_ROOT="$WTROOT"
WT="$WTROOT/$(printf '%s' "$BR" | tr '/ ' '--')"
LIST="$(git -C "$ROOT" worktree list --porcelain)" || { echo "cannot list worktrees of $ROOT" >&2; exit 2; }
# Porcelain lines are "worktree <path>" / "branch <ref>"; keep everything after the first space (paths may contain spaces).
HELD="$(printf '%s\n' "$LIST" | awk -v b="branch refs/heads/$BR" 'index($0,"worktree ")==1{w=substr($0,10)} $0==b{print w}')"
if [ -n "$HELD" ] && [ "$HELD" != "$WT" ]; then echo "$BR is checked out elsewhere: $HELD" >&2; exit 2; fi
if printf '%s\n' "$LIST" | grep -qxF "worktree $WT"; then
  [ "$(git -C "$WT" symbolic-ref -q --short HEAD)" = "$BR" ] || { echo "worktree $WT is not on $BR" >&2; exit 2; }
elif [ -e "$WT" ]; then echo "$WT exists but is not a worktree" >&2; exit 2; fi
if ! git -C "$ROOT" rev-parse --verify -q "refs/heads/$BR" >/dev/null; then
  if [ -z "${BASE:-}" ]; then
    BASE=origin/main
    if [ -n "${DRY_RUN:-}" ]; then FETCH_NOTE="; would fetch origin main"   # dry runs stay read-only and offline
    else git -C "$ROOT" fetch -q --no-recurse-submodules origin main || { echo "cannot fetch origin main" >&2; exit 2; }; fi
  fi
  git -C "$ROOT" rev-parse --verify -q "$BASE^{commit}" >/dev/null || { echo "base $BASE does not exist" >&2; exit 2; }
fi
if [ -n "${DRY_RUN:-}" ]; then
  if [ -n "${DRY_RUN_PROMPT:-}" ]; then printf '%s\n' "--- prompt addition ---" "${PROMPT_ADD:-}" "--- end ---"; fi   # tests: what the worker would get
  echo "ok: $W $ID on $BR${BASE:+ (new, from $BASE)} in $WT; design note: $([ -f "$NOTE" ] && echo included || echo none)${FETCH_NOTE:-}"; exit 0
fi
# Prepare the worktree here (literal path checks above), then run the worker inside it without -w,
# so the worker never repeats the check with its own path matching.
if [ ! -d "$WT" ]; then
  if git -C "$ROOT" rev-parse --verify -q "refs/heads/$BR" >/dev/null; then git -C "$ROOT" worktree add -q "$WT" "$BR"
  else git -C "$ROOT" worktree add -q -b "$BR" "$WT" "$BASE"; fi || { echo "cannot create worktree $WT" >&2; exit 2; }
fi
[ "$(git -C "$WT" symbolic-ref -q --short HEAD)" = "$BR" ] || { echo "worktree $WT is not on $BR" >&2; exit 2; }
# The target must be its own top level and share the repository's common Git directory.
[ "$(cd "$(git -C "$WT" rev-parse --show-toplevel)" && pwd -P)" = "$WT" ] || { echo "worktree $WT is not a checkout top level" >&2; exit 2; }
[ "$(cd "$(git -C "$WT" rev-parse --path-format=absolute --git-common-dir)" && pwd -P)" = "$(cd "$(git -C "$ROOT" rev-parse --path-format=absolute --git-common-dir)" && pwd -P)" ] || { echo "worktree $WT belongs to another repository" >&2; exit 2; }
cd "$WT" || { echo "cannot cd to $WT" >&2; exit 2; }
TOOLS="Read,Edit,Write,Glob,Grep,Bash(swift:*),Bash(git add:*),Bash(git commit:*),Bash(git status:*),Bash(git diff:*),Bash(git log:*),Bash(git rm:*),Bash(git mv:*),Bash(./gradlew:*),Bash(./gradlew *),Bash(cd:*),Bash(java:*),Bash(chmod:*),Bash(mkdir:*),Bash(ls:*),Bash(cat:*),Bash(head:*),Bash(tail:*),Bash(grep:*),Bash(find:*),Bash(plutil:*),Bash(./macos/scripts/*),Bash(bash:*),Bash(cp:*),Bash(mv:*),Bash(rm -rf ./*),Bash(codesign:*),Bash(curl:*),Bash(unzip:*),Bash(shasum:*),Bash(node:*),Bash(npm:*),Bash(npx:*),Bash(python3:*),Bash(psql:*),Bash(docker:*),Bash(echo:*),Bash(sed:*),Bash(wc:*),Bash(diff:*),Bash(touch:*),Bash(jq:*)"
mkdir -p "$LOGS" || { echo "cannot create log dir $LOGS" >&2; exit 2; }
# One worker per worktree: an advisory flock on a stable file, held on fd 9 by this launcher and inherited by the
# worker, so it lasts for the worker's lifetime and is released by the kernel when both exit (no stale-lock guessing).
LOCKFILE="$(git -C "$WT" rev-parse --path-format=absolute --git-dir)/run-worker.lock"
exec 9>>"$LOCKFILE" || { echo "cannot open lock file $LOCKFILE" >&2; exit 2; }
perl -e 'open(my $f, ">&=", 9) or exit 2; use Fcntl qw(:flock); flock($f, LOCK_EX | LOCK_NB) or exit 1' \
  || { echo "a worker is already running in $WT" >&2; exit 2; }
LOG="$(mktemp "$LOGS/$W-$ID-$(date +%m%d-%H%M)-XXXXXX")" && mv "$LOG" "$LOG.log" && LOG="$LOG.log" || { echo "cannot create a log file in $LOGS" >&2; exit 2; }
echo "log: $LOG"
if [ -n "$PROMPT_ADD" ]; then
  "work-$W" -t "$ID" -f "$TICKET" "$PROMPT_ADD" --allowedTools "$TOOLS" --max-turns 200 > "$LOG" 2>&1
else
  "work-$W" -t "$ID" -f "$TICKET" --allowedTools "$TOOLS" --max-turns 200 > "$LOG" 2>&1
fi
