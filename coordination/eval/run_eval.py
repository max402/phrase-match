#!/usr/bin/env python3
"""Run the Gemini example phrases (wiki raw/example-phrases-max.md.md) through local models.
Usage: run_eval.py <flash|qwen> <think|nothink> <out.jsonl>
Streams each request to measure time to first answer token and total time."""
import os
import math, urllib.error
import json, os, re, sys, time, urllib.request

SRC = os.environ.get("PHRASES_FILE", os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "phrase-match-llm-wiki", "raw", "example-phrases-max.md.md"))
SERVERS = {"flash": ("http://192.168.2.163:8000", "flash-next"), "qwen": ("http://192.168.2.194:8000", "qwen4")}
SYSTEM = """You are PhraseMatch, an expert in cross-lingual idioms. The user types a phrase, idiom, proverb or slang expression in their language.
Find the closest IDIOMATIC equivalents (what a native speaker would actually say in the same situation), not literal translations.
Target languages: every language among Russian (ru), German (de) and English (en) that is not the source language.
Answer with ONLY a JSON object, no prose, in this shape:
{"source_language": "ru|de|en|uk|other",
 "literal_translation": "word-for-word English rendering",
 "meaning": "what it means and when it is used (English, 1-2 sentences)",
 "targets": {"<lang>": [{"phrase": "...", "closeness": "exact|close|partial", "register": "neutral|colloquial|vulgar|formal|bookish", "note": "how it differs or when to prefer it", "example": "one natural example sentence in that language"}]},
 "false_friends": ["similar-looking expressions that mean something else, with the difference"],
 "origin": "short etymology / origin note, say 'unknown' rather than invent"}
Give 2-3 variants per target language, best first. Be accurate; do not invent idioms."""

def phrases():
    if not os.path.exists(SRC):
        raise SystemExit(f"Phrase corpus not found: {SRC}\nSet PHRASES_FILE to the wiki's raw/example-phrases-max.md.md (see coordination/eval/README.md).")
    text = open(SRC, encoding="utf-8").read()
    parts = re.split(r"^## ", text, flags=re.M)[1:]
    out = []
    for p in parts:
        title, _, body = p.partition("\n")
        out.append({"phrase": title.strip(), "gemini_reference": body.strip().rstrip("-").strip()})
    return out

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect refused: the token and phrases go only to the configured endpoint", headers, fp)
# LAN model endpoints only: no proxy discovery (env or system), no redirects.
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect)

def ask(base, model, key, phrase, think):
    body = {"model": model, "stream": True, "max_tokens": int(os.environ.get("MAXTOK", 4000 if think else 1500)), "temperature": 0.3,
            "messages": [{"role": "system", "content": SYSTEM}, {"role": "user", "content": phrase}]}
    if not think:
        body["chat_template_kwargs"] = {"enable_thinking": False}
    req = urllib.request.Request(base + "/v1/chat/completions", data=json.dumps(body).encode(),
                                 headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"})
    t0 = time.monotonic(); ttft = None; content = []; reasoning = []
    with OPENER.open(req, timeout=600) as r:
        for line in r:
            line = line.decode("utf-8", "replace").strip()
            if not line.startswith("data:"): continue
            data = line[5:].strip()
            if data == "[DONE]": break
            try: delta = json.loads(data)["choices"][0].get("delta", {})
            except Exception: continue
            if delta.get("reasoning_content"): reasoning.append(delta["reasoning_content"])
            if delta.get("content"):
                if ttft is None: ttft = time.monotonic() - t0
                content.append(delta["content"])
    total = time.monotonic() - t0
    raw = "".join(content)
    m = re.search(r"\{.*\}", raw, re.S)
    parsed = None
    if m:
        def _no_constants(c): raise ValueError(f"non-standard JSON constant {c}")
        def _finite(x):
            v = float(x)
            if not math.isfinite(v): raise ValueError(f"non-finite number {x}")
            return v
        try: parsed = json.loads(m.group(0), parse_constant=_no_constants, parse_float=_finite,
                                 parse_int=lambda x: int(x) if math.isfinite(float(x)) else _finite(x))
        except Exception: parsed = None
    # No content token means no first token: record null, never the total time.
    return {"ttft_s": round(ttft, 2) if ttft is not None else None, "total_s": round(total, 2), "raw": raw, "json": parsed,
            "reasoning_chars": len("".join(reasoning))}

def main():
    who, mode, out = sys.argv[1], sys.argv[2], sys.argv[3]
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__))); from private_path import require_outside_git
    out = require_outside_git(out)
    base, model = SERVERS[who]
    key = open(os.path.expanduser(f"~/.cache/local-workers/{who}.key")).read().strip()
    done = set()
    only = None
    if os.environ.get("ONLY_FAILED_FROM"):
        only = {json.loads(l)["phrase"] for l in open(os.environ["ONLY_FAILED_FROM"], encoding="utf-8") if not json.loads(l).get("json")}
    if os.path.exists(out):
        done = {json.loads(l)["phrase"] for l in open(out, encoding="utf-8")}
    with open(out, "a", encoding="utf-8") as f:
        for item in phrases():
            if item["phrase"] in done: continue
            if only is not None and item["phrase"] not in only: continue
            try: res = ask(base, model, key, item["phrase"], mode == "think")
            except Exception as e: res = {"error": str(e)}
            f.write(json.dumps({"model": who, "mode": mode, "phrase": item["phrase"], **res}, ensure_ascii=False, allow_nan=False) + "\n"); f.flush()
            print(who, mode, item["phrase"][:40], res.get("ttft_s"), res.get("total_s"), "ok" if res.get("json") else "NOJSON", flush=True)

if __name__ == "__main__":
    main()
