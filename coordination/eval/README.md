# Local-model evaluation (2026-12-11)

Maxim's 50 Gemini dictionary phrases (private wiki) were run through the Mac Studio Flash Next and M4 Qwen4 servers, and the architect graded each answer 0–5 against Gemini's reference. The aggregate results and the verdict are in [summary.md](summary.md).

This GitHub repo is public, and the phrase list, the Gemini references and every phrase-level output quote the private wiki. So the evaluation tools (runner, grading prompt, page builder, results page and their regression checks), the raw outputs, the grades and the built page live only on Maxim's Mac, in the local Git repo `/Users/max/IdeaProjects/phrase-match.worktrees/eval-private` (`tools/` and `results/`). They are not published.

**History:** on 2026-12-11 phrase-level files were pushed to the public `main`. PR 26 deletes them from the current tree only. They stay reachable in earlier commits until a separate, owner-approved history purge. PR 26 must merge before this PR. Then retarget this PR from `feat/remove-private-eval` to `main` and check that its diff no longer shows the private-data deletions before merging. The public deliverable of the evaluation is the aggregate [summary.md](summary.md).
