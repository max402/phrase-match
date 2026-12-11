#!/usr/bin/env python3
"""Condense eval results + Gemini references into one markdown file for grading."""
import json, sys, importlib.util
spec = importlib.util.spec_from_file_location("e", __file__.replace("condense.py", "run_eval.py"))
e = importlib.util.module_from_spec(spec); spec.loader.exec_module(e)
import os
import sys
R = os.environ["EVAL_RESULTS"].rstrip("/") + "/"
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__))); from private_path import require_outside_git
require_outside_git(R)
runs = ["flash-nothink", "qwen-nothink", "qwen-think"]
data = {r: {json.loads(l)["phrase"]: json.loads(l) for l in open(R + r + ".jsonl", encoding="utf-8")} for r in runs}
out = []
for i, item in enumerate(e.phrases(), 1):
    p = item["phrase"]
    out.append(f"\n## P{i}. {p}\n\n### Gemini reference\n{item['gemini_reference'][:1800]}\n")
    for r in runs:
        row = data[r].get(p)
        out.append(f"\n### {r}")
        if not row or not row.get("json"):
            out.append("(no valid JSON answer)" + (f" error={row.get('error')}" if row and row.get('error') else ""))
            continue
        j = row["json"]
        out.append(f"meaning: {j.get('meaning','')}")
        for lang, vs in (j.get("targets") or {}).items():
            vs = vs if isinstance(vs, list) else []
            out.append(f"{lang}: " + " | ".join(f"{v.get('phrase')} [{v.get('closeness')}]" for v in vs if isinstance(v, dict)))
        ff = j.get("false_friends") or []
        if ff: out.append("false friends: " + "; ".join(map(str, ff))[:400])
        out.append(f"origin: {str(j.get('origin',''))[:300]}")
open(R + "condensed.md", "w", encoding="utf-8").write("\n".join(out))
print("wrote", R + "condensed.md")
