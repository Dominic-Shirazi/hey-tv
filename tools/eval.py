"""Replays tools/eval_cases.json against a Player's /parse (understanding only: nothing plays).

    python tools/eval.py http://192.168.0.41:8765 <token>

Add every real failure as a case (with "why") before fixing it, then re-run after each change.
"""
import json, sys, time, urllib.request, pathlib

base, token = sys.argv[1].rstrip("/"), sys.argv[2]
cases = json.loads((pathlib.Path(__file__).parent / "eval_cases.json").read_text(encoding="utf-8"))
fails = 0
for c in cases:
    req = urllib.request.Request(base + "/parse", data=json.dumps({"text": c["text"]}).encode(),
                                 headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
    t0 = time.time()
    got = json.loads(urllib.request.urlopen(req, timeout=60).read())
    ms = int((time.time() - t0) * 1000)
    bad = []
    for k, want in c["expect"].items():
        have = got.get(k)
        if isinstance(want, str) and isinstance(have, str):
            ok = want.lower() == have.lower()
        else:
            ok = want == have
        if not ok:
            bad.append(f"{k}={have!r} (want {want!r})")
    fails += bool(bad)
    print(("FAIL " if bad else "ok   ") + f"{ms:5d}ms  {c['text']!r}" + ("  -> " + "; ".join(bad) if bad else ""))
print(f"\n{len(cases) - fails}/{len(cases)} passed")
sys.exit(1 if fails else 0)
