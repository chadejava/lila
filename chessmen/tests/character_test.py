#!/usr/bin/env python3
"""chessmen: AI character regression test (CM-P028, character e4cool).

Plays a real game on dev through /ai?character=e4cool and the round websocket, to the end, and checks:
  C1  the page: a tester sees the character form; a member who is not a tester gets the normal /ai page.
  C2  a non-tester's POST /ai/character starts no game.
  C3  a tester's bullet game (1+0, the tester plays random legal moves until the game ends): persona character e4cool,
      profile character-e4cool-bullet; every AI decision logged with that profile, a style block and the book flag;
      the first AI moves come from the e4cool book; the game ends (mate, resign, time or draw).
  C4  rating: the game's internal-rating record, and the AI rating character-e4cool-bullet:bullet.
  C5  (--resign, CM-P031b) a blitz game (3+2) where the tester plays Stockfish's moves: the AI resigns by its rule
      (-650 cp or worse for 2 of its moves in a row; blitz has no clock exception); every decision logs
      decision.resign; the resigning one says decision resign with the move number; the game ends Resign.
The tester must be in chessmen.ai-fallback.character.e4cool.testers on dev (the run adds nobody by itself). Afterwards,
undo the game's rating effects (memory rule for CM test games): restore the tester's user_perf, delete
chessmen_ai_rating character-e4cool-bullet:bullet, mark the chessmen_internal_rating record testGame: true.
Use --end <gameId> to abort or resign an earlier unfinished test game of the tester.

Usage (on the dev server):
  cd ~/lila-fork && cp lila/chessmen/tests/character_test.py . && \
    lila-db-seed/venv/bin/python character_test.py https://dev.chess.men seed-passwords.txt boris luis
"""
import argparse
import datetime
import json
import os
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
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

ap = argparse.ArgumentParser()
ap.add_argument("base")
ap.add_argument("passwords")
ap.add_argument("tester")
ap.add_argument("other")
ap.add_argument("--character", default="e4cool", help="CM-P040b: the character to play (any configured one)")
ap.add_argument("--resign", action="store_true", help="CM-P031b: only the resign scenario (C5): the tester plays Stockfish")
ap.add_argument("--end", default="", help="only abort or resign this earlier test game of the tester, then stop")
args = ap.parse_args()
CHAR = args.character

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
D = os.path.expanduser("~/lila-fork")
UA = "Mozilla/5.0 chessmen-character-test"
AI_WAIT = 60
password = dict(
    line.strip().split("=", 1) for line in open(args.passwords) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
results, records, dropped = [], [], []

def check(rec, name, ok, detail=""):
    ok = bool(ok)
    results.append((rec["label"], name, ok, str(detail)))
    rec["checks"].append({"check": name, "ok": ok, "detail": str(detail)})
    print(("  PASS " if ok else "  FAIL ") + name + (f"  ({detail})" if detail else ""), flush=True)


def new_rec(label, **kw):
    rec = {"label": label, "checks": [], "started": datetime.datetime.now(datetime.timezone.utc).strftime("%H:%M:%S")}
    rec.update(kw)
    records.append(rec)
    print(f"\n== {label} " + " ".join(f"{k}={v}" for k, v in kw.items()), flush=True)
    return rec


def mongo(js):
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    lines = out.strip().splitlines()
    return json.loads(lines[-1]) if lines else None


def game_doc(gid):
    return mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{s:1,w:1,t:1,ra:1,is:1,us:1,so:1,p0:1,p1:1,if:1})))" % json.dumps(gid))


def persona(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_persona.findOne({_id:%s})))" % json.dumps(gid))


def personas_from(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_persona.find({from:%s}).toArray()))" % json.dumps(gid)) or []


def move_docs(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_move.find({_id:{$gte:%s,$lt:%s}},{ply:1,persona:1,'ci.algorithmVersion':1,"
                 "'move.uci':1}).sort({_id:1}).toArray()))" % (json.dumps(gid + ":"), json.dumps(gid + ";"))) or []


def ci_game(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_game.findOne({_id:%s},{origin:1,originalGame:1,startPly:1,persona:1,"
                 "contextRecoveries:1,'ci.algorithmVersion':1})))" % json.dumps(gid))


def log_text():
    with open(f"{D}/logs/lila.out", encoding="utf-8", errors="replace") as f:
        return re.sub(r"\x1b\[[0-9;]*m", "", f.read())


def log_lines(*needles):
    return [l.strip() for l in log_text().splitlines() if all(n in l for n in needles)]


def new_sri():
    return "".join(random.choice(string.ascii_letters + string.digits) for _ in range(12))


RETRY = Retry(total=8, connect=8, read=0, status=0, other=0, backoff_factor=1.0, allowed_methods=None)


def session():
    s = requests.Session()
    s.mount("https://", HTTPAdapter(max_retries=RETRY))
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    return s


def guest():
    s = session()
    s.get(f"{BASE}/")
    return s


def login(user):
    s = session()
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    assert r.ok, f"login {user}: {r.status_code}"
    return s


def ws_connect(url, hdr, tries=8):
    for n in range(tries):
        try:
            return websocket.create_connection(url, header=hdr, timeout=20)
        except (TimeoutError, OSError, websocket.WebSocketException):
            if n == tries - 1:
                raise
            time.sleep(2 + 2 * n)


class Sock:
    """A lobby or round websocket: keeps itself alive and records every message with its arrival time."""

    def __init__(self, path, sess):
        hdr = [f"User-Agent: {UA}", f"Origin: {BASE}",
               "Cookie: " + "; ".join(f"{k}={v}" for k, v in sess.cookies.get_dict().items())]
        self.path = path
        self.ws = ws_connect(WS + path, hdr)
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
                now = time.time()
                with self.lock:
                    for x in items:
                        if isinstance(x, dict) and "t" in x:
                            self.msgs.append((now, x["t"], x.get("d")))
            except websocket.WebSocketTimeoutException:
                continue
            except Exception as e:
                if self.alive:
                    dropped.append(f"{self.path}: {type(e).__name__}")
                break

    def send(self, t, d=None):
        self.ws.send(json.dumps({"t": t, "d": d} if d is not None else {"t": t}))

    def close(self):
        self.alive = False
        try:
            self.ws.close()
        except Exception:
            pass

    def find(self, t, pred=lambda d: True, since=0.0):
        with self.lock:
            return [(ts, d) for ts, tt, d in self.msgs if tt == t and ts >= since and pred(d)]

    def wait(self, t, seconds, pred=lambda d: True, since=0.0):
        end = time.time() + seconds
        while time.time() < end:
            r = self.find(t, pred, since)
            if r:
                return r[0]
            time.sleep(0.1)
        return None


def redirect_fid(d):
    fid = (d or {}).get("id") or (d or {}).get("url", "").strip("/")
    return fid.split("/")[-1][:12]


def take_cookie(sess, d):
    c = (d or {}).get("cookie")
    if isinstance(c, dict) and c.get("name"):
        sess.cookies.set(c["name"], c["value"])


def legal_move(board):
    moves = sorted(board.legal_moves, key=lambda m: m.uci())
    quiet = [m for m in moves if not board.is_capture(m) and not board.gives_check(m)]
    return random.choice(quiet or moves).uci()


def export_ucis(gid):
    r = requests.get(f"{BASE}/game/export/{gid}?clocks=false&evals=false&opening=false", headers={"User-Agent": UA})
    if not r.ok:
        return None
    import io
    import chess.pgn
    g = chess.pgn.read_game(io.StringIO(r.text))
    return [m.uci() for m in g.mainline_moves()] if g else None


class AiGame:
    """A guest's or member's game against the AI Player, with its own socket."""

    def __init__(self, sess, fid):
        self.sess, self.fid, self.gid = sess, fid, fid[:8]
        g = game_doc(self.gid)
        self.white = g["is"][:4] == fid[8:]
        self.board = chess.Board()
        self.sock = None
        self.connect()

    def connect(self):
        if self.sock:
            self.sock.close()
        self.sock = Sock(f"/play/{self.fid}/v6?sri={new_sri()}", self.sess)
        time.sleep(1.5)

    def sync(self, known=None):
        """the current position. A game still being played can't be exported (404), so the round page's JSON
        (its last step) is used then; a continuation's copied moves are in it too."""
        ucis = export_ucis(self.gid)
        if ucis is not None:
            fen = (game_doc(self.gid) or {}).get("if")
            self.board = chess.Board(fen) if fen else chess.Board()
            for u in ucis:
                self.board.push_uci(u)
            return
        r = self.sess.get(f"{BASE}/{self.fid}", headers={"Accept": "application/vnd.lichess.v5+json", "User-Agent": UA})
        steps = r.json().get("steps") if r.ok and "json" in r.headers.get("Content-Type", "") else None
        if steps:
            self.board = chess.Board(steps[-1]["fen"])
        else:  # the moves the test itself played
            self.board = chess.Board()
            for u in known or []:
                self.board.push_uci(u)
        print(f"  (sync {self.gid}: ply {self.board.ply()} from {'round json' if steps else 'known moves'})", flush=True)

    def play_until(self, plies, ai_wait=AI_WAIT):
        """human moves when it is its turn; waits for the AI's replies; returns '' or an error"""
        while self.board.ply() < plies:
            if self.board.is_game_over():
                return "game over"
            target = self.board.ply() + 1
            if self.board.turn == self.white:
                mv = legal_move(self.board)
                t0 = time.time()
                self.sock.send("move", {"u": mv})
                if not self.sock.wait("move", 15, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                    return f"own move {mv} at ply {target - 1} not confirmed"
                self.board.push_uci(mv)
            else:
                r = self.sock.wait("move", ai_wait, lambda d, p=target: d.get("ply") == p)
                if not r:
                    return f"no AI move at ply {target - 1} within {ai_wait} s"
                self.board.push_uci(r[1]["uci"])
        return ""

    def resign(self):
        self.sock.send("resign")
        time.sleep(1.5)





ENGINE = None


def strong_move(board):
    global ENGINE
    import chess.engine
    if ENGINE is None:
        ENGINE = chess.engine.SimpleEngine.popen_uci("/usr/games/stockfish")
    return ENGINE.play(board, chess.engine.Limit(time=0.15)).move.uci()


def finish(g, max_plies=400, strong=False):
    """the tester plays random legal moves (or Stockfish's) until the game ends; returns the end reason"""
    while g.board.ply() < max_plies:
        if g.board.is_game_over():
            return "board: " + g.board.result()
        if g.sock.find("endData"):
            return "endData"
        target = g.board.ply() + 1
        if g.board.turn == g.white:
            mv = strong_move(g.board) if strong else legal_move(g.board)
            t0 = time.time()
            g.sock.send("move", {"u": mv})
            if not g.sock.wait("move", 15, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                if g.sock.find("endData"):
                    return "endData"
                return f"own move {mv} at ply {target - 1} not confirmed"
            g.board.push_uci(mv)
        else:
            r = g.sock.wait("move", AI_WAIT, lambda d, p=target: d.get("ply") == p)
            if not r:
                if g.sock.find("endData"):
                    return "endData"
                return f"no AI move at ply {target - 1} within {AI_WAIT} s"
            try:
                g.board.push_uci(r[1]["uci"])
            except ValueError:  # CM-P043: the socket's uci has no promotion letter (h7g8 for hxg8=R#): use the san
                g.board.push_san(r[1]["san"])
    g.resign()
    return "resigned at the ply limit"


def full_id(gid, user):
    """the user's full game id: the game id plus the player's id (the field is holds White's then Black's)"""
    d = mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{is:1,us:1})))" % json.dumps(gid)) or {}
    us = d.get("us") or []
    return gid + (d["is"][:4] if us and us[0] == user else d["is"][4:8])


def decisions(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_move.find({_id:{$gte:%s,$lt:%s}}).sort({_id:1}).toArray()))"
                 % (json.dumps(gid + ":"), json.dumps(gid + ";"))) or []


if args.end:
    t = login(args.tester)
    g = AiGame(t, full_id(args.end, args.tester.lower()))
    g.sock.send("abort")
    time.sleep(2)
    g.resign()
    time.sleep(2)
    print("ended", args.end, "status", (game_doc(args.end) or {}).get("s"))
    sys.exit(0)

def c5():
    rec = new_rec("C5 resign 3+2")
    t = login(args.tester)
    r = t.post(f"{BASE}/ai/character", data={"id": CHAR, "color": "white", "tc": "3+2"}, allow_redirects=False)
    lm = re.match(r"^/(?:game/)?([A-Za-z0-9]{8})", r.headers.get("Location", ""))
    check(rec, "tester POST: a game", bool(lm), f"{r.status_code} {r.headers.get('Location', '')}")
    if not lm:
        return
    g = AiGame(t, full_id(lm.group(1), args.tester.lower()))
    rec["game"] = g.gid
    print("game", g.gid, "tester white:", g.white, flush=True)
    end = finish(g, strong=True)
    time.sleep(4)
    doc = game_doc(g.gid) or {}
    ai_white = not g.white
    check(rec, "the game ended Resign, the AI lost", doc.get("s") == 31 and doc.get("w") == g.white,
          f"{end}; status {doc.get('s')}, winner white {doc.get('w')}, plies {g.board.ply()}")
    ds = decisions(g.gid)
    rs = [(d.get("ply"), (d.get("decision") or {}).get("resign")) for d in ds]
    check(rec, "every AI decision logs decision.resign", bool(ds) and all(isinstance(x, dict) for _, x in rs), str(len(ds)))
    last = rs[-1][1] if rs else {}
    check(rec, "the last decision: resign, 2 lost moves in a row, eval at or below -650, with the move number",
          last.get("decision") == "resign" and last.get("streak", 0) >= 2 and (last.get("evalCp") or 0) <= -650
          and last.get("moveNumber") == rs[-1][0] // 2 + 1, json.dumps(last))
    earlier = [x.get("decision") for _, x in rs[:-1]]
    check(rec, "no earlier decision resigned", "resign" not in earlier, str(earlier[-6:]))
    # CM-P031b note: once the rule fires, the AI resigns only when the streak roll is under the probability (CM-P031c: one roll per streak)
    rolls = [x for _, x in rs if x.get("decision") in ("roll", "resign")]
    check(rec, "each fired decision has the probability and its roll (roll: at or above, resign: under)",
          bool(rolls) and all(isinstance(x.get("roll"), (int, float)) and x.get("probability") is not None
                              and ((x["roll"] < x["probability"]) == (x["decision"] == "resign")) for x in rolls),
          json.dumps([(x.get("decision"), x.get("roll"), x.get("probability")) for x in rolls][-6:]))
    by_streak = {}
    for x in rolls:
        by_streak.setdefault(x.get("streakStartPly"), set()).add(x.get("roll"))
    check(rec, "CM-P031c: one roll per lost streak (every move of a streak has the same roll)",
          bool(by_streak) and all(len(v) == 1 for v in by_streak.values()), json.dumps({str(k): sorted(v) for k, v in by_streak.items()}))
    lines = log_lines("ev=resign", g.gid)
    check(rec, "lila log: ev=resign", len(lines) == 1, lines[-1][:200] if lines else "none")
    g.sock.close()
    if ENGINE:
        ENGINE.quit()


if args.resign:
    c5()
    passed = sum(1 for x in results if x[2])
    print(f"\n{passed} passed, {len(results) - passed} failed")
    sys.exit(0)

# C1 page
rec = new_rec("C1 page")
t = login(args.tester)
o = login(args.other)
p = t.get(f"{BASE}/ai?character={CHAR}")
check(rec, "tester: the character page with its form", p.ok and 'action="/ai/character"' in p.text and f'value="{CHAR}"' in p.text, str(p.status_code))
q = o.get(f"{BASE}/ai?character={CHAR}")
check(rec, "non-tester: the normal /ai page, no character form", q.ok and 'action="/ai/character"' not in q.text, str(q.status_code))

# C2 non-tester POST
rec = new_rec("C2 non-tester")
r = o.post(f"{BASE}/ai/character", data={"id": CHAR, "color": "white", "tc": "1+0"}, allow_redirects=False)
check(rec, "non-tester POST: back to /ai, no game", r.status_code in (301, 302, 303) and r.headers.get("Location", "") == "/ai",
      f"{r.status_code} {r.headers.get('Location', '')}")

# C3 tester game
rec = new_rec("C3 tester game 1+0")
time.sleep(3)
r = t.post(f"{BASE}/ai/character", data={"id": CHAR, "color": "black", "tc": "1+0"}, allow_redirects=False)
loc = r.headers.get("Location", "")
lm = re.match(r"^/(?:game/)?([A-Za-z0-9]{8})", loc)
m = re.match(r"^(.*)$", full_id(lm.group(1), args.tester.lower())) if lm else None
check(rec, "tester POST: redirected to a game", r.status_code in (301, 302, 303) and bool(m), f"{r.status_code} {loc}")
if m:
    g = AiGame(t, m.group(1))
    rec["game"] = g.gid
    print("game", g.gid, "tester white:", g.white, flush=True)
    end = finish(g)
    time.sleep(4)
    doc = game_doc(g.gid) or {}
    check(rec, "the game ended", doc.get("s", 0) >= 30, f"{end}; status {doc.get('s')}, winner {doc.get('w')}, plies {g.board.ply()}")
    # AI games are casual in lila (anonymous playground); the hidden internal rating counts them (C4)
    check(rec, "standard start", not doc.get("if"), json.dumps({k: doc.get(k) for k in ("ra", "if")}))
    pe = persona(g.gid) or {}
    check(rec, f"persona: character {CHAR}, profile character-{CHAR}-bullet",
          pe.get("character") == CHAR and pe.get("difficulty") == f"character-{CHAR}-bullet",
          json.dumps({k: pe.get(k) for k in ("character", "difficulty", "level", "strength", "opponentBand", "speed")}))
    ds = decisions(g.gid)
    check(rec, "AI decisions logged", len(ds) >= 5, str(len(ds)))
    prof = {(d.get("ci") or {}).get("profile") for d in ds}
    check(rec, f"every decision: ci.profile character-{CHAR}-bullet", prof == {f"character-{CHAR}-bullet"}, str(prof))
    def diag(d):
        return d.get("diagnostics") or d.get("decision") or {}
    def find(d, key):
        if isinstance(d, dict):
            if key in d:
                return d[key]
            for v in d.values():
                x = find(v, key)
                if x is not None:
                    return x
        return None
    styles = [find(d, "style") for d in ds]
    check(rec, "every decision: a style block", all(isinstance(s, dict) and "fired" in s for s in styles),
          json.dumps(styles[:1]))
    chars = [find(d, "character") for d in ds]
    check(rec, f"every decision: character {CHAR}", all(c == CHAR for c in chars), str(set(map(str, chars))))
    books = [find(d, "bookMove") for d in ds]
    check(rec, "every decision: the book flag", all(isinstance(b, bool) for b in books), str(books[:12]))
    check(rec, f"the first AI move is a {CHAR} book move", books[:1] == [True], str(books[:6]))
    names = [(find(d, "book") or {}).get("name") for d in ds[:3]]
    check(rec, f"book name {CHAR}", CHAR in names, str(names))
    fired = sorted({f for s in styles if isinstance(s, dict) for f in s.get("fired", [])})
    rec["fired"] = fired
    print("style rules fired:", fired, " book moves:", sum(1 for b in books if b), "of", len(books), flush=True)
    g.sock.close()
    # C4 rating
    rec = new_rec("C4 rating")
    time.sleep(3)
    ir = mongo("print(JSON.stringify(db.chessmen_internal_rating.findOne({_id:%s})))" % json.dumps(g.gid)) or {}
    check(rec, "internal-rating record for the game (rated, not skipped)", bool(ir) and not ir.get("skip"), json.dumps(ir)[:400])
    ai = mongo("print(JSON.stringify(db.chessmen_ai_rating.findOne({_id:'character-%s-bullet:bullet'})))" % CHAR) or {}
    check(rec, f"AI rating character-{CHAR}-bullet:bullet", bool(ai), json.dumps(ai)[:300])

passed = sum(1 for x in results if x[2])
failed = [x for x in results if not x[2]]
print(f"\n{passed} passed, {len(failed)} failed")
for x in failed:
    print("FAILED:", x[0], "-", x[1], x[3][:400])
