#!/bin/bash
# Usage: make-ticket.sh <ID> <spec file relative to main>  -> writes tickets/<ID>.md (spec + worker rules), atomically.
set -eu
ID="${1:?ID}"; SPEC="${2:?spec}"
[[ "$ID" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || { echo "bad ticket ID: $ID" >&2; exit 2; }
MAIN="${PM_MAIN:-/Users/max/IdeaProjects/phrase-match.worktrees/main}"
[ -f "$MAIN/$SPEC" ] || { echo "missing spec $MAIN/$SPEC" >&2; exit 2; }
mkdir -p "$MAIN/tickets"
TMP="$(mktemp "$MAIN/tickets/.$ID.XXXXXX")"
trap 'rm -f "$TMP"' EXIT
# Rebase relative Markdown links from the spec's directory to tickets/, so plan and fixture links still resolve.
rebase_links(){ python3 - "$MAIN" "$MAIN/$SPEC" <<'PY'
import os, re, sys
main, spec = sys.argv[1], sys.argv[2]
src, dst = os.path.dirname(spec), os.path.join(main, "tickets")
def fix(m):
    text, target = m.group(1), m.group(2)
    if re.match(r"^(?:[a-z][a-z0-9+.-]*:|#|/)", target): return m.group(0)
    path, frag = (target.split("#", 1) + [""])[:2]
    new = os.path.relpath(os.path.normpath(os.path.join(src, path)), dst)
    return f"[{text}]({new}{'#' + frag if frag else ''})"
sys.stdout.write(re.sub(r"\[([^\]]*)\]\(([^)\s]+)\)", fix, open(spec, encoding="utf-8").read()))
PY
}
{ rebase_links || exit 2; cat <<RULES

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
