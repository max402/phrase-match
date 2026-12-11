# Local-model evaluation

Runs the Gemini example phrases from the private wiki through the local models and builds the results page. The GitHub repo is public, so phrase-level outputs, grades and the built page data live in a private directory outside the repo (on Maxim's Mac: `/Users/max/IdeaProjects/phrase-match.worktrees/eval-private/results`). Only the scripts and `summary.md` (aggregate figures) are committed, and every script refuses to write inside a Git checkout.

**History:** on 2026-12-11 phrase-level files (outputs, grades, condensed reports with Gemini reference text, page data) were pushed to the public `main`. PR 26 deletes them from the current tree only; they remain reachable in earlier commits until a separate, owner-approved history purge. PR 26 must merge before this tooling PR.

```bash
# Required: a wiki checkout that contains the evaluated corpus (the pinned submodule revision does not have it).
export PHRASES_FILE=/path/to/phrase-match-llm-wiki/raw/example-phrases-max.md.md
python3 coordination/eval/run_eval.py flash nothink /path/to/new-run/flash-nothink.jsonl   # resumable; never write into the graded snapshot
export EVAL_RESULTS=/path/to/eval-private/results     # graded snapshot, private
python3 coordination/eval/build_page_data.py          # writes $EVAL_RESULTS/page/ (data.json + a copy of index.html); refuses to write inside the repo
python3 -m http.server --bind 127.0.0.1 -d "$EVAL_RESULTS/page" 8765  # open http://127.0.0.1:8765/
```

`$EVAL_RESULTS` holds the graded snapshot: `graded-inputs.json` pins the SHA-256 of every graded output and grade file, and the builder refuses to run if any is missing or changed. Fresh runs go to another directory (`EVAL_RESULTS=` to build from it once graded). `grades.json`, `grades-retry.json` and `grading-summary.md` are the architect's grades. "Parsed JSON" counts answers that parsed, not shape-checked ones. Qwen4-with-reasoning times for re-run phrases are cumulative (both attempts).

Check: `coordination/eval/check_reorder.sh` rebuilds with the corpus reversed and verifies every grade stays with its phrase, and that a missing graded input fails the build. It writes only to a private temp dir.

The page computes every figure from the loaded phrases. The written recommendation, retry narrative and first-token claim show only for the pinned snapshot (`2026-12-11-gemini50`, 50 phrases); any other data gets a neutral heading. Checked by serving a 3-phrase copy with another snapshot name.

Checks: `coordination/eval/check_reorder.sh` (needs `EVAL_RESULTS` and `PHRASES_FILE`) covers reordering, missing or unpinned inputs, edited references, relabelled runs and incomplete snapshots; `node --test coordination/eval/page/render.test.mjs` covers malformed answers in the page.
