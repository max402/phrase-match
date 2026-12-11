#!/bin/bash
# Regressions for build_page_data.py, written to a private temp dir (the outputs contain the private corpus):
#  1. grades follow phrases, not row order (build normal and reversed, compare);
#  2. a missing graded input (the retry log) makes the build fail, also when its manifest entry is gone;
#  3. an edited Gemini reference under an unchanged title is rejected;
#  4. a different 50-row run that reuses the snapshot label is not marked as the original;
#  5. incomplete snapshots, missing retry grades and malformed answers are caught;
#  6. outputs are refused inside any Git worktree.
# Needs PHRASES_FILE and EVAL_RESULTS.
set -eu
: "${PHRASES_FILE:?set PHRASES_FILE to the evaluated corpus}"
: "${EVAL_RESULTS:?set EVAL_RESULTS to the private results directory}"
SRC="$EVAL_RESULTS"
D="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
EVAL_OUT="$T/a.json" python3 "$D/build_page_data.py" >/dev/null
EVAL_OUT="$T/b.json" EVAL_REVERSE=1 python3 "$D/build_page_data.py" >/dev/null
python3 - "$T/a.json" "$T/b.json" <<'PY'
import json,sys
a=json.load(open(sys.argv[1]))["phrases"]; b=json.load(open(sys.argv[2]))["phrases"]
f=lambda rows:{r["phrase"]:{k:(v["score"],v["note"]) for k,v in r["runs"].items()} for r in rows}
assert f(a)==f(b), "grades moved with row order"
assert [r["phrase"] for r in a]==[r["phrase"] for r in reversed(b)]
print("reorder check ok")
PY
mkdir "$T/res" && cp "$SRC"/*.json "$SRC"/*.jsonl "$T/res/" && rm "$T/res/qwen-think-retry16k.jsonl"
if EVAL_RESULTS="$T/res" EVAL_OUT="$T/c.json" python3 "$D/build_page_data.py" >/dev/null 2>&1; then echo "FAIL: built without the retry log"; exit 1; fi
echo "missing-input check ok"
# 3. removing a file AND its manifest entry still fails, with a specific error
python3 - "$T/res/graded-inputs.json" <<'PY'
import json,sys; m=json.load(open(sys.argv[1])); del m["files"]["qwen-think-retry16k.jsonl"]; json.dump(m,open(sys.argv[1],"w"))
PY
if out=$(EVAL_RESULTS="$T/res" EVAL_OUT="$T/d.json" python3 "$D/build_page_data.py" 2>&1); then echo "FAIL: built with an incomplete manifest"; exit 1; fi
[[ "$out" == *"does not pin required inputs"* ]] || { echo "FAIL: unexpected error: $out"; exit 1; }
echo "incomplete-manifest check ok"
# 4. an edited Gemini reference under an unchanged title is rejected; reordering alone is accepted (checked above)
python3 - "$PHRASES_FILE" "$T/edited.md" <<'PY'
import sys; t=open(sys.argv[1],encoding="utf-8").read(); i=t.index("\n",t.index("## "))+1
open(sys.argv[2],"w",encoding="utf-8").write(t[:i]+"EDITED REFERENCE LINE\n"+t[i:])
PY
if out=$(PHRASES_FILE="$T/edited.md" EVAL_OUT="$T/e.json" python3 "$D/build_page_data.py" 2>&1); then echo "FAIL: built with an edited reference"; exit 1; fi
[[ "$out" == *"differs from the one the grades were made against"* ]] || { echo "FAIL: unexpected error: $out"; exit 1; }
echo "edited-reference check ok"
# 5. a different run that reuses the snapshot label is not shown as the original (narrative gated by fingerprint)
python3 - "$(cd "$(dirname "$0")" && pwd)" "$T/a.json" <<'PY'
import json,sys; assert json.load(open(sys.argv[2]))["original_2026_12_11"] is True, "original run not recognised"
PY
mkdir "$T/fake" && cp "$SRC"/*.json "$SRC"/*.jsonl "$T/fake/"
python3 - "$T/fake" <<'PY'
import json,sys,hashlib,os
d=sys.argv[1]; g=json.load(open(f"{d}/grades.json"))
for v in g.values():
    for k,r in v.items():
        if isinstance(r,dict): r["score"]=0
json.dump(g,open(f"{d}/grades.json","w"),ensure_ascii=False)
m=json.load(open(f"{d}/graded-inputs.json")); m["files"]["grades.json"]=hashlib.sha256(open(f"{d}/grades.json","rb").read()).hexdigest()
json.dump(m,open(f"{d}/graded-inputs.json","w"))
PY
EVAL_RESULTS="$T/fake" EVAL_OUT="$T/f.json" python3 "$D/build_page_data.py" >/dev/null
python3 - "$T/f.json" <<'PY'
import json,sys; d=json.load(open(sys.argv[1])); assert d["snapshot"]=="2026-12-11-gemini50" and d["original_2026_12_11"] is False, "relabelled run passed as original"
PY
echo "relabelled-run check ok"
# 6. a correctly hashed but incomplete snapshot (one output record and its grade removed) is rejected
mkdir "$T/inc" && cp "$SRC"/*.json "$SRC"/*.jsonl "$T/inc/"
python3 - "$T/inc" <<'PY'
import json,sys,hashlib
d=sys.argv[1]; lines=open(f"{d}/flash-nothink.jsonl",encoding="utf-8").read().splitlines(); gone=json.loads(lines[0])["phrase"]
open(f"{d}/flash-nothink.jsonl","w",encoding="utf-8").write("\n".join(lines[1:])+"\n")
g=json.load(open(f"{d}/grades.json",encoding="utf-8"))
for v in (g.values() if isinstance(g,dict) else g):
    if isinstance(v,dict) and v.get("phrase")==gone: v.pop("flash-nothink",None)
json.dump(g,open(f"{d}/grades.json","w",encoding="utf-8"),ensure_ascii=False)
m=json.load(open(f"{d}/graded-inputs.json"))
for n in ("flash-nothink.jsonl","grades.json"): m["files"][n]=hashlib.sha256(open(f"{d}/{n}","rb").read()).hexdigest()
json.dump(m,open(f"{d}/graded-inputs.json","w"))
PY
if out=$(EVAL_RESULTS="$T/inc" EVAL_OUT="$T/i.json" python3 "$D/build_page_data.py" 2>&1); then echo "FAIL: built from an incomplete snapshot"; exit 1; fi
[[ "$out" == *"no output record"* ]] || { echo "FAIL: unexpected error: $out"; exit 1; }
echo "incomplete-snapshot check ok"
node --test "$D/page/render.test.mjs" >/dev/null && echo "render check ok"
# 7. a successful retry whose grade was removed is rejected (it would inherit the failed attempt's 0)
mkdir "$T/rt" && cp "$SRC"/*.json "$SRC"/*.jsonl "$T/rt/"
python3 - "$T/rt" <<'PY'
import json,sys,hashlib
d=sys.argv[1]; g=json.load(open(f"{d}/grades-retry.json",encoding="utf-8")); g.pop(sorted(g)[0])
json.dump(g,open(f"{d}/grades-retry.json","w",encoding="utf-8"),ensure_ascii=False)
m=json.load(open(f"{d}/graded-inputs.json")); m["files"]["grades-retry.json"]=hashlib.sha256(open(f"{d}/grades-retry.json","rb").read()).hexdigest()
json.dump(m,open(f"{d}/graded-inputs.json","w"))
PY
if out=$(EVAL_RESULTS="$T/rt" EVAL_OUT="$T/r.json" python3 "$D/build_page_data.py" 2>&1); then echo "FAIL: built with a missing retry grade"; exit 1; fi
[[ "$out" == *"successful retry without a qwen-think grade"* ]] || { echo "FAIL: unexpected error: $out"; exit 1; }
echo "retry-grade check ok"
# 8. outputs are refused inside any Git worktree (this checkout and a sibling one) and allowed in a private dir
G="$T/repo" && git init -q "$G" && git -C "$G" commit -q --allow-empty -m init && git -C "$G" worktree add -q "$T/sibling" -b side
for bad in "$G/out/d.json" "$T/sibling/d.json" "$D/page/data.json"; do
  if out=$(EVAL_OUT="$bad" python3 "$D/build_page_data.py" 2>&1); then echo "FAIL: wrote into a checkout: $bad"; exit 1; fi
  [[ "$out" == *"inside a Git checkout"* ]] || { echo "FAIL: unexpected error: $out"; exit 1; }
  if python3 "$D/run_eval.py" flash nothink "$bad" >/dev/null 2>&1; then echo "FAIL: run_eval accepted $bad"; exit 1; fi
done
if EVAL_RESULTS="$T/sibling" python3 "$D/condense.py" >/dev/null 2>&1; then echo "FAIL: condense wrote into a checkout"; exit 1; fi
EVAL_OUT="$T/private/d.json" python3 "$D/build_page_data.py" >/dev/null 2>&1 && [ -f "$T/private/d.json" ] || { echo "FAIL: private dir rejected"; exit 1; }
# symlinked destinations that point into a checkout are refused
mkdir "$T/link" && ln -s "$G/x.md" "$T/link/condensed.md" && cp "$SRC"/*.jsonl "$T/link/"
if EVAL_RESULTS="$T/link" python3 "$D/condense.py" >/dev/null 2>&1 || [ -e "$G/x.md" ]; then echo "FAIL: condense followed a symlink into a checkout"; exit 1; fi
mkdir "$T/pg" && ln -s "$G/index.html" "$T/pg/index.html"
if EVAL_RESULTS="$SRC" EVAL_OUT= python3 - "$D" "$T/pg" <<'PY' >/dev/null 2>&1
import os,sys; sys.path.insert(0,sys.argv[1]); from private_path import require_outside_git; require_outside_git(os.path.join(sys.argv[2],"index.html"))
PY
then echo "FAIL: index.html symlink into a checkout accepted"; exit 1; fi
# inherited Git discovery limits must not hide the checkout
if GIT_CEILING_DIRECTORIES="$G" EVAL_OUT="$G/sub/d.json" python3 "$D/build_page_data.py" >/dev/null 2>&1; then echo "FAIL: GIT_CEILING_DIRECTORIES hid the checkout"; exit 1; fi
if GIT_DIR=/nonexistent EVAL_OUT="$G/sub/d.json" python3 "$D/build_page_data.py" >/dev/null 2>&1; then echo "FAIL: GIT_DIR override hid the checkout"; exit 1; fi
echo "output-location check ok"
# 9. a grades.json with two entries for one phrase is rejected
mkdir "$T/dup" && cp "$SRC"/*.json "$SRC"/*.jsonl "$T/dup/"
python3 - "$T/dup" <<'PY'
import json,sys,hashlib
d=sys.argv[1]; g=json.load(open(f"{d}/grades.json",encoding="utf-8")); k=sorted(g)[0]; g["P999"]=dict(g[k])
json.dump(g,open(f"{d}/grades.json","w",encoding="utf-8"),ensure_ascii=False)
m=json.load(open(f"{d}/graded-inputs.json")); m["files"]["grades.json"]=hashlib.sha256(open(f"{d}/grades.json","rb").read()).hexdigest()
json.dump(m,open(f"{d}/graded-inputs.json","w"))
PY
if out=$(EVAL_RESULTS="$T/dup" EVAL_OUT="$T/u.json" python3 "$D/build_page_data.py" 2>&1); then echo "FAIL: built with duplicate grades"; exit 1; fi
[[ "$out" == *"two entries"* ]] || { echo "FAIL: unexpected error: $out"; exit 1; }
echo "duplicate-grade check ok"
# 10. the runner rejects NaN/Infinity inside a model answer, and records no first token when no content arrived
python3 - "$D" <<'PY'
import sys,json,io,importlib.util,urllib.request
spec=importlib.util.spec_from_file_location("e",sys.argv[1]+"/run_eval.py"); e=importlib.util.module_from_spec(spec); spec.loader.exec_module(e)
import urllib.request as U
assert not any(isinstance(h, U.ProxyHandler) and h.proxies for h in e.OPENER.handlers), "opener uses a proxy"
def fake(chunks):
    class R(io.BytesIO):
        def __enter__(s): return s
        def __exit__(s,*a): pass
    lines=[("data: "+json.dumps({"choices":[{"delta":{"content":c}}]})+"\n").encode() for c in chunks]+[b"data: [DONE]\n"]
    e.OPENER.open=lambda *a,**k: R(b"".join(lines))
fake(['{"meaning": NaN}']); r=e.ask("http://x","m","k","p",False); assert r["json"] is None, r
fake(['{"meaning": 1e999}']); r=e.ask("http://x","m","k","p",False); assert r["json"] is None, r
fake([]); r=e.ask("http://x","m","k","p",False); assert r["ttft_s"] is None, r
print("runner check ok")
PY
# 11. the runner ignores HTTP(S)_PROXY: a request to a local endpoint never reaches the proxy
python3 - "$D" <<'PY'
import sys,os,json,threading,importlib.util,http.server
hits={"proxy":0,"model":0}
def srv(kind):
    class H(http.server.BaseHTTPRequestHandler):
        def do_POST(s):
            hits[kind]+=1; n=int(s.headers.get("Content-Length",0)); s.rfile.read(n)
            s.send_response(200); s.end_headers(); s.wfile.write(b'data: [DONE]\n')
        def log_message(s,*a): pass
    h=http.server.HTTPServer(("127.0.0.1",0),H); threading.Thread(target=h.serve_forever,daemon=True).start(); return h
p,m=srv("proxy"),srv("model")
os.environ["http_proxy"]=os.environ["HTTP_PROXY"]=f"http://127.0.0.1:{p.server_port}"; os.environ.pop("no_proxy",None); os.environ.pop("NO_PROXY",None)
spec=importlib.util.spec_from_file_location("e",sys.argv[1]+"/run_eval.py"); e=importlib.util.module_from_spec(spec); spec.loader.exec_module(e)
e.ask(f"http://127.0.0.1:{m.server_port}","m","secret","phrase",False)
assert hits=={"proxy":0,"model":1}, hits
print("no-proxy check ok")
PY
# 12. a failed build keeps the previous page; inputs replaced after verification are not parsed
mkdir "$T/keep" && echo '{"old":true}' > "$T/keep/data.json"
mkdir "$T/inf" && cp "$SRC"/*.json "$SRC"/*.jsonl "$T/inf/"
python3 - "$T/inf" <<'PY'
import json,sys,hashlib
d=sys.argv[1]; L=open(f"{d}/flash-nothink.jsonl",encoding="utf-8").read().splitlines(); r=json.loads(L[0]); r["total_s"]=float("inf")
L[0]=json.dumps(r,ensure_ascii=False); open(f"{d}/flash-nothink.jsonl","w",encoding="utf-8").write("\n".join(L)+"\n")
m=json.load(open(f"{d}/graded-inputs.json")); m["files"]["flash-nothink.jsonl"]=hashlib.sha256(open(f"{d}/flash-nothink.jsonl","rb").read()).hexdigest(); json.dump(m,open(f"{d}/graded-inputs.json","w"))
PY
if EVAL_RESULTS="$T/inf" EVAL_OUT="$T/keep/data.json" python3 "$D/build_page_data.py" >/dev/null 2>&1; then echo "FAIL: built with an infinite number"; exit 1; fi
grep -q '"old":true' "$T/keep/data.json" || { echo "FAIL: failed build destroyed the previous page"; exit 1; }
echo "atomic-page check ok"
python3 - "$D" "$SRC" "$T/swap" <<'PY'
import sys,os,shutil,builtins,json
D,SRC,W=sys.argv[1:]; shutil.copytree(SRC,W,ignore=shutil.ignore_patterns("page"))
real=builtins.open; done=[False]
def spy(f,mode="r",*a,**k):
    fh=real(f,mode,*a,**k)
    if str(f).endswith("grades.json") and "b" in mode and not done[0]:
        data=fh.read(); fh.close(); done[0]=True
        g=json.loads(data); [v.update({"flash-nothink":{"score":0,"note":"swapped"}}) for v in g.values()]
        with real(f,"w",encoding="utf-8") as o: json.dump(g,o,ensure_ascii=False)   # replaced right after the verified read
        import io; return io.BytesIO(data)
    return fh
builtins.open=spy
os.environ.update(EVAL_RESULTS=W, EVAL_OUT=W+"/../swap-out/d.json"); sys.argv=["b"]
exec(compile(real(D+"/build_page_data.py").read(), D+"/build_page_data.py", "exec"), {"__file__": D+"/build_page_data.py", "__name__":"__main__"})
builtins.open=real
d=json.load(real(os.environ["EVAL_OUT"]))
assert done[0] and all(p["runs"]["flash-nothink"]["note"]!="swapped" for p in d["phrases"]), "parsed a file replaced after verification"
print("single-read check ok")
PY
