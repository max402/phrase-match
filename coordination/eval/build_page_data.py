#!/usr/bin/env python3
"""Assemble eval results, Gemini references and grades into page/data.json."""
import sys, json, os, statistics, importlib.util
D = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("e", os.path.join(D, "run_eval.py"))
e = importlib.util.module_from_spec(spec); spec.loader.exec_module(e)
import hashlib, shutil
R = os.environ.get("EVAL_RESULTS")
if not R: raise SystemExit("Set EVAL_RESULTS to the private results directory (phrase-level results are not kept in the public repo; see coordination/eval/README.md).")
OUT = None  # set after R is known
# Grades belong to a fixed snapshot of model outputs: refuse to build if any graded input is missing or changed.
REQUIRED = ["flash-nothink.jsonl", "qwen-nothink.jsonl", "qwen-think.jsonl", "qwen-think-retry16k.jsonl", "grades.json", "grades-retry.json"]
_manifest = json.load(open(os.path.join(R, "graded-inputs.json"), encoding="utf-8"))
_files = _manifest.get("files", {})
_absent = [n for n in REQUIRED if n not in _files]
if _absent: raise SystemExit(f"graded-inputs.json does not pin required inputs: {_absent}")
# Read each input once; verify and parse the same bytes, so a file replaced mid-build cannot slip in.
BYTES = {}
for _name in REQUIRED:
    _sha = _files[_name]
    _p = os.path.join(R, _name)
    if not os.path.exists(_p): raise SystemExit(f"graded input missing: {_name} (fresh runs go to a separate EVAL_RESULTS dir)")
    with open(_p, "rb") as _f: BYTES[_name] = _f.read()
    if hashlib.sha256(BYTES[_name]).hexdigest() != _sha: raise SystemExit(f"graded input changed since grading: {_name}")
def text(name): return BYTES[name].decode("utf-8")
def load(name):
    # Exactly one record per phrase: a duplicate would silently replace the graded answer.
    out = {}
    for l in text(name + ".jsonl").splitlines():
        if not l.strip(): continue
        rec = json.loads(l)
        if rec["phrase"] in out: raise SystemExit(f"{name}.jsonl has two records for {rec['phrase']!r}")
        out[rec["phrase"]] = rec
    return out
runs = {"flash-nothink": load("flash-nothink"), "qwen-nothink": load("qwen-nothink"), "qwen-think": load("qwen-think")}
retry = load("qwen-think-retry16k")
first_attempt_failed = {k for k, v in runs["qwen-think"].items() if not v.get("json")}
for k in retry:
    if k not in first_attempt_failed: raise SystemExit(f"retry record for {k!r} has no failed first attempt")
for k, v in retry.items():
    first = runs["qwen-think"].get(k, {})
    v = dict(v) if v.get("json") else dict(first)
    v["total_s"] = round((first.get("total_s") or 0) + (retry[k].get("total_s") or 0), 2)  # time to final outcome, both attempts
    runs["qwen-think"][k] = v
# Grades are keyed P<n> but each entry in grades.json names its phrase; join on the phrase, never on row order.
raw_grades = json.loads(text("grades.json"))
_seen = {}
for _k, _v in raw_grades.items():
    if _v["phrase"] in _seen: raise SystemExit(f"grades.json has two entries ({_seen[_v['phrase']]}, {_k}) for {_v['phrase']!r}")
    _seen[_v["phrase"]] = _k
by_phrase = {v["phrase"]: dict(v) for v in raw_grades.values()}
p_to_phrase = {k: v["phrase"] for k, v in raw_grades.items()}
rg = os.path.join(R, "grades-retry.json")
# A successful retry replaces the failed answer, so it must carry its own qwen-think grade, and a retry grade
# must belong to a successful retry; otherwise the page would pair an answer with another attempt's score.
retry_ok = {k for k, v in retry.items() if v.get("json")}
regraded = set()
for k, v in json.loads(text("grades-retry.json")).items():
    if k not in p_to_phrase: raise SystemExit(f"grades-retry.json key {k} has no phrase in grades.json")
    ph = p_to_phrase[k]
    if ph not in retry_ok or set(v) != {"qwen-think"}:
        raise SystemExit(f"grades-retry.json {k}: only qwen-think grades for successful retries are allowed")
    by_phrase[ph].update(v); regraded.add(ph)
if retry_ok - regraded:
    raise SystemExit(f"successful retry without a qwen-think grade in grades-retry.json: {sorted(retry_ok - regraded)[0]!r}")
def corpus_digest(items):
    # Order-independent digest of the phrase -> Gemini reference mapping the grades were made against.
    pairs = sorted((it["phrase"], it["gemini_reference"]) for it in items)
    return hashlib.sha256(json.dumps(pairs, ensure_ascii=False).encode("utf-8")).hexdigest()
corpus = e.phrases() if os.environ.get('EVAL_REVERSE') is None else list(reversed(e.phrases()))  # EVAL_REVERSE: reorder self-check
_titles = [it["phrase"] for it in corpus]
if len(set(_titles)) != len(_titles): raise SystemExit("the phrase corpus has duplicate titles; grades could not be joined unambiguously")
if corpus_digest(corpus) != _manifest.get("corpus_sha256"):
    raise SystemExit("the phrase corpus (titles or Gemini references) differs from the one the grades were made against")
missing = [it["phrase"] for it in corpus if it["phrase"] not in by_phrase]
extra = set(by_phrase) - {it["phrase"] for it in corpus}
if missing or extra: raise SystemExit(f"grades do not match the corpus: missing={missing[:3]} extra={sorted(extra)[:3]}")
phr = []
PRIMARY = ["flash-nothink", "qwen-nothink", "qwen-think"]
for r in PRIMARY:
    gone = [it["phrase"] for it in corpus if it["phrase"] not in runs[r]]
    if gone: raise SystemExit(f"{r}: no output record for {len(gone)} phrase(s), e.g. {gone[0]!r}")
for k in retry:
    if k not in first_attempt_failed: raise SystemExit(f"retry record for {k!r} has no failed first attempt")
for it in corpus:
    for r in PRIMARY:
        sc = (by_phrase[it["phrase"]].get(r) or {}).get("score")
        if not isinstance(sc, int) or isinstance(sc, bool) or not 0 <= sc <= 5:
            raise SystemExit(f"{r}: grade for {it['phrase']!r} must be an integer 0-5, got {sc!r}")
        if not runs[r][it["phrase"]].get("json") and sc != 0:
            raise SystemExit(f"{r}: {it['phrase']!r} has no parsed answer but a non-zero grade")
for i, it in enumerate(corpus, 1):
    g = by_phrase[it["phrase"]]
    row = {"id": i, "phrase": it["phrase"], "gemini": it["gemini_reference"], "runs": {}}
    for r, data in runs.items():
        x = data.get(it["phrase"], {})
        row["runs"][r] = {"card": x.get("json"), "total_s": x.get("total_s"),
                          # Older runs stored total time as "first token" when no content arrived; no content means no first token.
                          "ttft_s": x.get("ttft_s") if x.get("raw") else None,
                          "score": (g.get(r) or {}).get("score"), "note": (g.get(r) or {}).get("note", "")}
    phr.append(row)
summary = {}
for r in runs:
    sc = [p["runs"][r]["score"] or 0 for p in phr]
    ts = [p["runs"][r]["total_s"] for p in phr if p["runs"][r]["total_s"]]
    summary[r] = {"mean": round(sum(sc) / len(sc), 2), "good": sum(1 for s in sc if s >= 4),
                  "valid": sum(1 for p in phr if p["runs"][r]["card"]),
                  "flags": sum(1 for p in phr if "HALLUC" in (p["runs"][r]["note"] or "").upper()),
                  "ttft_under_1s": sum(1 for p in phr if (p["runs"][r]["ttft_s"] or 99) < 1),
                  "median_outcome_s": round(statistics.median(ts), 1) if ts else None}
# The page's written recommendation describes one specific graded run. It is shown only when the verified
# inputs are exactly those files (fingerprint of the pinned hashes and the corpus digest), never by label alone.
ORIGINAL_FINGERPRINT = "ce5d0a0c8a63469ccf3546e67f434ba7c705c28bf8620c319eab60dbdc86dcc4"
_fp = hashlib.sha256(json.dumps([sorted(_files.items()), _manifest.get("corpus_sha256")]).encode()).hexdigest()
OUT = os.environ.get("EVAL_OUT") or os.path.join(R, "page", "data.json")
sys.path.insert(0, D); from private_path import require_outside_git
OUT = require_outside_git(OUT)
os.makedirs(os.path.dirname(OUT), exist_ok=True)
if not os.environ.get("EVAL_OUT"): shutil.copyfile(os.path.join(D, "page", "index.html"), require_outside_git(os.path.join(os.path.dirname(OUT), "index.html")))
# Serialize fully first (strict JSON), then replace atomically, so a failed build keeps the previous page.
_payload = json.dumps({"snapshot": _manifest.get("snapshot"), "original_2026_12_11": _fp == ORIGINAL_FINGERPRINT, "n": len(phr), "summary": summary, "phrases": phr}, allow_nan=False, ensure_ascii=False)
_tmp = OUT + ".tmp"
with open(_tmp, "w", encoding="utf-8") as _f: _f.write(_payload)
os.replace(_tmp, OUT)
print(json.dumps(summary, indent=1))
print(f"page: {os.path.dirname(OUT)}  (serve with: python3 -m http.server --bind 127.0.0.1 -d {os.path.dirname(OUT)} 8765)", file=sys.stderr)
