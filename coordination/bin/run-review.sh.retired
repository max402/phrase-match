#!/bin/bash
# Usage: run-review.sh <T-NNN-slug> <round> "<coordinator test results>"
# Architect reviews task/<slug> against its spec. Read-only; verdict in logs/review-<slug>-<round>.out
set -u
TASK="$1"; ROUND="$2"; TESTS="$3"
WT=/Users/max/IdeaProjects/phrase-match.worktrees/task-$TASK
LOGS=/Users/max/IdeaProjects/phrase-match.worktrees/logs
PROMPT="You are the ARCHITECT of PhraseMatch reviewing a worker's implementation of $TASK (review round $ROUND).
You are in the task worktree on branch task/$TASK. Spec: docs/backlog/tasks/$TASK.md; plan: docs/plan/poc-plan.md.
Review with: git diff main...HEAD (and git log main..HEAD). Check: matches the spec's scope and acceptance criteria, consistency with the plan/contract, correctness, test quality, no out-of-scope edits, no secrets, maintainability for later tasks.
The coordinator already ran the task's test commands outside your sandbox: $TESTS
Do NOT modify files. Output, as your final message, exactly this structure:
VERDICT: APPROVE | CHANGES_REQUESTED
MUST_FIX: numbered list of concrete required changes (file + what to change), or 'none'
NICE_TO_HAVE: short list or 'none'
NOTES_FOR_BACKLOG: anything later tasks or the plan must account for, or 'none'"
cd "$WT" && codex exec --skip-git-repo-check -s read-only -C "$WT" -o "$LOGS/review-$TASK-$ROUND.out" "$PROMPT" < /dev/null > "$LOGS/review-$TASK-$ROUND.log" 2>&1
