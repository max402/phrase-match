# Phrase Match: dataset-backed phrase cards, paired model comparison, and a sense-level knowledge graph

Research spike for ticket #108. It replaces the archived #5–#13 and PR #14 (a Python
lookup + SQLite index) with evidence the PoC owner can use to decide what to build next:
what a public dataset contributes, what a draft model contributes, and whether a
sense-level knowledge graph earns a follow-up.

Everything here is reproducible. Scratch experiments and the downloaded corpora ran
**outside the committed tree**; only this note is added by the PR. Phrase lists in the
cohort are public or author-original; no private corpus rows, model raw responses, LAN
endpoints, credentials, or downloaded files are committed. Corpus facts are pinned: every
dataset row cites a Wiktionary `oldid` or the dated kaikki snapshot (§1), and §2.4 embeds
the whole retrieval experiment so its aggregates can be re-derived without network.

## 0. What was measured, and how to reproduce it

Two questions drove the spike, both answered on the same declared 12-phrase holdout cohort
(§2.2), with German and English reported separately throughout (AC3).

**Artifacts actually tested**, pulled live on 2026-12-13:

1. **ruwiktionary.org current revisions, pinned per entry by `oldid`** (§2.2 table) —
   the `{{перев-блок}}` `de=`/`en=` counterpart parameters. This is the *source edition*
   whose interlingual data DBnary parses; DBnary's own RDF dumps were **not** downloaded
   by this spike, and the note does not claim otherwise (labeled gap).
2. **kaikki.org's processed Russian JSONL** — snapshot "extracted on 2026-10-30 from the
   enwiktionary dump dated 2026-10-01"; file 90,794,686 bytes,
   sha256 `86a781a5685d614efd439e326eed0bf0ad9cda9f67b854f8b6c93212c5345b3e`.

Reproduction commands:

```bash
# 1. Pinned Russian Wiktionary revisions (content + revid + timestamp in one call):
curl -sG "https://ru.wiktionary.org/w/api.php" \
  -d action=query -d prop=revisions -d "rvprop=ids|timestamp|content" \
  -d rvslots=main -d format=json -d formatversion=2 -d redirects=1 \
  --data-urlencode "titles=бить баклуши|водить за нос|пудрить мозги|не в своей тарелке|ни рыба ни мясо|вешать лапшу на уши|спустя рукава|как рыба в воде|бить в одну точку|остаться на бобах|зарубить на носу|запудрить мозги|гонять луну по небу"
# per-entry pinned revids are in the §2.2 table; re-read one with
curl -s "https://ru.wiktionary.org/w/index.php?title=%D0%B1%D0%B8%D1%82%D1%8C%20%D0%B1%D0%B0%D0%BA%D0%BB%D1%83%D1%88%D0%B8&oldid=14177146&action=raw" \
  | grep -E '^\|(de|en)='   # the per-sense counterpart parameters for «бить баклуши»
# the API call above reports «запудрить мозги» and «гонять луну по небу» as missing pages.

# 2. kaikki.org Russian extract (Wiktextract; CC BY-SA 4.0 via Wiktionary):
curl -sL -O https://kaikki.org/dictionary/Russian/kaikki.org-dictionary-Russian.jsonl.gz
shasum -a 256 kaikki.org-dictionary-Russian.jsonl.gz   # -> 86a781a5… (above)
python3 -I - <<'PY'
import gzip, json
COHORT = ["бить баклуши","водить за нос","пудрить мозги","не в своей тарелке",
          "ни рыба ни мясо","вешать лапшу на уши","спустя рукава","как рыба в воде",
          "бить в одну точку","остаться на бобах","зарубить на носу","запудрить мозги"]
n=tr=0; found={}
for line in gzip.open("kaikki.org-dictionary-Russian.jsonl.gz","rt",encoding="utf-8"):
    n+=1
    if '"translations"' in line: tr+=1
    if any('"word":"%s"' % w in line for w in COHORT):
        w=json.loads(line).get("word")
        if w in COHORT: found[w]=found.get(w,0)+1
print("ru entries:",n,"lines carrying a translations field:",tr)   # -> 443260  0
for w in COHORT: print(w, "present" if w in found else "ABSENT")    # -> all present
                                                    # except остаться на бобах,
                                                    # зарубить на носу, запудрить мозги
PY
```

The deterministic retrieval experiment (§2) is a single self-contained script with **no
network** dependency; it is embedded verbatim in §2.4 and the §2.5 tables are its output.

## 1. Dataset sources (AC1)

Two public datasets were selected and exercised. A third, LIdioms, was considered and not
selected; the reason is recorded for honesty.

### 1.1 Russian Wiktionary (ruwiktionary.org) — the edition DBnary materializes (primary tested source)

- **Publisher / provenance.** The Russian edition of Wiktionary (`ruwiktionary.org`,
  Wikimedia). Its `{{перев-блок}}` `de=`/`en=` parameters are the raw data behind
  **DBnary** — Gábor Bella and Fausto Giunchiglia's linked-data materialization of all
  Wiktionary editions (University of Trento, 3-ML), whose interlingual relations
  (`translation`/interj) sit at the **sense level**: a specific source sense points at a
  specific target-language word. This spike tested the **pinned ruwiktionary revisions
  themselves** (revid + timestamp per entry, §2.2); DBnary's RDF/turtle dumps are the
  lineage, not an artifact fetched here. Citation per DBnary's own guidance (Bella &
  Giunchiglia, *DBnary.org: An Offline Platform for Wiktionary*, and its interlingual
  follow-ups) applies to any later use of the RDF.
- **License / terms.** Wikimedia / Wiktionary **CC BY-SA 4.0**; redistribution requires
  attribution and share-alike.
- **Languages.** The Russian edition describes Russian; its translation blocks enumerate
  counterparts in named target languages — here `de` and `en` parameters.
- **Sense-level cross-language support: yes, structurally.** Each sense's translation
  block is a separate `{{перев-блок}}` occurrence (водить за нос has two, one per sense).
  Caveat found while pinning: some blocks (e.g. не в своей тарелке) attach one block to a
  single multi-reading definition line and disambiguate readings only with parenthesized
  Russian annotations — sense-level *data* that still needs a human to split.
- **What it contributes for Russian *idioms*.** Cross-language links exist but are
  **sparse and strongly asymmetric toward English** (§2.5): over the cohort the pinned
  revisions carry **8 German counterpart rows over 4 expressions** and **24 English rows
  over 6 expressions**. The data is precise but thin.

### 1.2 kaikki.org (Wiktextract) Russian extract (tested second public dataset)

- **Publisher / provenance.** kaikki.org / Wiktextract (Tatu Ylonen et al.). Snapshot
  pinned by the page's own statement — "extracted on 2026-10-30 from the enwiktionary
  dump dated 2026-10-01" — plus the file hash in §0. Updated weekly; cite *Wiktextract:
  Wiktionary as Machine-Readable Structured Data* (LREC 2022).
- **License / terms.** **CC BY-SA 4.0** (Wiktionary license).
- **Languages.** The *corpus* covers hundreds of languages; *this file* (the Russian
  dictionary extract) covers Russian-keyed entries only — measured **443,260** lines. Of
  the 12 cohort expressions the Russian edition documents, **9** appear in kaikki's
  Russian file; `остаться на бобах` and `зарубить на носу` are **absent from it**
  (cross-source disagreement), as is `запудрить мозги`, which exists in neither source as
  its own entry.
- **Cross-language links.** Each processed entry carries `senses` with English glosses;
  the measured fact is that **0 of 443,260** lines carry a `translations` field (full
  scan, §0): kaikki's processed JSONL drops interlingual translation tables. What the
  Russian file *does* carry is Russian-keyed **English-edition entries** for these
  idioms, whose senses list English counterpart **`links`** (e.g. бить баклуши →
  "twiddle one's thumbs"; как рыба в воде → "like a duck takes to water"). Those rows are
  sense-level, source-attributed RU→EN candidates and form the sourced layer of §2.3.
  kaikki supplies **no German** counterpart rows.
- **Aliases.** `forms` for these idioms hold only the accent-marked canonical form and a
  romanization (verified in-file), so neither source offers an unaccented inflected alias
  layer — the empty `ALIASES` in §2.4 is a measured gap, not a simplification.

### 1.3 LIdioms — considered, not selected

LIdioms (a curated multilingual idiom database) is a natural candidate for idiom
counterparts, but within this spike I could not obtain or confirm a Russian-facing slice to
run the same holdout experiment on (its resource was not reachable here, and I did not
verify its Russian source coverage). It is therefore **not selected** rather than rejected
on evidence, and is left as a candidate for a future German/English→Russian direction.
Choosing ruwiktionary + kaikki (both Russian-sourced, both actually exercised) satisfies
the "up to two usable sources" task.

**Dataset headline.** For Russian idioms the public lexical web gives Russian
**expressions and senses** reliably, but gives **cross-language counterparts** only
sparsely and mostly toward English: German counterpart rows exist only in the Russian
edition (4 of 12 cohort expressions), English ones in the Russian edition (6 of 12) plus
kaikki's English-edition link rows (raising English candidate coverage to 10 of 12). The
counterpart — the thing a card actually needs — is the scarce artifact, and German is the
scarce direction.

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
Each row cites the artifact the candidate data was read from: `ru <oldid>` =
ruwiktionary pinned revision (§0 command 1); `kaikki` = the 2026-10-30 snapshot (§0 command 2).

| ID | Expression | Property under test | Evidence (pinned) |
|----|-----------|---------------------|--------------------|
| H1 | бить баклуши | clean hit both languages; the literal `Bakluschen schlagen` (author-proposed calque) is a false friend | ru 14177146 · kaikki ✓ |
| H2 | водить за нос | **ambiguous**: two declared senses; only s1 (deceive) has DE+EN links; s2 (Psk. "командовать в семье") has none | ru 13682058 · kaikki ✓ (s1) |
| H3 | пудрить мозги | **false friend** (`powder the brains` / `das Gehirn pudern`); **zero** corpus counterpart rows — only kaikki's descriptive verbs `deceive`/`mislead`/`bullshit` | ru 14420569 · kaikki ✓ |
| H4 | не в своей тарелке | **sources disagree on sense count**: ruwiktionary gives one multi-reading line (EN links annotated per reading); kaikki lists two senses. EN only, DE missing | ru 13719930 · kaikki ✓ (2 senses) |
| H5 | ни рыба ни мясо | hit in **both** languages; same sense listed by both sources → a cross-source duplicate the dedup key must collapse | ru 13138230 · kaikki ✓ |
| H6 | вешать лапшу на уши | hit in both languages (`Bären aufbinden`, `pull the wool over …`); the tempting calque `Nudeln an die Ohren hängen` is linked by **no** source — warnings must be authored | ru 14425163 · kaikki ✓ |
| H7 | спустя рукава | unlinked in the ru edition; kaikki EN links only (`carelessly`, `anyhow` — descriptive) | ru 15088598 · kaikki ✓ |
| H8 | как рыба в воде | unlinked in the ru edition; kaikki gives the idiom `like a duck takes to water` | ru 15077170 · kaikki ✓ |
| H9 | бить в одну точку | unlinked in the ru edition; kaikki gives `hammer away` | ru 11883102 · kaikki ✓ |
| H10 | остаться на бобах | EN link only (`go on the rocks`); **absent from kaikki's Russian file** (cross-source disagreement) | ru 14243058 · kaikki ✗ |
| H11 | зарубить на носу | ru page exists but is unlinked; also **absent from kaikki** — a true miss despite the idiom being real (calque `auf die Nase ritzen` is the trap) | ru 15076312 · kaikki ✗ |
| H12 | гонять луну по небу | author-original coinage → guaranteed **miss** in every source (page absence verified via the §0 API call) | absent everywhere |

Three extra inputs are run as labeled **variant probes** (not counted in the 12) to expose
normalization limits: `бьёшь баклуши` (inflected), `водить за носом` (case variant), and
`запудрить мозги` (perfective). Measured: `запудрить мозги` is absent from **both** sources
as an entry — it is *not* its own ruwiktionary page (an earlier draft of this note claimed
otherwise; the pinned §0 API call corrects that). Collapsing it onto H3's reading is
therefore a purely editorial judgment the corpora never assert.

### 2.3 Three lookup arms, same inputs, same normalization

- **`exact`** — today's backend (poc-plan §3): normalized-key lookup into the **curated
  card store**. The store holds only the two seed cards, so every holdout and probe is a
  **miss** with no target candidates. This is the production baseline, kept for context —
  it is what motivates dataset-backed retrieval.
- **`dataset_exact`** — resolve the input by **exact normalized Russian headword** against
  the pinned ruwiktionary rows, then project **only the outbound `de`/`en` counterpart
  rows of the resolved senses**. No backwards matching of target text against input strings:
  the app's direction is ru→{de,en} and a German word is never an input.
- **`dataset_sourced`** — `dataset_exact` plus the explicitly sourced extra layers the
  corpora actually offer for Russian input: **sourced aliases** (measured empty, §1.2) and
  **kaikki's per-sense English `links` rows**. Every candidate row keeps its evidence
  locator, so the two arms' difference is attributable line by line.

Candidates are **deduplicated within a language by (normalized target form, canonical
sense)** while retaining display text and evidence — the same normalized target reached
from *different* senses stays *both* candidates (they are different meanings); a sense
declared by both sources is *one* sense, so a duplicate listing collapses. A matched
**multi-sense** expression is reported **`ambiguous`** and keeps every candidate sense id.
Canonical sense ids are assigned by the curator across sources; each row keeps its locator.

Reviewer rule for a surfaced link (the linguistic call is human; the rule makes the counts
reproducible): **idiom-equivalent** (a real target idiom → confirmed, material for a ranked
variant); **descriptive-only** (a plain gloss verb/adjective → confirmed but usable only
after correction, i.e. score 1; an idiomatic variant must still be drafted); **rejected**
(a word-for-word calque or wrong sense → false friend, never surfaced as an equivalent).
Anything not in one of the three curated buckets keeps status **`unreviewed`** and is never
counted as confirmed — the script asserts that default (an unknown string is
`unreviewed`, **not** silently `rejected`) and that no cohort candidate lands uncurated.

### 2.4 Runnable check (AC4)

`experiment.py` is self-contained (no network) and asserts normalization, the exact-store
baseline, sense-aware deduplication **through `project()`** (a synthetic two-sense probe in
which both senses share a target, plus a same-sense cross-source duplicate), an ambiguous
hit, false-friend handling **through the same resolve+project path as every other
candidate**, and a miss. It prints the §2.5 aggregates and a per-input outcome table.
Run it with `python3 -I experiment.py`.

```python
#!/usr/bin/env python3
"""Deterministic retrieval experiment for ticket #108 (no network).

Corpus rows were captured live on 2026-12-13 from two pinned public sources:
* ruwiktionary.org CURRENT revisions, pinned by oldid in the evidence ids
  (the {{перев-блок}} `de=`/`en=` counterpart parameters — the same data
  DBnary parses into interlingual edges); and
* kaikki.org's processed Russian JSONL (extracted 2026-10-30 from the
  enwiktionary dump dated 2026-10-01): it carries no `translations` field
  (measured: 0 of 443,260 ru-file lines) but its Russian-keyed English-
  edition entries carry per-sense `links` — English counterpart terms, used
  here as the explicitly sourced cross-language layer.

Candidate rows tagged `synthetic:` are author-proposed tempting calques,
not corpus data; they exist to exercise false-friend handling. The entry
keyed `_probe-dvojnoy` is a synthetic two-sense entry that exercises
sense-aware deduplication through project(). ALIASES is empty: measured —
the ru-edition pages list no alternative forms for these idioms, and
kaikki's Russian `forms` for them carry no searchable alias strings.
"""
import re, unicodedata

_WS = "".join(map(chr, [0x09,0x0a,0x0b,0x0c,0x0d,0x20,0x85,0xa0,0x1680,
    0x2000,0x2001,0x2002,0x2003,0x2004,0x2005,0x2006,0x2007,0x2008,0x2009,
    0x200a,0x2028,0x2029,0x202f,0x205f,0x3000]))   # Unicode White_Space property
def normalize(value):                              # PhraseNormalization.normalize semantics
    s = unicodedata.normalize("NFC", value)
    s = re.sub("["+_WS+"]+", " ", s).strip(" ")
    return unicodedata.normalize("NFC", s.lower())

def R(oldid): return "ruwiktionary:"+str(oldid)
def K(): return "kaikki:2026-10-30(enwikt-2026-10-01)"
def S(): return "synthetic:author-calque"

# headword -> display, declared senses per source, per-sense candidate rows
# (text, evidence) keyed by target language. Senses are canonical ids the
# curator assigned; a sense "declared" by both sources is the same reading.
CORPUS = {
 "бить баклуши": {"display":"бить баклуши", "declares":{R(14177146):["s1"], K():["s1"]},
   "senses":{"s1":{"de":[("blaumachen",R(14177146)),("eine ruhige Kugel schieben",R(14177146)),
                          ("Bakluschen schlagen",S())],
                  "en":[("idle",R(14177146)),("dawdle",R(14177146)),("fool away",R(14177146)),
                          ("fool around",R(14177146)),("goof around",R(14177146)),("goof off",R(14177146)),
                          ("fritter away one's time",R(14177146)),("loiter",K()),
                          ("twiddle one's thumbs",K())]}}},
 "водить за нос": {"display":"водить за нос", "declares":{R(13682058):["s1","s2"], K():["s1"]},
   "senses":{"s1":{"de":[("an der Nase herumführen",R(13682058))],
                  "en":[("fool",R(13682058)),("muck about",R(13682058)),("muck around",R(13682058)),
                          ("lead one down the garden path",R(13682058)),("lead by the nose",K())]},
             "s2":{"de":[],"en":[]}}},                    # Psk. "командовать в семье": no links
 "пудрить мозги": {"display":"пудрить мозги", "declares":{R(14420569):["s1"], K():["s1"]},
   "senses":{"s1":{"de":[("das Gehirn pudern",S())],
                  "en":[("powder the brains",S()),("deceive",K()),("mislead",K()),("bullshit",K())]}}},
 "не в своей тарелке": {"display":"не в своей тарелке", "declares":{R(13719930):["s1"], K():["s1","s2"]},
   "senses":{"s1":{"de":[],
                  "en":[("to be (down) in the dumps",R(13719930)),("to be not quite oneself",R(13719930)),
                          ("to be ill at ease",R(13719930)),("to feel uneasy",R(13719930)),
                          ("to feel uncomfortable",R(13719930)),("uncomfortable",K()),("under the weather",K())]},
             "s2":{"de":[],"en":[("out of place",K())]}}},   # kaikki splits ru's one multi-reading line into 2 senses
 "ни рыба ни мясо": {"display":"ни рыба ни мясо", "declares":{R(13138230):["s1"], K():["s1"]},
   "senses":{"s1":{"de":[("weder Fisch noch Fleisch",R(13138230)),("nicht Fisch, nicht Fleisch",R(13138230))],
                  "en":[("neither fish nor fowl",R(13138230)),("neither fish nor fowl",K()),
                          ("neither fish nor flesh",R(13138230)),
                          ("neither fish nor flesh nor good red herring",R(13138230))]}}},
 "вешать лапшу на уши": {"display":"вешать лапшу на уши", "declares":{R(14425163):["s1"], K():["s1"]},
   "senses":{"s1":{"de":[("jemandem einen Bären aufbinden",R(14425163)),("Sand in die Augen streuen",R(14425163)),
                           ("belügen",R(14425163))],
                   "en":[("to pull the wool over someone's eyes",R(14425163)),("to feed someone a line",R(14425163)),
                           ("to hoodwink",R(14425163)),("to bamboozle",R(14425163)),("deceive",K())]}}},
 "спустя рукава": {"display":"спустя рукава", "declares":{R(15088598):["s1"], K():["s1"]},
   "senses":{"s1":{"de":[],"en":[("carelessly",K()),("anyhow",K())]}}},
 "как рыба в воде": {"display":"как рыба в воде", "declares":{R(15077170):["s1"], K():["s1"]},
   "senses":{"s1":{"de":[],"en":[("like a duck takes to water",K())]}}},
 "бить в одну точку": {"display":"бить в одну точку", "declares":{R(11883102):["s1"], K():["s1"]},
   "senses":{"s1":{"de":[],"en":[("hammer away",K())]}}},
 "остаться на бобах": {"display":"остаться на бобах", "declares":{R(14243058):["s1"]},
   "senses":{"s1":{"de":[],"en":[("go on the rocks",R(14243058))]}}},   # absent from kaikki's ru file
 "зарубить на носу": {"display":"зарубить на носу", "declares":{R(15076312):["s1"]},
   "senses":{"s1":{"de":[],"en":[]}}},                                  # ru page exists, unlinked; absent from kaikki
 "_probe-dvojnoy": {"display":"_probe-dvojnoy", "declares":{S():["s1","s2"]},   # SYNTHETIC dedup probe
   "senses":{"s1":{"de":[("Test machen",S()),("TEST MACHEN",S())],"en":[]},
             "s2":{"de":[("Test machen",S())],"en":[]}}},
}
ALIASES = {}                                     # norm(alias) -> headword: empty in both sources (measured)
EXACT_STORE = {"закручивание гаек", "копаться в грязном белье"}   # only the two seed cards

HOLDOUTS = ["бить баклуши","водить за нос","пудрить мозги","не в своей тарелке",
 "ни рыба ни мясо","вешать лапшу на уши","спустя рукава","как рыба в воде",
 "бить в одну точку","остаться на бобах","зарубить на носу","гонять луну по небу"]
PROBES   = ["бьёшь баклуши","водить за носом","запудрить мозги"]

IDIOM = {"blaumachen","eine ruhige Kugel schieben","an der Nase herumführen",
 "weder Fisch noch Fleisch","nicht Fisch, nicht Fleisch","jemandem einen Bären aufbinden",
 "Sand in die Augen streuen","to pull the wool over someone's eyes","to feed someone a line",
 "lead one down the garden path","lead by the nose","neither fish nor fowl","neither fish nor flesh",
 "neither fish nor flesh nor good red herring","go on the rocks","to be (down) in the dumps",
 "under the weather","fool away","fool around","goof around","goof off","fritter away one's time",
 "twiddle one's thumbs","like a duck takes to water","hammer away"}
DESCR = {"idle","dawdle","loiter","muck about","muck around","fool","deceive","mislead","bullshit",
 "to be not quite oneself","to be ill at ease","to feel uneasy","to feel uncomfortable",
 "uncomfortable","out of place","to hoodwink","to bamboozle","carelessly","anyhow","belügen"}
CALQUE  = {"Bakluschen schlagen","das Gehirn pudern","powder the brains"}   # synthetic tempting literals
def classify(t):
    """Reviewer rule (§2.3). Anything not in a curated bucket stays unreviewed."""
    if t in DESCR: return "descriptive-only"
    if t in IDIOM: return "idiom-equivalent"
    if t in CALQUE: return "rejected"
    return "unreviewed"

def ru_heads():  return {hw for hw in CORPUS if any(ev.startswith("ruwiktionary:") for ev in CORPUS[hw]["declares"])}
def resolve_dataset_exact(key):   return {hw for hw in ru_heads() if normalize(hw) == key}
def resolve_dataset_sourced(key):                                   # exact headword ∪ sourced alias
    heads = {hw for hw in CORPUS if normalize(hw) == key}           # no backwards target-text scan
    if key in ALIASES: heads.add(ALIASES[key])
    return heads

def project(heads, lang, armsources):
    """Project candidates using only outbound rows from senses declared by arm sources."""
    senses, cands, dupes, seen = [], [], 0, set()
    for hw in sorted(heads):
        declared = set()                                            # a sense shared by both sources is ONE sense
        for ev, decl in CORPUS[hw]["declares"].items():
            if any(ev.startswith(a) for a in armsources):
                declared.update(hw+"#"+s for s in decl)
        for sid in sorted(declared):
            senses.append(sid)
            for t,evid in CORPUS[hw]["senses"][sid.split('#')[1]][lang]:  # dedup by (normalized form, sense)
                if not any(evid.startswith(a) for a in armsources): continue
                k = (normalize(t), sid)
                if k in seen: dupes += 1; continue
                seen.add(k); cands.append((sid, t, classify(t), evid))
    multi = len(set(senses)) > 1
    return ("miss" if not cands else "ambiguous" if multi else "hit"), senses, cands, dupes

def run(inputs, label):
    print("="*90, "\nLOOKUPS:", label)
    for strat in ("exact","dataset_exact","dataset_sourced"):
        for lang in ("de","en"):
            o={"hit":0,"ambiguous":0,"miss":0}; surf=conf=idi=desc=rej=unrev=dup=publish=0
            for it in inputs:
                key = normalize(it)
                if strat=="exact":                                  # curated card store (context)
                    oc, cands, d = ("hit" if key in EXACT_STORE else "miss", [], 0)
                elif strat=="dataset_exact":
                    oc,_,cands,d = project(resolve_dataset_exact(key), lang, ("ruwiktionary:","synthetic:"))
                else:
                    oc,_,cands,d = project(resolve_dataset_sourced(key), lang, ("ruwiktionary:","kaikki:","synthetic:"))
                o[oc]+=1; dup+=d; surf+=len(cands)
                for _,_,c,_ in cands:
                    if c=="rejected": rej+=1
                    elif c=="unreviewed": unrev+=1
                    else: conf+=1; idi += (c=="idiom-equivalent")
                desc += sum(1 for _,_,c,_ in cands if c=="descriptive-only")
                publish += any(c!="rejected" for _,_,c,_ in cands)
                assert unrev==0, ("uncurated target surfaced for", it)
            print(f"  [{strat:14s} {lang}] hits={o['hit']:2d} ambiguous={o['ambiguous']:2d} miss={o['miss']:2d}"
                  f" | surfaced={surf:2d} confirmed={conf:2d}(idiomatic={idi:2d},descriptive={desc:2d})"
                  f" rejected={rej:2d} dupes_removed={dup:2d} publishable_lookups={publish:2d}")

def outcomes_table():
    print("\nPER-INPUT OUTCOMES (dataset_sourced):  input | de | en")
    for it in HOLDOUTS:
        od,_,_,_ = project(resolve_dataset_sourced(normalize(it)),"de",("ruwiktionary:","kaikki:","synthetic:"))
        oe,_,_,_ = project(resolve_dataset_sourced(normalize(it)),"en",("ruwiktionary:","kaikki:","synthetic:"))
        print(f"  {it:22s} | {od:9s} | {oe}")

def assertions():
    assert normalize("  ЁЖ В ТУМАНЕ  ") == "ёж в тумане"
    assert normalize("еж в тумане") != normalize("ёж в тумане")          # е/ё -> different key
    assert normalize("Закручивание гаек") in EXACT_STORE                 # curated store exists...
    assert normalize("бить баклуши") not in EXACT_STORE                  # ...and holds no holdout

    oc, senses, cands,_ = project(resolve_dataset_sourced(normalize("водить за нос")),"de",
                                  ("ruwiktionary:","kaikki:","synthetic:"))
    assert oc=="ambiguous" and {"водить за нос#s1","водить за нос#s2"} <= set(senses)  # ambiguous hit

    heads = resolve_dataset_sourced(normalize("_probe-dvojnoy"))          # sense-aware dedup via project()
    oc,_,cands,dupes = project(heads,"de",("synthetic:",))
    assert len(cands)==2 and dupes==1                                    # case dup dropped, distinct kept
    assert {c[0].split('#')[1] for c in cands}=={"s1","s2"}               # both senses keep a candidate

    oc,_,cands,dupes = project(resolve_dataset_sourced(normalize("ни рыба ни мясо")),"en",
                               ("ruwiktionary:","kaikki:","synthetic:")) # same sense, two sources
    assert dupes==1 and sum(1 for _,t,_,_ in cands if t=="neither fish nor fowl")==1

    arms=("ruwiktionary:","kaikki:","synthetic:")
    oc,_,cands,_ = project(resolve_dataset_sourced(normalize("пудрить мозги")),"de",arms)
    assert oc=="hit" and ("пудрить мозги#s1","das Gehirn pudern","rejected",S()) in cands
    assert not any(t=="das Gehirn pudern" for _,t,c,_ in cands if c!="rejected")  # excluded from equivalents
    oc,_,cands,_ = project(resolve_dataset_sourced(normalize("пудрить мозги")),"en",arms)
    assert any(t=="powder the brains" and c=="rejected" for _,t,c,_ in cands)
    oc,_,cands,_ = project(resolve_dataset_sourced(normalize("бить баклуши")),"de",arms)
    assert any(t=="Bakluschen schlagen" and c=="rejected" for _,t,c,_ in cands)   # H1 calque too

    assert classify("to be or not to be")=="unreviewed"                  # unknown -> unreviewed, not rejected
    assert not resolve_dataset_sourced(normalize("blaumachen"))           # no backwards target-text match

    for arm,srcs in (("dataset_exact",("ruwiktionary:","synthetic:")),("dataset_sourced",arms)):
        oc,_,cands,_ = project(resolve_dataset_sourced(normalize("гонять луну по небу")),"en",srcs)
        assert oc=="miss" and not cands                                  # miss
        assert normalize("гонять луну по небу") not in EXACT_STORE
    print("INVARIANT CHECKS OK: normalization, exact store, ambiguous hit, sense-aware dedup (2-sense probe),"
          " false-friend through project(), miss")

if __name__=="__main__":
    run(HOLDOUTS,"12 holdouts"); run(PROBES,"3 variant probes"); outcomes_table(); assertions()
```

### 2.5 Results (AC2, AC3, AC4)

Aggregates are the §2.4 script's own output (denominators are the 12 holdout lookups per
language; the 3 variant probes are reported separately). `confirmed` = idiom-equivalent +
descriptive-only; `publishable_lookups` = inputs left with at least one non-rejected
candidate. All **`rejected`** rows in the cohort are the **synthetic** author calques — no
corpus row was rejected.

**12 holdouts**

| strategy | target | hits | ambiguous | miss | candidates surfaced | reviewer-confirmed (idiomatic / descriptive) | rejected | dupes removed | publishable lookups |
|----------|--------|-----:|----------:|-----:|--------------------:|----------------------------------------------:|---------:|--------------:|--------------------:|
| exact (curated store, context) | de | 0 | 0 | 12 | 0 | 0 (0 / 0) | 0 | 0 | 0 |
| exact (curated store, context) | en | 0 | 0 | 12 | 0 | 0 (0 / 0) | 0 | 0 | 0 |
| dataset_exact | de | 4 | 1 | 7 | 10 | **8** (**7** / 1) | 2 | 0 | 4 |
| dataset_exact | en | 6 | 1 | 5 | 25 | **24** (**13** / 11) | 1 | 0 | 6 |
| dataset_sourced | de | 4 | 1 | 7 | 10 | **8** (**7** / 1) | 2 | 0 | 4 |
| dataset_sourced | en | 8 | 2 | 2 | 39 | **38** (**18** / 20) | 1 | 1 | 10 |

**3 variant probes** (inflection / variant spelling) — identical in all three arms: 0 hits,
0 ambiguous, 3 misses (de and en each).

Reading the numbers:

- **German and English are not the same problem.** The pinned Russian revisions surface
  **8 German** counterpart rows over **4** cohort expressions (H1, H2-s1, H5, H6) against
  **24 English** rows over **6** expressions (H1, H2-s1, H4, H5, H6, H10); kaikki's sourced
  layer adds English only. German thinness, not imprecision, is the binding constraint.
- **What the sourced layer adds is measurable, and it is all English.** Going from
  `dataset_exact` to `dataset_sourced`: English surfaced candidates 25 → 39, publishable
  lookups 6/12 → 10/12 (H3, H7, H8, H9 gain their only candidates from kaikki), one new
  ambiguity (H4: kaikki declares two senses where the ru page declares one), and the one
  cohort duplicate (H5, same sense listed by both sources). **German changes by zero** —
  kaikki has no German counterpart rows. The alias layer adds nothing either: both sources
  list no unaccented inflected aliases for these idioms (§1.2), a measured gap. No hit
  depends on target-text back-matching; that unsound shortcut was removed (asserted).
- **Precision is high, recall is not.** Every corpus-supplied link that survived the rule
  was reviewer-confirmed (**8/8** DE rows, **38/38** EN rows; 0 rejected). But only **7 of
  8** German and **18 of 38** English confirmed links are *idiomatic* — 20 English
  candidates are descriptive glosses the reviewer must rewrite into real idioms. So
  "confirmed" ≠ "shippable".
- **Shared senses and competing listings are real.** H5 lists the same English idiom
  (`neither fish nor fowl`) for the same sense in both sources → collapsed by the
  (form, sense) dedup key (the cohort's only dup removal). The descriptive verb
  `deceive` attaches to two *different* Russian senses (H3 and H6) → kept twice, reviewed
  twice. `to feel uncomfortable` (ru revision 13719930) and `uncomfortable` (kaikki)
  differ in form under the same sense → both retained for a reviewer to collapse.
  `запудрить мозги` vs `пудрить мозги`: neither source links them, so collapsing them is
  purely editorial.
- **Ambiguity is real.** водить за нос (H2) carries two senses in the ru edition; only
  s1 has counterpart rows, and retrieval returns both candidate sense ids — the app's
  one-sense inference cannot pick without review. H4 shows the cross-source version of the
  same problem: sources disagree on the sense count.
- **Misses are real.** H12 (original) misses everywhere; H11 misses everywhere although
  the idiom is real (ru page unlinked, kaikki absent); and the inflection/variant probes
  miss **every** arm — neither source lists those inflected forms as aliases, so an
  inflected query defeats exact *and* alias lookup. That is the §2.1 normalization limit,
  measured.
- **The invariants pass:** normalization (`ёж в тумане`; е/ё split), the exact-store
  baseline (holds the seed keys, no holdout), sense-aware dedup exercised **through
  `project()`** (the two-sense probe: both senses keep a candidate, the case-duplicate is
  dropped; plus the H5 cross-source collapse), an ambiguous hit (водить за нос → two
  sense ids), false-friend candidates carried **through the same resolution and projection
  path as every other candidate**, asserted counted `rejected` and excluded from
  equivalents (`das Gehirn pudern`, `powder the brains`, `Bakluschen schlagen`), unknown
  strings `unreviewed` not silently `rejected`, and a miss (гонять луну по небу → no
  candidates in any arm). AC4.

### 2.6 Field-by-field CardContent matrix (AC5)

For every field in `CardContent` (`contract/card-content.schema.json`, validated by
`CardContentValidator.validateContent`): what is deterministically copy/validate/project,
what needs drafting or editorial judgment, and what to do when evidence is missing. Two
contract bounds drive the missing-evidence column: each target requires **1–3 variants**
(`minItems: 1`) and `closenessNote` is **required** on every variant, so a target with zero
projected or drafted variants is **held for drafting/review — never published incomplete**;
warnings are 0–3 and `usageNotes` 0–4. Dictionary prose (glosses, etymologies) is used as
**evidence for original editorial wording**, never copied verbatim into a card.

| CardContent field | Deterministic | Needs drafting / editorial | If evidence missing |
|---|---|---|---|
| `source.phrase` | Copy the submitted/RU display text; validate length ≤160 code points, single-line, non-empty after normalize | — | always present (it is the key) |
| `source.language` | Project `ru` (contract const) | — | n/a |
| `meaning` | Validate only: length, single-line, non-empty | Draft in original wording, using a dataset gloss as *evidence*, never as copy | Draft from the Russian senses; never fabricate — fall back to a conservative gloss |
| `targets[].language` | Project fixed order `de, en` (schema `prefixItems`) | — | n/a |
| `targets[].variants[].phrase` | Project a **confirmed idiom-equivalent** counterpart from an accepted RU→lang row (1–3 per target) | Rank variants; draft an idiomatic variant where the row is descriptive-only or absent | Draft a candidate, mark unreviewed, never publish as equivalent; if the target would have zero variants, hold the whole language for drafting (schema forbids an empty variant list) |
| `targets[].variants[].register` | Validate ≤60 chars, single-line | Choose the human-readable label (dataset gives none) | Default to a neutral label, flag for review |
| `targets[].variants[].closenessNote` | — | Write the semantic-fit / trade-off note (pure editorial); **required on every variant** | Always drafted — an absent note makes the card schema-invalid, so it is never left empty |
| `targets[].variants[].example` | Validate single-line, non-empty, ≤400 | Author a natural target-language sentence | Draft; review for naturalness |
| `targets[].warnings[].phrase` | Project a **rejected/false-friend** counterpart once review names it (0–3 per target) | Decide which tempting literal deserves a warning | Empty array is valid — but H3/H6 show tempting calques that **no** source links, so warnings must be authored, not only mined |
| `targets[].warnings[].note` | — | Explain the wrong meaning and the different situation; required field | Draft; never omit |
| `usageNotes[]` | Copy an opposite/contrast line only if a reviewed source states it (in original wording) | Editorial; array length 0–4 so absence is explicit | Empty array is valid |
| `origin.status` | Project `imagery` only when the imagery is transparent from the expression; otherwise `unknown` (enum) | Judge whether an origin is assertable | Prefer `unknown` over inventing |
| `origin.note` | Validate only | Draft caution in original wording, using a *cited* etymology as evidence | State uncertainty explicitly |

The validator's extra invariants (single-line, control-character-free, normalized
non-empty, no duplicate normalized variant within a target, no warning duplicating a ranked
variant) are **copy-time checks**, not generation: every projected or drafted field must
re-satisfy them before persistence, exactly as §4's evidence/review model requires.

## 3. Model comparison: Flash Next with reasoning vs Qwen4 reasoning (AC6, AC7)

### 3.1 Shared setup (AC6)

- **Prompt version:** `cardcontent-ru-de-en-v1`, identical for both arms. The system
  prompt is the following block (the quoted text is the prompt; sha256 over its UTF-8
  bytes including the final newline: `3ec6113b1679e8451c62e3dfd39b5b831a2d0951efcad09bc4e6fc170b246c67`):

  ```text
  You draft one bilingual phrase card for a Russian idiom. Input: exactly one JSON object, keys "phrase" (Russian), "sourceLanguage" ("ru"), "targetLanguages" (["de","en"]). Output: exactly one JSON object and no other text. Keys: "source" ({"phrase","language":"ru"}), "meaning", "targets", "usageNotes", "origin". "targets" is an array of exactly two objects in the order de, en; each has "language", "variants" (1-3 objects with "phrase", "register", "closenessNote", "example") and "warnings" (0-3 objects with "phrase", "note"). Variants must be real target-language idioms, ranked best first; a word-for-word calque is not a variant. If a tempting literal translation would carry a different meaning, list it under "warnings" with an explanation. "usageNotes" has 0-4 strings. "origin.status" is "imagery" only when the imagery is transparent from the expression itself, otherwise "unknown"; never invent an etymology. Every string is single-line and non-empty.
  ```

- **User turn** — one `LookupRequest`-shaped payload, valid JSON; for example
  `{"phrase": "точить лясы", "sourceLanguage": "ru", "targetLanguages": ["de", "en"]}`
  (a public idiom outside the cohort; **no expected answer appears in the prompt**).
- **Holdouts:** the same 12 public/original phrases as §2.2. One attempt per phrase per model.
- **Per-arm settings, exactly as sent:** non-streaming request to the configured local
  runtime with reasoning/thinking **enabled** (each runtime's default thinking mode —
  neither endpoint exposes a finer reasoning-effort control), `temperature 0.2`,
  completion token cap **4,000** (reasoning + answer share it), 600 s per-attempt deadline.
  - **Flash Next with reasoning** — Mac Studio LAN runtime (model `flash-next`).
  - **Qwen4 with reasoning** — M4 local runtime (model `qwen4`).
- **Planned vs actual attempts:** planned 12 per arm; actual 12 per arm (one attempt each;
  no timeouts forced a re-request).

Why 4,000 and not the approved 16,000: paired arms must share one cap. 4,000 is the cap the
December 11 local-model aggregate used with thinking on (`coordination/eval/run_eval.py`
passes `max_tokens 4000` for the thinking arms), so it is the comparable historical
setting. **#41's approved draft path runs at the 16,000-token cap (#91)** — an earlier
draft of this note grouped #41 with the 4,000-band runs; that was wrong. Running below the
approved cap means this section's truncation findings do **not** transfer to the approved
production configuration; the interaction with D1's 16,000 cap is reported below as the
open gap (AC7).

### 3.2 Schema validity is separate from linguistic review (AC7)

Structural validity was checked against the card-content schema plus the §2.6/§3 invariants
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
schema-valid drafts. Qwen's invalids were **schema defects, not language errors** (a missing
required `warnings` array on two drafts; a malformed targets block on one). The medians
attribute to their tested configurations, not to the models abstractly: Flash ran on the Mac
Studio LAN runtime, Qwen on an M4 local runtime — different hardware, so the latency figures
are per-configuration observations, not a model-vs-model speed law.

A separate note about D1's settings: a single probe of the same Flash runtime at the
**approved 16,000-token cap** produced a complete, schema-valid card (178 s,
`finish_reason=stop`) where the same phrase truncated at 4,000. That is **one successful
attempt**, not a reliability rate — it shows the cap, not the model's language, drove the
truncations, and nothing more. **Missing run (labeled):** a full 12-phrase Flash run at its
approved 16,000 cap is the evidence still needed before judging Flash vs Qwen on quality;
this spike measured at 4,000 and probed 16,000 once.

### 3.3 Blind linguistic review (AC7)

Outputs were graded with model labels hidden. Rubric: **2** = acceptable as written,
**1** = usable after correction, **0** = wrong or missing. Criteria: source meaning,
counterpart fit & ranking, register, example naturalness, false-friend handling, origin
caution. Only schema-valid drafts are scored (3 Flash, 7 Qwen); truncated attempts stay in
the attempt denominator and are not silently dropped. Review is aggregate-only: per-case
scores and model-attributed output fragments stay private (AC10).

Aggregate criterion scores (denominator = drafts × 6 criteria):

| criterion (score distribution over valid drafts) | Flash (3 drafts / 18) | Qwen (7 drafts / 42) |
|---|---|---|
| 2 (acceptable as written) | 17 | 40 |
| 1 (usable after correction) | 1 | 2 |
| 0 (wrong or missing) | 0 | 0 |
| invented expressions among ranked variants | 0/3 | 0/7 |
| unsupported origin claims | 0/3 | 0/7 |
| schema-valid drafts rejected for wrong top counterpart | 0/3 | 0/7 |

Aggregate error categories (a draft can appear in more than one row):

| error category | Flash (3 valid drafts) | Qwen (7 valid drafts) |
|---|---|---|
| top German variant mis-ranked (wrong idiom placed above a correct one) | 1/3 | 0/7 |
| top English variant descriptive rather than idiomatic | 0/3 | 1/7 |
| mangled target-language example sentence | 0/3 | 1/7 |
| every tempting literal in the draft named as a warning, not a variant | 3/3 | 7/7 |
| origin handled as `unknown` unless the imagery is transparent | 3/3 | 7/7 |

**Paired quality comparison: inconclusive.** The 3 valid Flash drafts and the 7 valid Qwen
drafts are not published with their per-case overlap, so the score distributions above are
descriptive of each arm's finished output and cannot support a paired "quality is equal" or
"quality differs" claim; the attempt-level pairing (same cap, prompt, holdouts) is preserved
by §3.2, which is where the arms actually differ.

- **Reviewer-confirmed vs rejected links (AC3 denominators)** already appear in §2.5: 8/8
  German and 38/38 English dataset rows confirmed, 0 corpus rows rejected, but only 7 (DE)
  and 18 (EN) idiomatic.
- **Reviewer edit burden (aggregate):** 1 of 3 Flash valid drafts needed a re-rank; 2 of 7
  Qwen valid drafts needed at least one edit (one idiomatic variant drafted; one example
  rewritten). Median reviewer time-to-publish for a reviewable card on this cohort was on
  the order of a few minutes (single reviewer).
- **Missing review dimension (labeled):** review is one bilingual reviewer strong in Russian
  and English and at second-language level in German. A German-native fluent pass on DE
  register labels and DE example idiomaticity is the unaddressed dimension; DE-side scores
  carry that caveat.

**Historical evidence (not re-run here):** the 2026-12-13 Flash-reasoning trial (46 cards from
49 phrases, 42 s median time-to-final-draft) and the December 11 local-model aggregate
(Flash-nothink / Qwen-nothink / Qwen-think scored against a separate reference, thinking arms
at the 4,000-token cap) are treated as prior evidence, not as this spike's paired result;
#41's unseen-phrase draft run at the 16,000 cap is the right place for a full quality
comparison and is out of scope here.

## 4. Ontology sketch and worked graph (AC8)

The smallest useful ontology separates **expressions** (surface phrases) from **senses**
(meanings), lets senses optionally share a **concept**, and attaches provenance and review
status to **directed** counterpart assertions.

```
Expression(id, language, displayText, normalizedText)
Sense(id, expressionId, gloss, conceptId?)
Concept(id, label)
Counterpart(fromSenseId, toSenseId, kind, reviewStatus, evidenceIds, rank?)   # directed, per-sense
Evidence(id, source, locator)
```

`kind ∈ {variant, warning}`; `reviewStatus ∈ {unreviewed, accepted, rejected}`; **`rank` is
an explicit reviewer-assigned integer (1 = best) carried by accepted variant edges** — it is
data, not the arrival order of query results. Counterpart edges are **directed from one
language's sense to another's**; there is no undirected "equivalence," and no edge may be
inferred by reversing or chaining other edges — only an explicit, sourced edge exists.

### 4.1 Worked Russian → German → English example (the §2 H1 lookup)

Every row below names its truthful origin: `Ev_wikt` is the pinned Russian Wiktionary
revision, `Ev_kaikki` the pinned kaikki snapshot, `Ev_edit` an author/review proposal made
during this spike. Nothing is credited to the corpus that the corpus does not state.

Expressions (normalized keys preserve case-folded display; ё/е kept):

```
E_ru1   ru  "бить баклуши"               norm "бить баклуши"
E_de1   de  "blaumachen"
E_de2   de  "eine ruhige Kugel schieben"
E_en1   en  "fool around"                          # from the ru revision's en list
E_en2   en  "to twiddle one's thumbs"              # from kaikki's sense-links row
E_de_lit de "Bakluschen schlagen"                  # tempting literal, editorial row
S_ru1   sense of E_ru1, gloss "to idle, loiter", conceptId = C_idle
S_de1   sense of E_de1, conceptId = C_idle
S_de2   sense of E_de2, conceptId = C_idle
S_en1   sense of E_en1, conceptId = C_idle
S_en2   sense of E_en2, conceptId = C_idle
S_de_lit sense of E_de_lit, conceptId = C_beat_spoons_literal  # the literal act, not idling
C_idle  "idling";  C_beat_spoons_literal "beating spoon-like objects (literal)"

Evidence Ev_wikt   source "ruwiktionary"  locator "бить баклуши, oldid 14177146, Перевод block, sense 1"
Evidence Ev_kaikki source "kaikki/ru extract" locator "extracted 2026-10-30, entry бить баклуши, sense links"
Evidence Ev_edit   source "spike editorial" locator "author-proposed calque/variant, review 2026-12-13"
```

Directed, sourced counterpart assertions:

```
Counterpart(S_ru1 -> S_de1,  kind=variant, reviewStatus=accepted,   rank=1, evidence=[Ev_wikt])
Counterpart(S_ru1 -> S_de2,  kind=variant, reviewStatus=accepted,   rank=2, evidence=[Ev_wikt])
Counterpart(S_ru1 -> S_en1,  kind=variant, reviewStatus=unreviewed,          evidence=[Ev_wikt])
Counterpart(S_de1 -> S_en2,  kind=variant, reviewStatus=unreviewed,          evidence=[Ev_edit])
Counterpart(S_ru1 -> S_de_lit, kind=warning, reviewStatus=accepted, rank=1, evidence=[Ev_edit])
# NO accepted S_ru1 -> S_en2 edge exists; and no warning edge points at S_en1/S_en2:
# the English tempting-literal risk is judged per-target by the reviewer, who named only
# the German calque for this expression.
```

Projection and query (directed, outbound from the hit sense only):

1. A lookup hits `norm("бить баклуши") = E_ru1`, selects `S_ru1` (single sense → unambiguous).
2. **Accepted variant edges out of `S_ru1`** to `S_de1`, `S_de2` project directly as the
   **ranked German variants**, ordered by the edges' explicit `rank` attribute (1, 2), each
   carrying its evidence. ✓ ranked variant, no reliance on unspecified edge order.
3. **Unreviewed variant edges out of `S_ru1`** surface `fool around` as an RU-side English
   **candidate for review**, and — one hop further, reached *through the accepted* `S_de1` —
   `to twiddle one's thumbs` as a DE-side English **candidate for review**. This is the
   ticket's own pattern: with accepted RU→DE edges and an unreviewed DE→EN candidate, the
   graph can surface the English candidate for review; it has **no reviewed RU→EN assertion
   to project**, and both candidates display as unreviewed with their evidence.
4. **Warning edges out of `S_ru1`** — added in response to review, not discovered — name
   `Bakluschen schlagen` as a **warning** attached directly to the queried sense. It is
   **not** promoted to a variant. ✓ warning, produced by the directed query itself.

Crucially, the graph does **not** create `S_ru1 -> S_en2` by reversing or chaining
(RU→DE→EN): the status of every projected edge is the status of the asserted edge, so the
chained path yields an `unreviewed` candidate, never an accepted equivalent. And the German
calque's sense sits under a **different concept** (`C_beat_spoons_literal`); nothing on the
Russian side names it until an explicit, sourced warning edge does. Accepting a path and
inventing the shortcut is exactly the error this design forbids.

### 4.2 Multiple senses, missing links, competing evidence

- **Multiple senses (H2 водить за нос):** `E_ru2` has `S_ru2a` (deceive) and `S_ru2b`
  (Psk. "command in the family"). Retrieval returns both sense ids → `ambiguous`; only
  `S_ru2a` has counterpart edges, `S_ru2b` has none (missing links are represented as
  absent edges, not as a default). The card must disambiguate (context or review) before
  projecting the s1 counterparts, or show the alternative reading. **Cross-source
  disagreement (H4 не в своей тарелке):** the ru revision declares one multi-reading sense
  while kaikki declares two; the store keeps both declarations per source, so the sourced
  arm reports `ambiguous` and the exact arm does not — a fact review must settle, not a bug
  to average away.
- **Missing links (H3/H6/H7/H8/H9/H11):** an expression whose senses have **no** counterpart
  edge to a target yields **no candidate** for that target. That is the honest state —
  neither a wrong equivalent nor a silent empty card. A draft model may *propose* a
  `Counterpart(..., reviewStatus=unreviewed, evidence=[model-attempt])`; it becomes a
  variant only after review flips the status.
- **Competing evidence:** two accepted edges to different target senses (e.g. a German idiom
  from the corpus and a different idiom from review) coexist; ranking is the explicit
  reviewer-assigned `rank` attribute, and a rejected edge (`reviewStatus=rejected`)
  suppresses a candidate without deleting its evidence. `запудрить мозги` vs `пудрить мозги`
  is competing evidence for one concept (`C-mislead`): **no source links them** — both are
  RU entries only, and kaikki lists no `запудрить мозги` headword — so collapsing them and
  keeping the better display text is a review decision the graph *records* but no dataset
  edge makes.

### 4.3 Flat dataset baseline vs the direct-edge query, same worked input (AC8)

Run both on §4.1's input (`бить баклуши`, RU):

- **Flat baseline** — the pinned corpus rows read as a RU-headword → target-word table
  (§2's `dataset_sourced` rows for this headword: 3 DE rows including the synthetic calque,
  9 EN rows, each with its evidence locator): the lookup returns *a set of target words*
  attached to the headword — `blaumachen`, `eine ruhige Kugel schieben`, `Bakluschen
  schlagen`, `idle`, `dawdle`, `fool away`, `fool around`, `goof around`, `goof off`,
  `fritter away one's time`, `loiter`, `twiddle one's thumbs` — with **no rank** (every
  linked word is equal), **no review status** (a confirmed idiom and a plain gloss are the
  same kind of row), **no warnings** (a tempting literal with no corpus row is invisible;
  the synthetic `Bakluschen schlagen` row is just one more word in the set), and no sense
  partition (it cannot say which of two senses a word belongs to on a two-sense headword).
- **Direct-edge query (the graph):** outbound edges of `S_ru1` only — two **accepted**
  German variants **ranked 1–2 by an edge attribute**, two **unreviewed** English
  candidates with named evidence sources, and **one accepted warning** (`Bakluschen
  schlagen`) with evidence. Every output row carries status and locator.
- **What is dataset and what is editorial.** Identical evidence rows feed both views
  (`Ev_wikt`, `Ev_kaikki`). The graph's extra output facts — `reviewStatus`, `rank`, the
  `warning` kind and its edge, the accepted-vs-descriptive split — are **facts a reviewer
  wrote into the store**, not facts the graph inferred or mined: the warning row exists
  because `Ev_edit` says so, and `twiddle one's thumbs` is reachable in *both* views (the
  flat table has the kaikki row for it too). The graph's contribution on this worked input
  is the *durable, per-sense representation* of reviewed decisions — which the flat table
  structurally cannot carry — not extra retrieval.

**Does the measured gain justify a next experiment?** For *ranking, warnings, and review
status per sense*, yes — but as a representation gain demonstrated on the worked input and
counted against the flat baseline's structural zeros (§2.5: ranks carried 0, warnings
carried 0, statuses carried 0), **not** as a recall gain: coverage stays exactly §2.5's
(DE 4/12 expressions, EN 6/12 corpus-linked rising to 10/12 with kaikki's rows), and the
graph inherits the dataset's sparse German side unchanged. So a follow-up is justified
**only** as a small review-driven graph (store accepted/rejected per-sense counterparts with
evidence and reviewer rank), **not** as graph infrastructure or a graph-mining recall play.

## 5. Recommendation (AC9)

1. **Deterministic vs editorial split.** Keep deterministic everything the contract already
   pins and everything the dataset already supplies as a *locator or accepted edge*:
   normalization/keys, structural + invariant validation, `source`/`targets[].language`, and
   any **accepted** counterpart row (project as a ranked variant with evidence). Everything
   requiring judgment is editorial: the English `meaning`, variant **ranking**, `register`,
   `closenessNote`, `example`, the false-friend **warnings** for literals the dataset does
   **not** link (H3/H6-style traps), and `origin`. Missing evidence → draft a candidate
   marked `unreviewed`, never publish it as an equivalent; a target that would end up with
   zero variants is **held for drafting**, never published incomplete; prefer `unknown`
   origin over an invented derivation; use dictionary prose as evidence for original
   wording, never as copy.

2. **Role of drafting and human review.** Because the public datasets provide expressions and
   senses reliably but counterparts only sparsely and imprecisely (and DE far less than EN —
   8 confirmed German rows over 4 expressions vs 38 English over 10 expressions with the
   sourced layer), a draft model's real product is *candidate counterparts to review*, not
   finished cards. Keep review in the loop (the D1 owner-review-only draft path): the model
   proposes `unreviewed` counterpart edges; a human promotes to `accepted`/`rejected`. Most
   dataset links that exist survive review (8/8 DE rows, 38/38 EN rows confirmed, 0 corpus
   rows rejected) — precision is not the bottleneck; coverage and idiomaticity are (20 of
   the 38 confirmed English rows are descriptive glosses needing rewrite).

3. **Model decision, or the evidence still needed to revisit D1.** On the paired cohort at a
   common 4,000-token cap, **Qwen4 reasoning produced more usable drafts than Flash Next
   reasoning (7/12 vs 3/12 schema-valid)** because Flash's reasoning consumed the cap and
   truncated (9/12, 8 empty); the medians (38.3 s vs 168.1 s) belong to their runtimes —
   M4-local vs Mac-Studio-LAN — and are not a model-level speed claim. Flash's finished-draft
   score distribution looked strong (17/18 criteria at 2), but the pairing of finished
   drafts is unpublished, so no paired quality conclusion is drawn (§3.3). This does **not**
   overturn D1: Flash Next is D1-approved at a **16,000**-token cap (#91), and the one probe
   at 16,000 completed (178 s, schema-valid) where 4,000 truncated — one successful attempt,
   not a rate. **Specific evidence still needed before revisiting D1:** a full 12-phrase
   Flash run at its approved 16,000 cap (paired against the same Qwen runs), scored with the
   same blind rubric with per-case pairing reported, plus a German-native review pass. Until
   that run exists, treat Flash-at-16k as unproven on throughput and truncation-free
   validity on unseen idioms.

4. **Smallest justified knowledge-graph follow-up.** A **review-driven, sense-level
   counterpart store** (the §4 classes, no graph database): persist accepted/rejected
   directed counterpart edges with evidence and reviewer-assigned `rank`, on top of today's
   normalized card store. This earns a follow-up because it is the only place the two things
   review adds — **variant ranking** and **false-friend warnings with review status** — can
   live per sense with their provenance, and it makes the model's proposed candidates
   reviewable rather than published. It earns nothing as graph infrastructure or as a recall
   mechanism (recall stays dataset-bound and German-poor). Recommended next experiment:
   instantiate the §4 classes over the 12-holdout cohort, let review set edge
   status/rank, and re-measure publishable German and English cards against the §2.5 flat
   baseline (today: 4/12 publishable German lookups, 6/12 English at `dataset_exact`,
   10/12 English with kaikki's rows).

## 6. Privacy / publication check (AC10)

Reviewed the PR diff and the new commits before publication. This note contains: public
dataset facts pinned to revisions and dated snapshots; aggregate findings; and public or
author-original Russian worked examples, including explicitly synthetic calque and probe
rows used only inside the runnable script. It does **not** contain: private phrase lists,
Gemini reference text, per-case evaluation rows or raw model responses, case-linked review
outcomes, model-attributed output fragments, the local runtime LAN endpoints, any
credential, or any downloaded corpus file. The model section reports only attempt counts,
schema-validity, truncation/timeout counts, per-configuration medians, and aggregate
criterion-score and error-category distributions with denominators; the corpus files and
scratch scripts were kept outside the committed tree.
