# Local-model evaluation (2026-12-11)

Maxim's 50 Gemini dictionary phrases (private wiki) were run through the Mac Studio Flash Next and M4 Qwen4 servers, and the architect graded each answer 0–5 against Gemini's reference. The aggregate results and the verdict are in [summary.md](summary.md).

This GitHub repo is public, and the phrase list, the Gemini references and every phrase-level output quote the private wiki. Those data files (model outputs, grades, condensed reports, page data) are kept on Maxim's Mac, in the local Git repo `/Users/max/IdeaProjects/phrase-match.worktrees/eval-private` (`results/`). The evaluation tools (runner, grading prompt, page builder, results page and their checks) quote no private text; they moved there too only because they are useless without the data. `summary.md` is the sole public deliverable of the evaluation.

**History and merge runbook:** on 2026-12-11 phrase-level data files were pushed to the public `main`. PR 26 deletes them from the current tree only. Earlier copies remain reachable in Git history until a separate, owner-approved cleanup; the inventory for that is kept privately with the data.

1. Before any push to GitHub, fetch GitHub `main` (`git fetch --no-recurse-submodules origin main`, which must succeed) and run `coordination/bin/check-public-branch.sh <ref> "$(git rev-parse FETCH_HEAD)"` with that fetched SHA as the base (regression: `coordination/bin/test-check-public-branch.sh`). It fails if the branch tip, or any commit not yet on `origin/main`, adds or changes `coordination/eval/results/` or `coordination/eval/page/data.json`.
2. Merge PR 26 first.
3. Then merge the new `origin/main` into `feat/batch-mac` (#23), `feat/batch-backend-web` (#24) and `feat/batch-docs-eval` (#25), an ordinary merge with no force-push, so their tips no longer carry the data files. Retarget #25 to `main`.
4. Re-run the check on each branch and confirm each PR's three-dot diff shows no `coordination/eval/results/` or `page/data.json` changes before asking for the merge.
5. T-008 is rebuilt as `feat/T-008` from the updated #24 branch (or `main` once #24 merges) and checked the same way.
