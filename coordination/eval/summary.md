# Local models vs Gemini references: aggregate results (2026-12-11)

50 phrases from Maxim's private Gemini dictionary, graded 0–5 by the architect against Gemini's reference answers. Phrase-level results are private (see README.md).

| Run | Mean / 5 | Scores ≥4 | Invented-idiom flags | Parsed JSON | Median total model time per phrase |
|---|---:|---:|---:|---:|---:|
| Mac Studio Flash Next, no reasoning | 3.42 | 27/50 | 12 | 50/50 | 29.4 s |
| M4 Qwen4, no reasoning | 2.46 | 12/50 | 36 | 46/50 | 11.7 s |
| M4 Qwen4, reasoning (incl. retry with 4× budget) | 2.66 | 27/50 | 9 | 35/50 | 71.4 s |

Timing: for each phrase, the time of every attempt is added (the first attempt plus any retry, successful or not), then the median is taken across phrases. Counting only the selected attempt would give 53.3 s for Qwen4 with reasoning.

Architect verdict: no local model is safe as a standalone generator; Flash Next without reasoning is usable as a drafting engine behind a reviewed card cache. Flash Next with reasoning was stopped after 8 phrases (2–3 min each, mostly out of budget).
