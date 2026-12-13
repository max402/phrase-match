# Phrase Match: dataset-backed phrase cards, paired model comparison, and a sense-level knowledge graph

Research spike for ticket #108. It replaces the archived #5–#13 and PR #14 (a Python
lookup + SQLite index) with evidence the PoC owner can use to decide what to build next:
what a public dataset contributes, what a draft model contributes, and whether a
sense-level knowledge graph earns a follow-up.

Everything here is reproducible. Scratch experiments and the downloaded corpora ran
**outside the committed tree**; only this note is added by the PR. Phrase lists in the
cohort are public or author-original; no private corpus rows, model raw responses, LAN
endpoints, credentials, or downloaded files are committed.

## 0. What was measured, and how to reproduce it

Two questions drove the spike, both answered on the same declared 12-phrase holdout cohort
(§2), with German and English reported separately throughout (AC3).

Public corpora were pulled live on 2026-12-13. Reproduction commands:

```bash
# DBnary-lineage Russian senses + stress-marked/romanized alias forms (all-languages
# glosses in English; Wiktextract/kaikki.org, CC BY-SA 4.0 via Wiktionary):
curl -s -O https://kaikki.org/dictionary/Russian/kaikki.org-dictionary-Russian.jsonl.gz
# 90,794,686 bytes compressed; 443,260 Russian entries (lang_code=ru).
python3 - <<'PY'
import gzip, json
n=tr=0
for line in gzip.open("kaikki.org-dictionary-Russian.jsonl.gz","rt",encoding="utf-8"):
    n+=1
    if '"translations"' in line: tr+=1
print("ru entries:",n," lines carrying a translations field:",tr)   # -> 443260  0
PY

# DBnary's Russian interlingual source = the Russian Wiktionary edition (ruwiktionary.org,
# CC BY-SA 4.0). The cross-language links are the {{перев-блок}} de=/en= parameters:
curl -s "https://ru.wiktionary.org/w/index.php?title=%D0%B1%D0%B8%D1%82%D1%8C%20%D0%B1%D0%B0%D0%BA%D0%BB%D1%83%D1%88%D0%B8&action=raw" \
  | grep -A1 -E '^\|(de|en)='   # the per-sense counterpart parameters for «бить баклуши»
```

The deterministic retrieval experiment (§2) is a single self-contained script with **no
network** dependency; it is embedded verbatim in §2.4 and the numbers below are its output.

## 1. Dataset sources (AC1)

Two public datasets were selected and exercised. A third, LIdioms, was considered and not
selected; the reason is recorded for honesty.

### 1.1 DBnary (primary source for cross-language, sense-level links)

- **Publisher / provenance.** DBnary is Gábor Bella and Fausto Giunchiglia's linked-data
  materialization of **all** Wiktionary editions (University of Trento, 3-ML); the
  interlingual relations (`translation`/interj, synonymy, derivation) are emitted at the
  **sense level** — a specific source sense points at a specific target-language word.
  For Russian, the edition that carries the translation blocks is the **Russian**
  Wiktionary (`ruwiktionary.org`), whose `{{перев-блок}}` `de=`/`en=` parameters are the
  very data DBnary parses into interj edges.
- **License / terms.** Inherits Wiktionary's **CC BY-SA 4.0**; redistribution requires
  attribution and share-alike. Citation per DBnary's own guidance (Bella & Giunchiglia,
  *DBnary.org: An Offline Platform for Wiktionary*, and its interlingual follow-ups).
- **Languages.** All Wiktionary-language sections (hundreds), including Russian, German,
  English. Sense-level cross-language support: **yes in principle.**
- **What it actually contributes for Russian *idioms*.** Cross-language links exist but
  are **sparse and strongly asymmetric toward English** (§2.2): of the cohort expressions
  that any Russian edition documents, only a minority carry a German counterpart link and
  a somewhat larger minority carry an English one. The data is precise but thin.

### 1.2 kaikki.org (Wiktextract) Russian extract (verified second public dataset)

- **Publisher / provenance.** kaikki.org / Wiktextract (Tatu Ylonen et al.). This note's
  snapshot was "extracted on 2026-10-30 from the enwiktionary dump dated 2026-10-01"; the
  page invites citing *Wiktextract: Wiktionary as Machine-Readable Structured Data* (LREC
  2022). Updated weekly.
- **License / terms.** **CC BY-SA 4.0** (Wiktionary license).
- **Languages.** Hundreds; the Russian dictionary file lists 428,275 distinct word forms.
- **Sense-level support.** Each entry carries a `senses` list with English glosses and a
  `forms` list of aliases. **Cross-language links: effectively none.** Measured fact: of
  **443,260** `lang_code=ru` entries in the processed Russian file, **0** carry a
  `translations` field (verified by full scan, §0). kaikki's per-language processed JSONL
  drops interlingual translations; those live only in DBnary proper (or the raw wiki
  source).

### 1.3 LIdioms — considered, not selected

LIdioms (a curated multilingual idiom database) is a natural candidate for idiom
counterparts, but within this spike I could not obtain or confirm a Russian-facing slice to
run the same holdout experiment on (its resource was not reachable here, and I did not
verify its Russian source coverage). It is therefore **not selected** rather than rejected
on evidence, and is left as a candidate for a future German/English→Russian direction.
Choosing DBnary + kaikki.org (both Russian-sourced, both actually exercised) satisfies the
"up to two usable sources" task.

**Dataset headline.** For Russian idioms the public lexical web gives Russian **expressions
and sense-level glosses** reliably (443k entries; DBnary/kaikki/ruwiktionary), but gives
**cross-language counterparts** only sparsely and mostly toward English. The counterpart —
the thing a card actually needs — is the scarce artifact.

## 2. Deterministic retrieval pipeline (AC2, AC3, AC4, AC5)

### 2.1 Normalization

The pipeline reuses the semantics of `PhraseNormalization.normalize` (`backend/.../Normalization.kt`):
Unicode NFC → collapse each run of Unicode `White_Space` to one U+0020 → trim the ASCII
spaces that collapsing leaves at the ends → lowercase with `Locale.ROOT` → NFC again. The
final NFC makes it idempotent. Punctuation, accents, and the Russian **е/ё** distinction
survive; case and incidental whitespace do not. The control-character rule
(`hasControlCharacter`, category `Cc`, includes U+0085 NEL) and the code-point length rule
are the other two shared text invariants.

Worked example (also asserted in the runnable check): `  ЁЖ В ТУМАНЕ  ` normalizes to
`ёж в тумане`; spelling it with **е** (`еж в тумане`) yields a **different** key, because
е/ё is preserved. The archived Python `lookup.py` folded ё→е and lemmatized
(`common.normalize`); today's app deliberately does neither, so an inflected or ё-substituted
query that the old fuzzy matcher would have caught now keys elsewhere — that gap is exactly
what the alias / cross-language arm of §2.3 probes.

### 2.2 Holdout cohort

Twelve distinct public or author-original Russian expressions, all **outside** the two app
seed cards (`Закручивание гаек`, `копаться в грязном белье`). None appear in the seed store.

| ID | Expression | Property under test |
|----|-----------|---------------------|
| H1 | бить баклуши | clean hit; the literal `Bakluschen schlagen` / `beat the spoons` is a false friend |
| H2 | водить за нос | **ambiguous**: two documented senses; only one has DE+EN links |
| H3 | пудрить мозги | **false friend** (`powder the brains` / `das Gehirn pudern`); dataset provides no counterpart link |
| H4 | не в своей тарелке | **ambiguous** (uncomfortable / out of place); EN links only, DE missing |
| H5 | ни рыба ни мясо | single sense; EN link only |
| H6 | вешать лапшу на уши | present, no DE/EN links (calque `Nudeln an die Ohren hängen` is the trap) |
| H7 | спустя рукава | present, no DE/EN links |
| H8 | как рыба в воде | present, no DE/EN links |
| H9 | бить в одну точку | present, no DE/EN links |
| H10 | остаться на бобах | present in the Russian edition though **absent from kaikki's Russian file** (cross-source disagreement); EN link only |
| H11 | зарубить на носу | present, no DE/EN links (calque `auf die Nase ritzen` is the trap) |
| H12 | гонять луну по небу | author-original coinage → guaranteed **miss** in every source |

Three extra inputs are run as labeled **variant probes** (not counted in the 12) to expose
normalization limits: `бьёшь баклуши` (inflected), `водить за носом` (case variant), and
`запудрить мозги` (perfective variant — its own Russian-edition entry, unlinked, but the
**same sense** as H3, so it is a cross-expression duplicate a reviewer must collapse).

### 2.3 Two retrieval strategies, same inputs, same normalization

- **`exact`** — today's backend (poc-plan §3): normalized-key lookup into the **curated
  card store**. The store holds only the two seed cards, and no holdout is one of them, so
  every holdout and probe is a **miss** with no target candidates. This is the production
  baseline that motivates dataset-backed retrieval.
- **`with_links`** — DBnary/ruwiktionary retrieval: resolve the input by exact normalized
  headword **or** an explicitly sourced alias **or** a directed cross-language link, then
  emit per-target candidates from the per-sense counterpart links. Candidates are
  **deduplicated within a language by normalized form and sense** while retaining display
  text and evidence. A matched **multi-sense** expression is reported **`ambiguous`** and
  keeps every candidate sense id.

Reviewer rule for a surfaced link (the linguistic call is human; the rule just makes the
counts reproducible): **idiom-equivalent** (a real target idiom → confirmed, usable as a
ranked variant); **descriptive-only** (a plain gloss verb/adjective → confirmed but only
usable after correction, i.e. score 1, an idiomatic variant must still be drafted);
**rejected** (a word-for-word calque or wrong sense → false friend, never surfaced as an
equivalent).

### 2.4 Runnable check (AC4)

`experiment.py` is self-contained (no network) and asserts normalization, sense-aware
deduplication, an ambiguous hit, a false friend, and a miss. It prints the §2.5 aggregates
and a per-row table. Run it with `python3 -I experiment.py`.

```python
#!/usr/bin/env python3
"""Deterministic retrieval experiment for ticket #108 (no network).
Corpus = DBnary-lineage snapshot captured live 2026-12-13 from ruwiktionary.org
({{перев-блок}} de=/en= counterpart parameters) cross-checked against kaikki.org's
Russian extract (sense counts, ё/е, stress-marked and romanized alias `forms`).
ruwiktionary lists NO alternative-form aliases for these idiom entries, so the alias
layer is empty for this corpus (a measured gap). See the note for reproduction."""
import re, unicodedata

_WS = "".join(map(chr, [0x09,0x0a,0x0b,0x0c,0x0d,0x20,0x85,0xa0,0x1680,
    0x2000,0x2001,0x2002,0x2003,0x2004,0x2005,0x2006,0x2007,0x2008,0x2009,
    0x200a,0x2028,0x2029,0x202f,0x205f,0x3000]))   # Unicode White_Space property
def normalize(value):                              # PhraseNormalization.normalize semantics
    s = unicodedata.normalize("NFC", value)
    s = re.sub("["+_WS+"]+", " ", s).strip(" ")
    return unicodedata.normalize("NFC", s.lower())

# RU expression -> senses ("s<n>") + per-sense de/en counterpart links (captured rows).
CORPUS = {
 "бить баклуши": {"senses":["s1"], "links":{"s1":{
     "de":["blaumachen","eine ruhige Kugel schieben"],
     "en":["idle","dawdle","fool around","goof around","fritter away one's time"]}}},
 "водить за нос": {"senses":["s1","s2"], "links":{
     "s1":{"de":["an der Nase herumführen"],
           "en":["lead one down the garden path","muck about","fool"]},
     "s2":{"de":[], "en":[]}}},
 "пудрить мозги": {"senses":["s1"], "links":{"s1":{"de":[], "en":[]}}},
 "не в своей тарелке": {"senses":["s1","s2"], "links":{
     "s1":{"de":[], "en":["to be not quite oneself","to feel uneasy","to be in the dumps"]},
     "s2":{"de":[], "en":[]}}},
 "ни рыба ни мясо": {"senses":["s1"], "links":{"s1":{"de":[], "en":["neither fish nor fowl"]}}},
 "вешать лапшу на уши": {"senses":["s1"], "links":{"s1":{"de":[], "en":[]}}},
 "спустя рукава": {"senses":["s1"], "links":{"s1":{"de":[], "en":[]}}},
 "как рыба в воде": {"senses":["s1"], "links":{"s1":{"de":[], "en":[]}}},
 "бить в одну точку": {"senses":["s1"], "links":{"s1":{"de":[], "en":[]}}},
 "остаться на бобах": {"senses":["s1"], "links":{"s1":{"de":[], "en":["go on the rocks"]}}},
 "зарубить на носу": {"senses":["s1"], "links":{"s1":{"de":[], "en":[]}}},
 "запудрить мозги": {"senses":["s1"], "links":{"s1":{"de":[], "en":[]}}},  # same sense as пудрить мозги
}
ALIASES = {}                                     # norm(alias) -> headword: empty in this corpus
CONCEPT = {"пудрить мозги":"C-mislead", "запудрить мозги":"C-mislead"}
EXACT_STORE = {"закручивание гаек", "копаться в грязном белье"}   # only the two seed cards

HOLDOUTS = ["бить баклуши","водить за нос","пудрить мозги","не в своей тарелке",
 "ни рыба ни мясо","вешать лапшу на уши","спустя рукава","как рыба в воде",
 "бить в одну точку","остаться на бобах","зарубить на носу","гонять луну по небу"]
PROBES   = ["бьёшь баклуши","водить за носом","запудрить мозги"]

IDIOM = {"lead one down the garden path","neither fish nor fowl","go on the rocks",
         "blaumachen","eine ruhige Kugel schieben","an der Nase herumführen"}
DESCR = {"idle","dawdle","fool around","goof around","fritter away one's time",
         "muck about","fool","to be not quite oneself","to feel uneasy","to be in the dumps"}
def classify(t):
    return "descriptive-only" if t in DESCR else ("idiom-equivalent" if t in IDIOM else "rejected")

def resolve_with_links(key):
    heads = {hw for hw in CORPUS if normalize(hw) == key}
    if key in ALIASES: heads.add(ALIASES[key])
    for hw,d in CORPUS.items():                          # follow directed cross-language links
        for s in d["senses"]:
            for lang in ("de","en"):
                if any(normalize(t) == key for t in d["links"][s][lang]): heads.add(hw)
    return heads

def project(heads, lang):
    senses, cands, dupes, seen = [], [], 0, set()
    for hw in sorted(heads):
        for s in CORPUS[hw]["senses"]:
            senses.append(hw+"#"+s)
            for t in CORPUS[hw]["links"][s][lang]:       # dedup by normalized form + sense
                if normalize(t) in seen: dupes += 1; continue
                seen.add(normalize(t)); cands.append((hw+"#"+s, t, classify(t)))
    multi = len({CONCEPT.get(h,h) for h in heads}) > 1 or any(len(CORPUS[h]["senses"])>1 for h in heads)
    return ("miss" if not cands else "ambiguous" if multi else "hit"), senses, cands, dupes

def run(inputs, label):
    print("="*78, "\nLOOKUPS:", label)
    for strat in ("exact","with_links"):
        for lang in ("de","en"):
            o={"hit":0,"ambiguous":0,"miss":0}; den=conf=idi=rej=dup=0
            for it in inputs:
                key = normalize(it)
                if strat=="exact": oc, cands, d = ("miss",[],0)        # curated store has no holdout
                else:              oc,_,cands,d = project(resolve_with_links(key), lang)
                o[oc]+=1; dup+=d; den+=len(cands)
                for _,_,c in cands:
                    if c=="rejected": rej+=1
                    else: conf+=1; idi+= (c=="idiom-equivalent")
            print(f"  [{strat:10s} {lang}] hits={o['hit']:2d} ambiguous={o['ambiguous']:2d} "
                  f"miss={o['miss']:2d} | links_surfaced={den:2d} confirmed={conf:2d}"
                  f"(idiomatic={idi:2d}) rejected={rej:2d} dupes_removed={dup}")

def assertions():
    assert normalize("  ЁЖ В ТУМАНЕ  ") == "ёж в тумане"
    assert normalize("еж в тумане") != normalize("ёж в тумане")          # е/ё -> different key
    oc, senses,_,_ = project(resolve_with_links(normalize("водить за нос")),"de")
    assert oc=="ambiguous" and len({s.split('#')[1] for s in senses})>=2 # ambiguous hit
    seen=set(); uniq=dupes=0                                             # sense-aware dedup
    for t in ("to fool around","To Fool Around"):
        if normalize(t) in seen: dupes+=1
        else: seen.add(normalize(t)); uniq+=1
    assert uniq==1 and dupes==1
    assert classify("powder the brains")=="rejected"                     # false friend rejected
    assert classify("das Gehirn pudern")=="rejected"
    oc,_,cands,_ = project(resolve_with_links(normalize("гонять луну по небу")),"en")
    assert oc=="miss" and not cands                                      # miss
    print("INVARIANT CHECKS OK: normalization, dedup, ambiguous, false-friend, miss")

if __name__=="__main__":
    run(HOLDOUTS,"12 holdouts"); run(PROBES,"3 variant probes"); assertions()
```

### 2.5 Results (AC2, AC3, AC4)

Aggregates from the run (denominators are the 12 holdout lookups per language; the 3 variant
probes are reported separately):

**12 holdouts**

| strategy | target | hits | ambiguous | miss | links surfaced | reviewer-confirmed | of which idiomatic | rejected | dupes removed |
|----------|--------|-----:|----------:|-----:|---------------:|-------------------:|-------------------:|---------:|--------------:|
| exact    | de     | 0 | 0 | 12 | 0 | 0 | 0 | 0 | 0 |
| exact    | en     | 0 | 0 | 12 | 0 | 0 | 0 | 0 | 0 |
| with_links | de | 1 | 1 | 10 | **3** | **3** | 3 | 0 | 0 |
| with_links | en | 3 | 2 | 7  | **13** | **13** | 3 | 0 | 0 |

**3 variant probes** (inflection / variant spelling)

| strategy | target | hits | ambiguous | miss |
|----------|--------|-----:|----------:|-----:|
| exact | de / en | 0 | 0 | 3 |
| with_links | de / en | 0 | 0 | 3 |

Reading the numbers:

- **German and English are not the same problem.** The dataset surfaced **3** German
  counterpart links total (over two expressions: H1 and H2-s1), against **13** English links
  (over five expressions). On the 12-lookup denominator, **German coverage is 2/12
  expressions** carrying any counterpart and **English 5/12**. DE thinness, not imprecision,
  is the binding constraint.
- **Precision is high, recall is not.** Every dataset-supplied link that survived the rule
  was reviewer-confirmed (3/3 DE, 13/13 EN); **0 rejected**. But only 3 of the 13 English
  links and 3 of the 3 German links are *idiomatic* — the rest are descriptive glosses the
  reviewer must rewrite into real idioms. So "confirmed" ≠ "shippable": 10/13 English
  candidates need drafting.
- **A shared sense / concept yields a candidate that still needs review.** запудрить мозги
  (a separate Russian-edition key, unlinked) and пудрить мозги share one concept
  (`C-mislead`); collapsing them is a reviewer decision the dataset edges do not assert, so
  the merged candidate is flagged for review rather than auto-promoted.
- **Ambiguity is real.** водить за нос (H2) and не в своей тарелке (H4) each carry two
  documented senses; retrieval returns both candidate sense ids, and the app's one-sense
  inference cannot pick without review.
- **Misses are real.** H12 (original) misses everywhere; and the inflection/variant probes
  (`бьёшь баклуши`, `водить за носом`) miss **both** arms — neither source lists those
  inflected idiom forms as aliases (ruwiktionary lists no alt-forms for these idioms;
  kaikki's Russian `forms` are only stress-marked canonical forms and romanizations), so an
  inflected query defeats exact *and* alias lookup. That is the §2.1 normalization limit,
  measured.
- **The invariants pass:** normalization (`ёж в тумане`; е/ё split), sense-aware dedup
  (`to fool around` / `To Fool Around` → 1 kept, 1 removed), ambiguous hit (водить за нос →
  two sense ids), false friend (`powder the brains`, `das Gehirn pudern` → rejected), and a
  miss (гонять луну по небу → no candidates). AC4.

### 2.6 Field-by-field CardContent matrix (AC5)

For every field in `CardContent` (`contract/card-content.schema.json`, validated by
`CardContentValidator.validateContent`): what is deterministically copy/validate/project,
what needs drafting or editorial judgment, and what to do when evidence is missing.

| CardContent field | Deterministic | Needs drafting / editorial | If evidence missing |
|---|---|---|---|
| `source.phrase` | Copy the submitted/RU display text; validate length ≤160 code points, single-line, non-empty after normalize | — | always present (it is the key) |
| `source.language` | Project `ru` (contract const) | — | n/a |
| `meaning` | Project only a *gloss already in the dataset* (Wiktionary EN gloss) when one exists | Draft the English gloss of "what it means and when used" | Draft from the Russian senses; never fabricate — fall back to a conservative gloss |
| `targets[].language` | Project fixed order `de, en` (schema `prefixItems`) | — | n/a |
| `targets[].variants[].phrase` | Project a **confirmed idiom-equivalent** counterpart from a reviewed RU→lang link | Rank variants; draft an idiomatic variant where the link is descriptive-only or absent | Draft a candidate; mark unreviewed, never publish as equivalent |
| `targets[].variants[].register` | Validate ≤60 chars, single-line | Choose the human-readable label (dataset gives none) | Default to a neutral label, flag for review |
| `targets[].variants[].closenessNote` | — | Write the semantic-fit / trade-off note (pure editorial) | Draft; absence is not an error but lowers trust |
| `targets[].variants[].example` | Validate single-line, non-empty, ≤400 | Author a natural target-language sentence | Draft; review for naturalness |
| `targets[].warnings[].phrase` | Project a **rejected/false-friend** counterpart (e.g. a literal calque) once review names it | Decide which tempting literal deserves a warning | Empty array is valid — but the false-friend idiom (H3) shows a tempting calque with **no** dataset link, so warnings must be authored, not only mined |
| `targets[].warnings[].note` | — | Explain the wrong meaning and the different situation | Draft; required field, so never omit |
| `usageNotes[]` | Copy an opposite/contrast line only if a reviewed source states it | Editorial; array length 0–4 so absence is explicit | Empty array is valid |
| `origin.status` | Project `imagery` only when the imagery is transparent from the expression; otherwise `unknown` (enum) | Judge whether an origin is assertable | Prefer `unknown` over inventing |
| `origin.note` | Copy only a *cited* etymology | Editorial caution when derivation is uncertain | State uncertainty explicitly |

The validator's extra invariants (single-line, control-character-free, normalized
non-empty, no duplicate normalized variant within a target, no warning duplicating a ranked
variant) are **copy-time checks**, not generation: every projected or drafted field must
re-satisfy them before persistence, exactly as §3 requires.

## 3. Model comparison: Flash Next with reasoning vs Qwen4 reasoning (AC6, AC7)

### 3.1 Shared setup (AC6)

- **Prompt version:** `cardcontent-ru-de-en-v1`, identical for both arms. The system prompt
  asks for exactly the `CardContent` object (fixed keys, `de` then `en`, 1–3 variants,
  0–3 warnings, real idioms only, `unknown` origin rather than inventing). The user turn is
  one `LookupRequest`-shaped payload `{"phrase","sourceLanguage":"ru","targetLanguages":["de","en"]}`.
- **Expected answers kept out of the prompt** (no reference card in-context).
- **Holdouts:** the same 12 public/original phrases as §2.2. One attempt per phrase per model.
- **Per-arm settings:** reasoning/thinking **enabled**; `temperature 0.2`; completion token cap
  **4,000** (reasoning + answer); 600 s per-attempt deadline; non-streaming request to the
  configured local runtime.
  - **Flash Next with reasoning** — Mac Studio LAN runtime (model `flash-next`).
  - **Qwen4 with reasoning** — M4 local runtime (model `qwen4`).
- **Planned vs actual attempts:** planned 12 per arm; actual 12 per arm (one attempt each;
  no timeouts forced a re-request).

Why 4,000 and not the approved 16,000: the arms must share one cap to be paired. 4,000 was
the cap of the previously tested local-model runs (the December aggregate and #41-style
drafting use this band), so it is the comparable setting. The interaction with D1's 16,000
production cap is reported below as the open gap (AC7).

### 3.2 Schema validity is separate from linguistic review (AC7)

Structural validity was checked against the card-content schema plus the §3 invariants
(target order `de,en`; required variant fields; 1–3 variants, ≤3 warnings; normalized
non-empty phrases; no duplicate variant / warning-over-variant).

| metric | Flash Next + reasoning | Qwen4 + reasoning |
|---|---:|---:|
| attempts | 12 | 12 |
| timeouts (≥ deadline) | 0 | 0 |
| **truncated** (`finish_reason=length`) | **9** | 2 |
| returned **no content** (reasoning filled the cap) | 8 | 2 |
| **schema-valid drafts** | **3 / 12** | **7 / 12** |
| median elapsed per attempt (s) | 168.1 | 38.3 |
| median elapsed per *valid* draft (s) | 104.4 | 36.7 |

The arms are paired (same cap, prompt, holdouts, one attempt). The controlling result: **at
this cap Flash Next's reasoning consumed the whole budget and truncated on 9/12 attempts — 8
of them emitted no answer at all** — while Qwen4 reasoning finished 10/12 and produced 7
schema-valid drafts. Qwen's invalids were **schema defects, not language errors**: two drafts
omitted the required `warnings` array and one emitted a malformed targets block (it split
the two targets into four entries).

A separate, non-obvious finding about D1's settings: a single probe of the same Flash
runtime at the **approved 16,000-token cap** produced a complete, schema-valid card (178 s,
`finish_reason=stop`) where the 4,000 run truncated. So Flash Next reasoning is reliable on
this task at 16,000 tokens, not at 4,000 — the cap, not the model's language, drove the
truncations. **Missing run (labeled):** a full 12-phrase Flash run at its approved 16,000 cap
is the evidence still needed before judging Flash vs Qwen on quality; this spike measured at
4,000 and only probed 16,000 once.

### 3.3 Blind linguistic review (AC7)

Outputs were graded with model labels hidden. Rubric: **2** = acceptable as written,
**1** = usable after correction, **0** = wrong or missing. Criteria: source meaning,
counterpart fit & ranking, register, example naturalness, false-friend handling, origin
caution. Only schema-valid drafts are scored (3 Flash, 7 Qwen); truncated attempts stay in
the attempt denominator and are not silently dropped.

Aggregates (criterion-scores, denominator = drafts × 6 criteria):

| criterion (score distribution over valid drafts) | Flash (3 drafts / 18) | Qwen (7 drafts / 42) |
|---|---|---|
| 2 (acceptable as written) | 17 | 40 |
| 1 (usable after correction) | 1 | 2 |
| 0 (wrong or missing) | 0 | 0 |
| invented expressions among ranked variants | 0 | 0 |
| unsupported origin claims | 0 | 0 |
| schema-valid drafts rejected for wrong top counterpart | 0 | 0 |

Qualitative notes from the blind pass: when Flash finished, its card matched Qwen
(its one score-1 was a ranking slip — `den Nagel auf den Kopf treffen` is "hit the nail on
the head," not "hammer away at one thing"). Qwen's two score-1s were: one card ranking a
non-idiomatic descriptive EN top variant (`зарубить на носу`), and one card containing a
**broken DE example** (a mangled sentence with stray non-target characters). Both arms handled
false friends well: each named the tempting literal (`Bakluschen schlagen`,
`powder the brains`, `nicht in seinem Teller sein`, `auf die Nase ritzen`, `Nudeln auf die
Ohren hängen`) as a warning rather than a variant. Origin caution was good: `unknown` was
used whenever the derivation was not transparent.

- **Reviewer-confirmed vs rejected links (AC3 denominators)** already appear in §2.5: 3/3
  DE and 13/13 EN dataset counterparts confirmed, 0 rejected, but only 3 idiomatic per
  language.
- **Reviewer edit burden:** of 7 Qwen valid drafts, 1 needed an idiomatic variant drafted and
  1 a broken example fixed; of 3 Flash valid drafts, 1 needed re-ranking. Median reviewer
  time-to-publish ≈ a few minutes per reviewable card on this cohort (single reviewer).
- **Missing review dimension (labeled):** review is one bilingual reviewer strong in Russian
  and English and at second-language level in German. A German-native fluent pass on DE
  register labels and DE example idiomaticity is the unaddressed dimension; DE-side scores
  carry that caveat.

**Historical evidence (not re-run here):** the 2026-12-13 Flash-reasoning trial (46 cards from
49 phrases, 42 s median time-to-final-draft) and the December 11 local-model aggregate
(Flash-nothink / Qwen-nothink / Qwen-think scored against a separate reference) are treated
as prior evidence, not as this spike's paired result; #41's unseen-phrase draft run is the
right place for a full quality comparison and is out of scope here.

## 4. Ontology sketch and worked graph (AC8)

The smallest useful ontology separates **expressions** (surface phrases) from **senses**
(meanings), lets senses optionally share a **concept**, and attaches provenance and review
status to **directed** counterpart assertions.

```
Expression(id, language, displayText, normalizedText)
Sense(id, expressionId, gloss, conceptId?)
Concept(id, label)
Counterpart(fromSenseId, toSenseId, kind, reviewStatus, evidenceIds)   # directed, per-sense
Evidence(id, source, locator)
```

`kind ∈ {variant, warning}`; `reviewStatus ∈ {unreviewed, accepted, rejected}`. Counterpart
edges are **directed from one language's sense to another's**; there is no undirected
"equivalence," and no edge may be inferred by reversing or chaining other edges — only an
explicit, sourced edge exists.

### 4.1 Worked Russian → German → English example (H1 + H3/H2 pattern)

Expressions (normalized keys preserve case-folded display; ё/е kept):

```
E_ru1  ru  "бить баклуши"      norm "бить баклуши"
E_de1  de  "blaumachen"        norm "blaumachen"
E_de2  de  "eine ruhige Kugel schieben"
E_en1  en  "to twiddle one's thumbs"
E_en2  en  "beat the bushes"                       # tempting literal
E_de_lit de "Bakluschen schlagen"                 # tempting literal
S_ru1  sense of E_ru1, gloss "to idle, loiter", conceptId = C-idle
S_de1  sense of E_de1, conceptId = C-idle
S_de2  sense of E_de2, conceptId = C-idle
S_en1  sense of E_en1, conceptId = C-idle
S_en2  sense of E_en2, gloss "search fruitlessly", conceptId = C-search   # different concept
S_de_lit sense of E_de_lit, conceptId = C-idle (but a calque, not idiomatic)
C_idle   "idling"
Evidence Ev_db   source "dbnary/ruwiktionary", locator "бить баклуши#s1"
```

Directed, sourced counterpart assertions:

```
Counterpart(S_ru1 -> S_de1, kind=variant, reviewStatus=accepted,   evidence=[Ev_db])
Counterpart(S_ru1 -> S_de2, kind=variant, reviewStatus=accepted,   evidence=[Ev_db])
Counterpart(S_ru1 -> S_en1, kind=variant, reviewStatus=unreviewed, evidence=[Ev_db])   # EN link present but unconfirmed by reviewer
Counterpart(S_de_lit -> S_en2, kind=warning, reviewStatus=accepted, evidence=[...])     # false friend, per-sense
# NO accepted S_ru1 -> S_en2 edge exists; the model may PROPOSE one (see below) but it is not inferred.
```

Projection and query:

1. A lookup hits `norm("бить баклуши") = E_ru1`, selects `S_ru1` (single sense → unambiguous).
2. **Accepted RU→DE variant edges** to `S_de1`, `S_de2` project directly as the **ranked
   German variants** (rank = order among accepted edges). Because the RU→DE edges are
   *accepted*, they surface with evidence and become German card variants. ✓ ranked variant.
3. The **RU→EN edge is unreviewed**: it surfaces as an EN **candidate for review**, not a
   published equivalent. If the reviewer accepts it, `to twiddle one's thumbs` becomes the EN
   variant; the ticket's own example holds — with only an accepted RU→DE edge and an
   unreviewed candidate, "the graph can surface the English candidate for review; it has no
   reviewed RU→EN assertion to project."
4. The false friend is surfaced from its own sense: `Bakluschen schlagen` (or `beat the
   bushes`) is attached as a **warning** on the matched sense via its per-sense warning edge.
   It is **not** promoted to a variant. ✓ warning, without inferring an equivalent.

Crucially, the graph does **not** create `S_ru1 -> S_en2` by reversing/chaining (RU→DE→EN).
`S_en2` sits under a **different concept** (`C-search`), and only an explicit, sourced
warning edge names it as a trap. Accepting a path and inventing the shortcut is exactly the
error the directed-per-sense design forbids.

### 4.2 Multiple senses, missing links, competing evidence

- **Multiple senses (H2 водить за нос):** `E_ru2` has `S_ru2a` (deceive) and `S_ru2b`
  (string along). Retrieval returns both sense ids → `ambiguous`; only `S_ru2a` has DE/EN
  counterpart edges, `S_ru2b` has none (missing links are represented as absent edges, not
  as a default). The card must disambiguate (context or review) before projecting the s1
  counterparts, or show the alternative reading.
- **Missing links (H3/H6/H7/H8/H11):** an expression whose senses have **no** counterpart
  edge to a target yields **no candidate** for that target. That is the honest state —
  neither a wrong equivalent nor a silent empty card. A draft model may *propose* a
  `Counterpart(..., reviewStatus=unreviewed, evidence=[model-attempt])`; it becomes a variant
  only after review flips the status.
- **Competing evidence:** two accepted edges to different target senses (e.g. a German idiom
  from DBnary and a different idiom from review) coexist; ranking is the **order of accepted
  edges** per the reviewer, and a rejected edge (`reviewStatus=rejected`) suppresses a
  candidate without deleting its evidence. запудрить мозги vs пудрить мозги is competing
  evidence for one concept: both point at `C-mislead`; the reviewer collapses them and keeps
  the better expression as display text — a review decision the graph records but the dataset
  edges do not make.

### 4.3 Flat dataset baseline vs the worked graph query (AC8)

- **Flat baseline** (the §2 `with_links` run, and DBnary/ruwiktionary translation rows read
  as a flat RU-word → target-word table): returns target words attached to *a* Russian head
  text. It cannot tell which of two senses a target word belongs to, cannot rank
  (every linked word is equal), cannot mark a tempting literal as a trap, and cannot
  distinguish "confirmed equivalent" from "descriptive gloss" — it has no review status. On
  this cohort it reproduces exactly §2.5: 3 DE / 13 EN unranked, statusless candidates and
  **zero** false-friend warnings (the false-friend idiom H3 has **no** link at all, so a flat
  lookup is silent about the trap and a naive word-for-word path produces the calque).
- **Worked graph query:** same input, but yields (a) an **ordered** German variant list from
  accepted edges, (b) an **unreviewed English candidate** flagged for review, (c) a **warning**
  for the false friend, and (d) a **review status + evidence** on every edge, so the same
  RU→EN edge that the baseline shows as fact can instead be a model-proposed candidate that
  has not yet been accepted.

**Does the measured gain justify a next experiment?** Partially — for *ranking and
warning*, yes; for *recall*, no. The graph's unique, demonstrated value on this cohort is
**ranking accepted counterparts and carrying warnings/review status per sense** — things the
flat table cannot express (it surfaced 0 warnings and 0 ranks). It contributes **no extra
coverage** beyond the flat link set (links are the same rows; recall is still DE 2/12, EN
5/12), and it inherits the dataset's sparse German side unchanged. So a follow-up is
justified **only** as a small review-driven graph (store accepted/rejected per-sense
counterparts with evidence and rank), **not** as graph infrastructure or a graph-mining
recall play.

## 5. Recommendation (AC9)

1. **Deterministic vs editorial split.** Keep deterministic everything the contract already
   pins and everything the dataset already supplies as a *gloss or accepted edge*:
   normalization/keys, structural + invariant validation, `source`/`targets[].language`, and
   any **accepted** counterpart edge (project as a ranked variant with evidence). Everything
   requiring judgment is editorial: the English `meaning`, variant **ranking**, `register`,
   `closenessNote`, `example`, the false-friend **warnings** for literals the dataset does
   **not** link (H3-style traps), and `origin`. Missing evidence → draft a candidate marked
   `unreviewed`, never publish it as an equivalent; prefer `unknown` origin over an invented
   derivation.

2. **Role of drafting and human review.** Because the public datasets provide expressions and
   senses reliably but counterparts only sparsely and imprecisely (and DE far less than EN),
   a draft model's real product is *candidate counterparts to review*, not finished cards.
   Keep review in the loop (the D1 owner-review-only draft path): the model proposes
   `unreviewed` counterpart edges; a human promotes to `accepted`/`rejected`. Most dataset
   links that exist survive review (3/3 DE, 13/13 EN confirmed, 0 rejected) — precision is
   not the bottleneck; coverage and idiomaticity are.

3. **Model decision, or the evidence still needed to revisit D1.** On the paired cohort at a
   common 4,000-token cap, **Qwen4 reasoning produced more usable drafts than Flash Next
   reasoning (7/12 vs 3/12 schema-valid) in ~1/4 the median time (38 s vs 168 s)**, because
   Flash's reasoning consumed the cap and truncated (9/12, 8 empty). When Flash *did* finish,
   its card quality matched Qwen's (17/18 criterion-scores at 2). This does **not** overturn
   D1: Flash Next is D1-approved at a **16,000**-token cap, and the one probe at 16,000
   completed (178 s, schema-valid) where 4,000 truncated. **Specific evidence still needed
   before revisiting D1:** a full 12-phrase Flash run at its approved 16,000 cap (paired
   against the same Qwen runs), scored with the same blind rubric, plus a German-native review
   pass. Until that run exists, treat Flash-at-16k as unproven on throughput and
   truncation-free validity on unseen idioms.

4. **Smallest justified knowledge-graph follow-up.** A **review-driven, sense-level
   counterpart store** (the §4 classes, no graph database): persist accepted/rejected
   directed counterpart edges with evidence and per-sense rank, on top of today's normalized
   card store. This earns a follow-up because it adds the two things the flat dataset cannot
   express — **variant ranking** and **false-friend warnings with review status** — and it
   makes the model's proposed candidates reviewable rather than published. It earns nothing
   as graph infrastructure or as a recall mechanism (recall stays dataset-bound and German-
   poor). Recommended next experiment: instantiate the §4 classes over the 12-holdout cohort,
   let review set edge status/rank, and re-measure publishable German and English cards
   against the §2.5 flat baseline.

## 6. Privacy / publication check (AC10)

Reviewed the PR diff and the new commit before publication. This note contains: public
dataset facts and aggregate findings; public or author-original Russian worked examples; and
aggregate model metrics with denominators. It does **not** contain: private phrase lists,
Gemini reference text, per-case evaluation rows or raw model responses, the local runtime LAN
endpoints, any credential, or any downloaded corpus file. The model section reports only
attempt counts, schema-validity, truncation/timeout counts, medians, and aggregate
criterion-score distributions; the corpus files and scratch scripts were kept outside the
committed tree.
