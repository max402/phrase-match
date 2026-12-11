# PhraseMatch dev loop — status log

Coordinator: Claude (project thread). Architect: Codex (`codex exec`). Worker 1: `work-flash` (smarter, slower). Worker 2: `work-qwen` (faster).

Loop: architect plans backlog → coordinator assigns tasks → worker implements + tests + commits on its own branch/worktree (`../phrase-match.worktrees/<branch>`) → architect reviews → worker fixes → architect merges to `main` (local) → next task.

Integration checkout for `main`: `../phrase-match.worktrees/main`. Merges stay local; nothing is pushed to the remote `main` without Maxim's OK.

## Log

- 2026-12-11 01:45 CET — Loop set up. Local `main` fast-forwarded to `PHR-7_Architecture` (wiki submodule commit). Both worker servers answer (flash-next, qwen4). Architect briefed for PoC planning (`prompts/001-architect-plan.md`).
