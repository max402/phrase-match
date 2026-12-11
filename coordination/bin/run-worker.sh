#!/bin/bash
# Usage: run-worker.sh <flash|qwen> <T-NNN-slug> [extra prompt file]
# Runs a worker on task/<T-NNN-slug> in its own worktree based on local main.
set -u
W="$1"; TASK="$2"; EXTRA="${3:-}"
ROOT=/Users/max/IdeaProjects/phrase-match
LOGS=/Users/max/IdeaProjects/phrase-match.worktrees/logs
SPEC=docs/backlog/tasks/$TASK.md
PROMPT="You are a coding worker on PhraseMatch. Implement exactly the task in $SPEC (read it first, then the plan sections it references in docs/plan/poc-plan.md).
Rules:
- Work only in this worktree and only on the files the task scopes. Do not edit docs/ or coordination/ and do not touch other tasks' areas.
- Write the tests the task asks for, run every command under 'How to test' (skip only GUI 'open' steps, and say so), and fix failures until they pass.
- Do not push, merge, rebase, or switch branches.
- When everything passes, commit on the current branch with the exact message from the task's Definition of done.
- End with a short report: files changed, test commands and their results, anything you could not do and why."
if [ -n "$EXTRA" ]; then PROMPT="$PROMPT

$(cat "$EXTRA")"; fi
cd "$ROOT"
TOOLS="Read,Edit,Write,Glob,Grep,Bash(swift:*),Bash(git add:*),Bash(git commit:*),Bash(git status:*),Bash(git diff:*),Bash(git log:*),Bash(git rm:*),Bash(git mv:*),Bash(./gradlew:*),Bash(./gradlew *),Bash(cd:*),Bash(java:*),Bash(chmod:*),Bash(mkdir:*),Bash(ls:*),Bash(cat:*),Bash(head:*),Bash(tail:*),Bash(grep:*),Bash(find:*),Bash(plutil:*),Bash(./macos/scripts/*),Bash(bash:*),Bash(cp:*),Bash(mv:*),Bash(rm -rf ./*),Bash(codesign:*),Bash(curl:*),Bash(unzip:*),Bash(shasum:*),Bash(node:*),Bash(npm:*),Bash(npx:*),Bash(python3:*),Bash(psql:*),Bash(docker:*),Bash(echo:*),Bash(sed:*),Bash(wc:*),Bash(diff:*),Bash(touch:*),Bash(jq:*)"
exec "work-$W" -w "task/$TASK" --base "${BASE:-main}" "$PROMPT" --allowedTools "$TOOLS" --max-turns 200 > "$LOGS/$W-$TASK-$(date +%m%d-%H%M).log" 2>&1
