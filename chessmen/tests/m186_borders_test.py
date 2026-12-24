#!/usr/bin/env python3
"""chessmen: M-186, the AI level borders as live settings from the chess.men site, on dev: a member's Quick Pairing AI
game gets the level (aiLevel, the profile the borders choose) the live borders give. One run = one case: the user's
hidden blitz rating is set for the test, a 5+3 AI game starts, its aiLevel is read, the game is aborted (aborted games
never count), and the rating and playban are restored; the game is marked testGame.

Usage (on the dev server; needs requests and websocket-client):
  cd ~/lila-fork && cp lila/chessmen/tests/m186_borders_test.py . && \\
  lila-db-seed/venv/bin/python m186_borders_test.py https://dev.chess.men seed-passwords.txt luis --rating 2016 --want expert
"""
import argparse
import json
import random
import string
import subprocess
import sys
import threading
import time

import requests
import websocket

ap = argparse.ArgumentParser()
ap.add_argument("base")
ap.add_argument("pwfile")
ap.add_argument("user")
ap.add_argument("--rating", type=int, default=2016)
ap.add_argument("--want", default="expert")
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
UA = "Mozilla/5.0 chessmen-m186-test"
PROFILES = ["beginner", "casual", "intermediate", "advanced", "expert", "master"]
password = dict(
    line.strip().split("=", 1) for line in open(args.pwfile) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(f"  [{'OK' if ok else 'FAIL'}] {name}" + (f": {detail}" if detail != "" else ""), flush=True)


def mongo(js):
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    lines = out.strip().splitlines()
    return json.loads(lines[-1]) if lines else None


def ejson(js):
    """a value as extended JSON (keeps dates and number types for an exact restore)"""
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", f"print(EJSON.stringify({js}))"],
                         capture_output=True, text=True).stdout.strip().splitlines()
    return out[-1] if out else "null"


def new_sri():
    return "".join(random.choice(string.ascii_letters + string.digits) for _ in range(12))


class Sock:
    def __init__(self, path, sess):
        hdr = [f"User-Agent: {UA}", f"Origin: {BASE}",
               "Cookie: " + "; ".join(f"{k}={v}" for k, v in sess.cookies.get_dict().items())]
        self.ws = websocket.create_connection(WS + path, header=hdr, timeout=20)
        self.ws.settimeout(1)
        self.msgs, self.lock, self.alive = [], threading.Lock(), True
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
                items = d["d"] if isinstance(d, dict) and d.get("t") == "b" else [d]
                with self.lock:
                    for x in items:
                        if isinstance(x, dict) and "t" in x:
                            self.msgs.append((time.time(), x["t"], x.get("d")))
            except websocket.WebSocketTimeoutException:
                continue
            except Exception:
                break

    def send(self, t, d=None):
        self.ws.send(json.dumps({"t": t, "d": d} if d is not None else {"t": t}))

    def close(self):
        self.alive = False
        try:
            self.ws.close()
        except Exception:
            pass

    def wait(self, t, seconds, pred=lambda d: True, since=0.0):
        end = time.time() + seconds
        while time.time() < end:
            with self.lock:
                r = [(ts, d) for ts, tt, d in self.msgs if tt == t and ts >= since and pred(d)]
            if r:
                return r[0]
            time.sleep(0.1)
        return None


def login(uid):
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": uid, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    assert r.ok, f"login: {r.status_code}"
    return s


def game_doc(gid):
    return mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{s:1,is:1,p0:1,p1:1,t:1})))" % json.dumps(gid))


def persona(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_persona.findOne({_id:%s})))" % json.dumps(gid))


def set_rating(uid, perf, r):
    mongo("db.user_perf.updateOne({_id:%s},{$set:{'%s.gl.r':%d,'%s.gl.d':150,'%s.gl.v':0.06,'%s.nb':10}},{upsert:true}); print(1)"
          % (json.dumps(uid), perf, r, perf, perf, perf))
    mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(uid))


def pool_game(sess, tc):
    sri = new_sri()
    lob = Sock(f"/lobby/socket/v5?sri={sri}", sess)
    time.sleep(1)
    lob.send("poolIn", {"id": tc, "ai": True})
    red = lob.wait("redirect", 150)
    lob.close()
    if not red:
        return None
    d = red[1] or {}
    fid = ((d.get("id") or d.get("url", "").strip("/")).split("/")[-1])[:12]
    g = game_doc(fid[:8]) or {}
    return fid if any((g.get(k) or {}).get("ai") for k in ("p0", "p1")) else None


def abort(sess, fid):
    s = Sock(f"/play/{fid}/v6?sri={new_sri()}", sess)
    time.sleep(1.5)
    s.send("abort")
    time.sleep(1.5)
    s.close()


uid = args.user.lower()
backup = {"perf": ejson("db.user_perf.findOne({_id:%s})" % json.dumps(uid)),
          "playban": ejson("db.playban.findOne({_id:%s})" % json.dumps(uid))}
games = []
try:
    sess = login(uid)
    got = None
    for _ in range(4):
        set_rating(uid, "blitz", args.rating)
        fid = pool_game(sess, "5+3")
        if not fid:
            continue
        games.append(fid[:8])
        g = game_doc(fid[:8]) or {}
        ai = (g.get("p0") or {}).get("ai") or (g.get("p1") or {}).get("ai")
        p = persona(fid[:8]) or {}
        abort(sess, fid)
        if p.get("character"):
            continue
        got = PROFILES[ai % 10 - 1] if ai else None
        break
    check(f"blitz {args.rating}: the game's level is {got}", got == args.want, {"want": args.want})
finally:
    def restore(coll, key, doc):
        if doc == "null":
            mongo("db.%s.deleteOne({_id:%s}); print(1)" % (coll, json.dumps(key)))
        else:
            mongo("db.%s.replaceOne({_id:%s}, EJSON.parse(%s), {upsert:true}); print(1)" % (coll, json.dumps(key), json.dumps(doc)))
    restore("user_perf", uid, backup["perf"])
    restore("playban", uid, backup["playban"])
    for g in games:
        mongo("db.chessmen_internal_rating.updateOne({_id:%s},{$set:{testGame:true}}); print(1)" % json.dumps(g))
    check("restored: the user's rating", ejson("db.user_perf.findOne({_id:%s})" % json.dumps(uid)) == backup["perf"])
fails = [r for r in results if not r[1]]
print(f"{len(results) - len(fails)} checks passed, {len(fails)} failed")
sys.exit(1 if fails else 0)
