Paths: $EVAL_RESULTS is the private results directory outside the repo (see coordination/eval/README.md); never write grades or reports into the public repo.

You are grading local LLM answers for PhraseMatch (cross-lingual idiom equivalents) against reference answers from Gemini.
Read $EVAL_RESULTS/condensed.md. For each phrase P1..P50 it has the Gemini reference and three runs: flash-nothink (Mac Studio Qwen3.8 Flash Next, no reasoning), qwen-nothink (M4 Qwen4 35B-A3B, no reasoning), qwen-think (same, with reasoning).
Use your own knowledge of Russian, Ukrainian, German and English idioms. The Gemini reference is a guide, not ground truth.
For each run and phrase give a score 0–5:
5 = correct meaning and top variants are real, natural idioms a native speaker would use; 4 = good, minor issues; 3 = usable but misses the best idiom or has one dubious variant; 2 = partly wrong or mostly literal; 1 = wrong meaning or mostly invented idioms; 0 = no answer.
Flag HALLUCINATION when a run presents a non-existent idiom as a real one (e.g. an invented German saying).
Write $EVAL_RESULTS/grades.json as {"P1": {"phrase": "...", "flash-nothink": {"score": n, "note": "<=20 words"}, "qwen-nothink": {...}, "qwen-think": {...}}, ...}
and $EVAL_RESULTS/grading-summary.md with: average score per run, count of scores >=4, count of hallucination flags per run, the 5 best and 5 worst phrases per run, typical failure patterns, and a verdict: is any local model good enough as the PhraseMatch generator (alone, or behind a stored/curated card cache), and which configuration you recommend. Be concise and concrete. Do not modify other files.
