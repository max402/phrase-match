# PhraseMatch grading summary

**Use `flash-nothink` to draft cards for a curated cache.** All three runs fall short for standalone generation. Serve reviewed cards from the cache and queue misses for drafting and review before display.

| Run | Mean / 5 | Scores ≥4 | Hallucination flags | No valid JSON |
|---|---:|---:|---:|---:|
| `flash-nothink` | 3.42 | 27/50 | 12 | 0/50 |
| `qwen-nothink` | 2.46 | 12/50 | 36 | 4/50 |
| `qwen-think` | 2.00 | 22/50 | 4 | 25/50 |

Means use all 50 phrases, with missing or invalid answers scored 0. A flag counts once per answer for an invented expression presented as an established idiom, including in false-friend claims. Gemini supplied context. I graded meaning, register, and the naturalness of the leading variants independently.

## Five best and worst per run

For tied scores, best lists favor unflagged answers and worst lists favor flagged answers. Remaining ties follow phrase order. Scores are in parentheses.

### flash-nothink

- **Best** · P6 Итальянская забастовка (5) · P7 Кот из дома — мыши в пляс (5) · P12 Kuddelmuddel (5) · P19 Out of the Blue (5) · P23 Почивать на лаврах (5)
- **Worst** · P14 Кожаные мешки (1) · P24 Fünf Haare auf dem Kopf sind relativ wenig... (1) · P25 Омар Хайям: «Ты лучше голодай...» (1) · P27 Griff ins Klo (1) · P8 Через жопу (за виски) (2)

### qwen-nothink

- **Best** · P12 Kuddelmuddel (4) · P21 Театр абсурда (4) · P39 Порхай как бабочка, жаль как пчела (4) · P41 Купить кота в мешке (4) · P45 Время разбрасывать камни и время собирать камни (4)
- **Worst** · P4 Argentina Moment (0) · P16 Мыши плакали, кололись, но продолжали есть кактус (0) · P31 С ними кашу не сваришь (0) · P37 Mich hat's erwischt (0) · P10 Гиблый номер (Дохлый номер) (1)

### qwen-think

- **Best** · P28 И волки сыты, и овцы целы (5) · P35 Делать хорошую мину при плохой игре (5) · P41 Купить кота в мешке (5) · P42 Сарафанное радио (5) · P3 Как в сухую землю (Як в суху землю) (4)
- **Worst** · P2 Цирк уехал, клоуны остались (0) · P8 Через жопу (за виски) (0) · P10 Гиблый номер (Дохлый номер) (0) · P11 Что падает, то нужно ещё толкнуть (0) · P12 Kuddelmuddel (0)

## Failure patterns

- **Flash without reasoning** returned all 50 cards and produced 27 scores of 4 or 5. It sometimes promoted literal images to idioms (P8, P50) and misread cultural references outright (P14, P24, P25).
- **Qwen without reasoning** invented German sayings even when a direct equivalent exists, as in P35. It also replaced familiar meanings with elaborate wrong ones, as in the purported card game (P10) and the coconut story (P46).
- **Qwen with reasoning** averaged 4.00/5 on its 25 valid cards, with 22 scoring at least 4. Missing JSON on half the set makes this configuration unsuitable for handling live cache misses. Several valid cards still contain fabricated expressions (P1, P7, P26, P47).

## Qwen4 with reasoning after retry

The mean rose from 2.00 to **2.66/5** across all 50 phrases. **27/50** scored at least 4, with **9 hallucination flags** (5 new). Of the 25 retries, 10 yielded valid answers and 15 scored 0 under the original rubric. The 25 phrases without a retry retain their original grades.

The verdict stands. Use `flash-nothink` to draft cards for a curated cache. It averaged 3.42/5 and returned valid JSON for all 50 phrases. Standalone generation remains unsuitable.
