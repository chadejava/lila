#!/usr/bin/env python3
"""chessmen: TASK #022 phase 1 A. Checks on dev which AI Player strength Quick Pairing gives a member now.
For each seed user: reads the hidden rating of the speed, starts a Quick Pairing search (AI allowed), waits for the
AI Player, reads the game's strength (aiLevel), compares it with the old bands (900/1300/1700/2100) and the bands
lila should be running (--bands), then aborts the game (aborted games count nowhere).
Usage (on the dev server; passwords stay there; needs requests and websocket-client):
  cd ~/lila-fork && cp lila/chessmen/tests/ai_bands_check.py . && \\
  lila-db-seed/venv/bin/python ai_bands_check.py https://dev.chess.men seed-passwords.txt boris luis \\
    --bands 1700,2100,2400,2700 --tc 2+1
"""
import argparse
import json
import random
import string
import subprocess
import threading
import time

import requests
import websocket

ap = argparse.ArgumentParser()
ap.add_argument("base")
ap.add_argument("pwfile")
ap.add_argument("users", nargs="+")
ap.add_argument("--bands", default="1700,2100,2400,2700")
ap.add_argument("--tc", default="2+1")
args = ap.parse_args()
BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
UA = "Mozilla/5.0 chessmen-ai-bands-check"
PROFILES = ["beginner", "casual", "intermediate", "advanced", "expert"]
OLD = [900, 1300, 1700, 2100]
NEW = [int(x) for x in args.bands.split(",")]
mins, inc = (int(x) for x in args.tc.split("+"))
est = mins * 60 + 40 * inc
SPEED = "ultraBullet" if est < 30 else "bullet" if est < 180 else "blitz" if est < 480 else "rapid" if est < 1500 else "classical"
password = dict(line.strip().split("=", 1) for line in open(args.pwfile) if "=" in line and not line.startswith("#"))["USER_PASSWORD"]


def profile(rating, bands):
    return PROFILES[sum(1 for b in bands if rating >= b)]


def mongo(js):
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    lines = out.strip().splitlines()
    return json.loads(lines[-1]) if lines else None


def sri():
    return "".join(random.choice(string.ascii_letters + string.digits) for _ in range(12))


class Sock:
    def __init__(self, path, sess):
        hdr = [f"User-Agent: {UA}", f"Origin: {BASE}",
               "Cookie: " + "; ".join(f"{k}={v}" for k, v in sess.cookies.get_dict().items())]
        self.ws = websocket.create_connection(WS + path, header=hdr, timeout=20)
        self.ws.settimeout(1)
        self.msgs, self.alive = [], True
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        last = 0
        while self.alive:
            try:
                if time.time() - last > 2:
                    self.ws.send("null")
                    last = time.time()
                m = self.ws.recv()
                if not m or m == "0":
                    continue
                d = json.loads(m)
                for x in (d["d"] if isinstance(d, dict) and d.get("t") == "b" else [d]):
                    if isinstance(x, dict) and "t" in x:
                        self.msgs.append((x["t"], x.get("d")))
            except websocket.WebSocketTimeoutException:
                continue
            except Exception:
                break

    def send(self, t, d=None):
        self.ws.send(json.dumps({"t": t, "d": d} if d is not None else {"t": t}))

    def wait(self, t, seconds):
        end = time.time() + seconds
        while time.time() < end:
            for tt, d in list(self.msgs):
                if tt == t:
                    return d
            time.sleep(0.2)
        return None

    def close(self):
        self.alive = False
        try:
            self.ws.close()
        except Exception:
            pass


def login(user):
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    assert r.ok, f"login {user}: {r.status_code}"
    return s


rows, failed = [], 0
for user in args.users:
    uid = user.lower()
    perf = mongo("print(JSON.stringify(db.user_perf.findOne({_id:%s},{%s:1})))" % (json.dumps(uid), json.dumps(SPEED))) or {}
    rating = round(((perf.get(SPEED) or {}).get("gl") or {}).get("r", 1500))
    sess = login(uid)
    lob = Sock(f"/lobby/socket/v5?sri={sri()}", sess)
    time.sleep(1)
    lob.send("poolIn", {"id": args.tc, "ai": True})
    red = lob.wait("redirect", 120)
    lob.close()
    if not red:
        print(f"{uid}: no game within 120 s")
        failed += 1
        continue
    fid = (red.get("id") or red.get("url", "").strip("/")).split("/")[-1][:12]
    g = mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{p0:1,p1:1,so:1})))" % json.dumps(fid[:8])) or {}
    ai = (g.get("p0") or {}).get("ai") or (g.get("p1") or {}).get("ai")
    hum = g.get("p1") if (g.get("p0") or {}).get("ai") else g.get("p0")
    actual = PROFILES[ai % 10 - 1] if ai else "no AI (paired with a person)"
    seen = (hum or {}).get("e", rating)
    rnd = Sock(f"/play/{fid}/v6?sri={sri()}", sess)
    time.sleep(1.5)
    rnd.send("abort")
    time.sleep(1.5)
    rnd.close()
    status = (mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{s:1})))" % json.dumps(fid[:8])) or {}).get("s")
    ok = actual == profile(seen, NEW)
    failed += 0 if ok else 1
    rows.append((uid, SPEED, seen, profile(seen, OLD), profile(seen, NEW), actual, fid[:8], status, ok))
    print(f"{uid}: {SPEED} rating {seen}  old bands {profile(seen, OLD)}  new bands {profile(seen, NEW)}  "
          f"game {fid[:8]} got {actual}  (status {status}, 25 = aborted)  {'OK' if ok else 'MISMATCH'}", flush=True)

print(f"\n{sum(1 for r in rows if r[-1])} OK, {failed} not OK")
raise SystemExit(1 if failed else 0)
