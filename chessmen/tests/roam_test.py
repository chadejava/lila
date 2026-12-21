#!/usr/bin/env python3
"""chessmen: CM-P047 roaming characters, live check on dev (lila-fork/docs/reports/CM-P047_REPORT.md).

A seed user's blitz hidden rating is set for the test only (default 990, next to the isnusun character's ~980;
e4cool's 1420 is out of range). Quick Pairing AI games (5+3, the lobby pool with the AI fallback) are started; a
game without a character is aborted at once (aborted games are not "finished", so they are not in the share window);
the first character game is played to 12 plies and resigned, then checked:

  persona: character = the expected id, roam = true, difficulty character-<id>-blitz, origin new-game, no book;
  aiLevel band from the character's rating; the server log names it (character=<id> roam=1);
  anonymity: the PGN export, the round page and its JSON (as the player) never contain the character id or the word
  "character"; internal rating: both sides counted, the AI side keyed character-<id>-blitz.

Afterwards everything the test changed is restored: the user's user_perf document, the character's AI rating
document for blitz, the user's playban; the game's internal-rating record is marked testGame: true.

Usage (on the dev server; the password stays there; needs requests, websocket-client, python-chess):
  cd ~/lila-fork && cp lila/chessmen/tests/roam_test.py . && \\
  lila-db-seed/venv/bin/python roam_test.py https://dev.chess.men seed-passwords.txt boris
Options: --rating 990, --expect isnusun, --tries 16, --expect-none (the share rule: no character in any try).
"""
import argparse
import json
import random
import re
import string
import subprocess
import sys
import threading
import time

import chess
import requests
import websocket

ap = argparse.ArgumentParser()
ap.add_argument("base")
ap.add_argument("pwfile")
ap.add_argument("user")
ap.add_argument("--rating", type=int, default=990)
ap.add_argument("--expect", default="isnusun")
ap.add_argument("--tries", type=int, default=16)
# the share rule: a user whose last 9 AI games already hold 2+ character games must get none (all tries aborted)
ap.add_argument("--expect-none", action="store_true")
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
UID = args.user.lower()
UA = "Mozilla/5.0 chessmen-roam-test"
LOG = "/home/isnusun/lila-fork/logs/lila.out"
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


def login():
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": UID, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    assert r.ok, f"login: {r.status_code}"
    return s


def game_doc(gid):
    return mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{s:1,is:1,p0:1,p1:1,t:1})))" % json.dumps(gid))


def persona(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_persona.findOne({_id:%s})))" % json.dumps(gid))


def pool_game(sess):
    sri = new_sri()
    lob = Sock(f"/lobby/socket/v5?sri={sri}", sess)
    time.sleep(1)
    lob.send("poolIn", {"id": "5+3", "ai": True})
    red = lob.wait("redirect", 150)
    lob.close()
    if not red:
        return None
    d = red[1] or {}
    fid = ((d.get("id") or d.get("url", "").strip("/")).split("/")[-1])[:12]
    g = game_doc(fid[:8]) or {}
    return fid if any((g.get(k) or {}).get("ai") for k in ("p0", "p1")) else None


def legal_move(board):
    moves = sorted(board.legal_moves, key=lambda m: m.uci())
    quiet = [m for m in moves if not board.is_capture(m) and not board.gives_check(m)]
    return random.choice(quiet or moves).uci()


def play(sess, fid, plies):
    g = game_doc(fid[:8])
    white = g["is"][:4] == fid[8:]
    sock = Sock(f"/play/{fid}/v6?sri={new_sri()}", sess)
    time.sleep(1.5)
    board = chess.Board()
    while board.ply() < plies and not board.is_game_over():
        target = board.ply() + 1
        if board.turn == white:
            mv = legal_move(board)
            t0 = time.time()
            sock.send("move", {"u": mv})
            if not sock.wait("move", 15, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                return sock, f"own move not confirmed at ply {target - 1}"
            board.push_uci(mv)
        else:
            r = sock.wait("move", 150, lambda d, p=target: d.get("ply") == p)
            if not r:
                return sock, f"no AI move at ply {target - 1}"
            board.push_uci(r[1]["uci"])
    return sock, ""


def leaks(text):
    low = text.lower()
    return [w for w in (args.expect.lower(), "character", "e4cool", "isnusun") if w in low]


# ---------------------------------------------------------------- backup and test rating
backup = {
    "perf": ejson("db.user_perf.findOne({_id:%s})" % json.dumps(UID)),
    "ai": ejson("db.chessmen_ai_rating.findOne({_id:%s})" % json.dumps(f"character-{args.expect}-blitz:blitz")),
    "playban": ejson("db.playban.findOne({_id:%s})" % json.dumps(UID)),
}
with open("roam-test-backup.json", "w") as f:
    json.dump(backup, f)
print(f"backup kept in roam-test-backup.json; blitz rating set to {args.rating} for the test", flush=True)
mongo("db.user_perf.updateOne({_id:%s},{$set:{'blitz.gl.r':%d,'blitz.gl.d':150,'blitz.gl.v':0.06,'blitz.nb':10}},"
      "{upsert:true}); print(1)" % (json.dumps(UID), args.rating))
mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(UID))

found, attempts, aborted = None, 0, []
try:
    sess = login()
    for n in range(args.tries):
        attempts += 1
        fid = pool_game(sess)
        if not fid:  # seen right after an abort: the next search did not end with an AI game
            print(f"  try {n + 1}: no AI game", flush=True)
            continue
        p = persona(fid[:8]) or {}
        print(f"  try {n + 1}: {fid[:8]} difficulty={p.get('difficulty')} roam={p.get('roam')}", flush=True)
        if p.get("character"):
            found = (fid, p)
            break
        sock = Sock(f"/play/{fid}/v6?sri={new_sri()}", sess)
        time.sleep(1.5)
        sock.send("abort")
        time.sleep(1.5)
        sock.close()
        aborted.append(fid[:8])
        mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(UID))
    if args.expect_none:
        check(f"share used up: no character in {len(aborted)} Quick Pairing AI games ({attempts} tries)",
              not found and len(aborted) > 0, f"{len(aborted)} normal games")
        if found:  # end it like a normal game would not count: abort if still possible
            s2 = Sock(f"/play/{found[0]}/v6?sri={new_sri()}", sess)
            time.sleep(1.5)
            s2.send("abort")
            time.sleep(1.5)
            s2.close()
        found = None
    else:
        check(f"a character game within {args.tries} Quick Pairing AI games", found, f"after {attempts}")
    check("the normal games were aborted (not in the share window)",
          all((game_doc(g) or {}).get("s") == 25 for g in aborted), aborted)
    if found:
        fid, p = found
        gid = fid[:8]
        check("persona: the expected character, roam, its blitz profile, new game, no book",
              (p.get("character"), p.get("roam"), p.get("difficulty"), p.get("origin"), p.get("book")) ==
              (args.expect, True, f"character-{args.expect}-blitz", "new-game", None),
              {k: p.get(k) for k in ("character", "roam", "difficulty", "origin", "book", "ladder", "master", "relief")})
        g = game_doc(gid)
        level = ((g.get("p0") or {}).get("ai") or (g.get("p1") or {}).get("ai"))
        check("aiLevel band from the character's rating (casual for 900-1299)", level and level % 10 == 2, level)
        with open(LOG, encoding="utf-8", errors="replace") as f:
            log = re.sub(r"\x1b\[[0-9;]*m", "", f.read())
        check("server log names the character (internal)", any(gid in l and f"character={args.expect} roam=1" in l
                                                              for l in log.splitlines()))
        sock, err = play(sess, fid, 12)
        check("played to 12 plies (or the game ended sooner)", not err, err)
        page = sess.get(f"{BASE}/{fid}").text
        js = sess.get(f"{BASE}/{fid}", headers={"Accept": "application/vnd.lichess.v5+json"}).text
        check("round page (as the player): no character name", not leaks(page), leaks(page))
        check("round JSON (as the player): no character name", not leaks(js), leaks(js))
        sock.send("resign")
        time.sleep(3)
        sock.close()
        pgn = requests.get(f"{BASE}/game/export/{gid}", headers={"User-Agent": UA}).text
        api = requests.get(f"{BASE}/api/games/user/{UID}?max=1&pgnInJson=true", headers={"User-Agent": UA,
                           "Accept": "application/x-ndjson"}).text
        check("PGN export: no character name", "[Event" in pgn and not leaks(pgn), leaks(pgn))
        check("games API of the user: no character name", not leaks(api), leaks(api))
        time.sleep(3)
        ir = mongo("print(JSON.stringify(db.chessmen_internal_rating.findOne({_id:%s})))" % json.dumps(gid)) or {}
        sides = [ir.get("white") or {}, ir.get("black") or {}]
        ai = next((s for s in sides if s.get("kind") == "ai"), {})
        check("internal rating: counted, member and character both rated",
              ir.get("counted") and any(s.get("kind") == "member" for s in sides) and ai.get("updated") is True,
              {"key": ai.get("key"), "before": ai.get("before"), "after": ai.get("after")})
        check("the AI side keeps the character's key", ai.get("key") == f"character-{args.expect}-blitz", ai.get("key"))
        mongo("db.chessmen_internal_rating.updateOne({_id:%s},{$set:{testGame:true}}); print(1)" % json.dumps(gid))
        print(f"  character game: {gid} (marked testGame)", flush=True)
finally:
    # ---------------------------------------------------------------- restore
    def restore(coll, key, doc):
        if doc == "null":
            mongo("db.%s.deleteOne({_id:%s}); print(1)" % (coll, json.dumps(key)))
        else:
            mongo("db.%s.replaceOne({_id:%s}, EJSON.parse(%s), {upsert:true}); print(1)" % (coll, json.dumps(key), json.dumps(doc)))
    restore("user_perf", UID, backup["perf"])
    restore("chessmen_ai_rating", f"character-{args.expect}-blitz:blitz", backup["ai"])
    restore("playban", UID, backup["playban"])
    same = (ejson("db.user_perf.findOne({_id:%s})" % json.dumps(UID)) == backup["perf"] and
            ejson("db.chessmen_ai_rating.findOne({_id:%s})" % json.dumps(f"character-{args.expect}-blitz:blitz")) == backup["ai"])
    check("restored: the user's ratings and the character's blitz rating", same)
    print("note: restart lila to reload the character's rating in memory (or it is refreshed by its next game)")

fails = [r for r in results if not r[1]]
print(f"\n{len(results) - len(fails)} checks passed, {len(fails)} failed")
sys.exit(1 if fails else 0)
