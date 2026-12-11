#!/bin/bash
# Usage: make-ticket.sh <ID> <spec file relative to main>  -> writes tickets/<ID>.md (spec + worker rules), atomically.
set -eu
ID="${1:?ID}"; SPEC="${2:?spec}"
[[ "$ID" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || { echo "bad ticket ID: $ID" >&2; exit 2; }
MAIN=/Users/max/IdeaProjects/phrase-match.worktrees/main
[ -f "$MAIN/$SPEC" ] || { echo "missing spec $MAIN/$SPEC" >&2; exit 2; }
mkdir -p "$MAIN/tickets"
TMP="$(mktemp "$MAIN/tickets/.$ID.XXXXXX")"
trap 'rm -f "$TMP"' EXIT
{ cat "$MAIN/$SPEC"; cat <<RULES

---
## Worker rules (coordinator)
- The launcher includes the architect design note (docs/architect/$ID.md) in your prompt when one exists. Read the plan sections the task references in docs/plan/poc-plan.md.
- The task's "Exact scope" is authoritative: edit only the paths it names. Outside that scope, do not edit docs/, tickets/ or coordination/.
- Write the tests the task asks for, run every command under "How to test" (skip only GUI 'open' steps, and say so), fix failures until they pass.
- Do not push, merge, rebase, or switch branches.
- In a fix round, the fix instructions appended to your prompt override this ticket wherever they specify scope, tests or the commit message.
- Commit on the current branch with the exact message from the Definition of done.
- End with a short report: files changed, test commands and results, anything you could not do and why.
RULES
  if [ -f "$MAIN/coordination/prompts/worker-env-notes.md" ]; then echo; echo "## Environment notes"; cat "$MAIN/coordination/prompts/worker-env-notes.md"; fi
} > "$TMP"
mv "$TMP" "$MAIN/tickets/$ID.md"; trap - EXIT
echo "$MAIN/tickets/$ID.md"
