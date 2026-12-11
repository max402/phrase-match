#!/usr/bin/env python3
"""Assemble eval results, Gemini references and grades into page/data.json."""
import json, os, statistics, importlib.util
D = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("e", os.path.join(D, "run_eval.py"))
e = importlib.util.module_from_spec(spec); spec.loader.exec_module(e)
R = os.path.join(D, "results")
def load(name):
    p = os.path.join(R, name + ".jsonl")
    return {json.loads(l)["phrase"]: json.loads(l) for l in open(p, encoding="utf-8")} if os.path.exists(p) else {}
runs = {"flash-nothink": load("flash-nothink"), "qwen-nothink": load("qwen-nothink"), "qwen-think": load("qwen-think")}
retry = load("qwen-think-retry16k")
for k, v in retry.items():
    if v.get("json"): runs["qwen-think"][k] = v
grades = json.load(open(os.path.join(R, "grades.json"), encoding="utf-8"))
rg = os.path.join(R, "grades-retry.json")
if os.path.exists(rg):
    for k, v in json.load(open(rg, encoding="utf-8")).items(): grades.setdefault(k, {}).update(v)
phr = []
for i, it in enumerate(e.phrases(), 1):
    g = grades.get(f"P{i}", {})
    row = {"id": i, "phrase": it["phrase"], "gemini": it["gemini_reference"], "runs": {}}
    for r, data in runs.items():
        x = data.get(it["phrase"], {})
        row["runs"][r] = {"card": x.get("json"), "total_s": x.get("total_s"), "ttft_s": x.get("ttft_s"),
                          "score": (g.get(r) or {}).get("score"), "note": (g.get(r) or {}).get("note", "")}
    phr.append(row)
summary = {}
for r in runs:
    sc = [p["runs"][r]["score"] or 0 for p in phr]
    ts = [p["runs"][r]["total_s"] for p in phr if p["runs"][r]["total_s"]]
    summary[r] = {"mean": round(sum(sc) / len(sc), 2), "good": sum(1 for s in sc if s >= 4),
                  "valid": sum(1 for p in phr if p["runs"][r]["card"]),
                  "flags": sum(1 for p in phr if "HALLUC" in (p["runs"][r]["note"] or "").upper()),
                  "median_total_s": round(statistics.median(ts), 1) if ts else None}
json.dump({"summary": summary, "phrases": phr}, open(os.path.join(D, "page", "data.json"), "w", encoding="utf-8"), ensure_ascii=False)
print(json.dumps(summary, indent=1))
