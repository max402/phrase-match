You are the architect of PhraseMatch. Read docs/plan/poc-plan.md, docs/plan/decisions-for-maxim.md (including "Maxim's answers (2026-12-11)"), docs/backlog/BACKLOG.md and the task specs in docs/backlog/tasks/. Also read coordination/eval/summary.md (local-model evaluation, aggregate figures).

Maxim confirmed the product order: macOS PoC first, then the web app, then Android. The PoC is nearly done: everything left (T-015..T-019) waits on T-008 (lookup HTTP/SSE, in progress).

Refine the backlog:
1. Add the web-phase tasks (T-020 onward) as specs in docs/backlog/tasks/ in the same format as existing ones (Goal, Exact scope, Out of scope, How to test, Branch name, Definition of done), each doable by one worker in 1–4 h, with clear dependencies. Mark which ones can start NOW without T-008 (e.g. against contract fixtures or the merged card/history API) so the idle worker (qwen, faster, good at well-scoped UI/client tasks) has work. Keep T-015 browser companion consistent with these, or fold it in, and say which.
2. Update docs/backlog/BACKLOG.md rows for new tasks (owner flash or qwen, deps, status ready/blocked).
3. Note in decisions-for-maxim.md any new decision Maxim must make for the web phase (framework/hosting/auth), each with options and a recommendation, kept short. Local-model verdict: Flash Next as draft engine behind a reviewed cache is pending Maxim's call; do not assume it.
Only edit docs/. End with a short summary listing the new tasks and which are ready now.
