#!/usr/bin/env python3
"""chessmen: M-420 / M-421, the welcome AI for visitors ("the elegant win") on DEV, with real games through the real
lobby and round websockets (helpers from ci_persona_test.py).

  W1  a visitor's first Quick Pairing game: the welcome AI (persona difficulty member-welcome), the visitor cookie
  W2  a loss, then the rematch: the welcome AI again (the rematch asks the site again)
  W3  the visitor wins (Stockfish plays for the visitor): by mate or because the AI resigns (the welcome report says why)
  W4  the next game after the win: the win target's level, not the welcome AI
  W5  the visitor's clock: a new visitor, winning, lets the clock drop below 20 s after move 20: the AI resigns ("clock")
  W6  a play link without a fixed level (the chess.men site's test-auto): the welcome AI; a loss, then again
  W7  a signed-in member: never the welcome AI, no welcome report

Usage (on Bima; the password stays there; seed venv has requests, websocket-client, python-chess):
  cd ~/lila-fork && cp lila/chessmen/tests/m420_welcome_test.py . && \\
  lila-db-seed/venv/bin/python m420_welcome_test.py https://dev.chess.men seed-passwords.txt boris
Options: --only W3,W5  --site https://web.chess.men  --link test-auto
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
ap.add_argument("pwfile")
ap.add_argument("member")
ap.add_argument("--site", default="https://web.chess.men")
ap.add_argument("--link", default="test-auto")
ap.add_argument("--stockfish", default=os.path.expanduser("~/lila-fork/stockfish/stockfish-19"))
ap.add_argument("--only", default="")
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
D = os.path.expanduser("~/lila-fork")
UA = "Mozilla/5.0 chessmen-m420-test"
password = dict(
    line.strip().split("=", 1) for line in open(args.pwfile) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
TCS = {
    "bullet": {"min": 2, "inc": 1, "id": "2+1", "speed": "bullet", "grace": 10},
    "blitz": {"min": 5, "inc": 3, "id": "5+3", "speed": "blitz", "grace": 20},
    "rapid": {"min": 10, "inc": 5, "id": "10+5", "speed": "rapid", "grace": 40},
}
MOVES = ["e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "c2c3", "g8f6", "d2d3", "d7d6", "e1g1"]
AI_WAIT = 150
BASELINE = ("balanced@1", "standard@1", "weighted@1")
PERSONA_KEYS = {"_id", "v", "at", "level", "strength", "thinking", "aiColor", "playing", "strategy", "algorithm",
                "configVersion", "artifacts", "origin", "from", "firstAiPly", "opponentBand", "start", "timeControl",
                "speed", "rematchDepth",
                # later approved fields: CM-P006 difficulty/ladder, PULUNG event, CM-P003 opponentRating (the hidden
                # rating, internal only), CM-P011 relief, CM-P021 master, CM-P022 book (the opening persona letter)
                "difficulty", "event", "ladder", "ladderBasis", "opponentRating", "relief", "master", "book"}

results, records, dropped = [], [], []
started = datetime.datetime.now(datetime.timezone.utc)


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


def ai_game_guest(tc):
    gs, sri = guest(), new_sri()
    lob = Sock(f"/lobby/socket/v5?sri={sri}", gs)
    time.sleep(1)
    gs.post(f"{BASE}/setup/hook/{sri}?ai=1",
            data={"variant": 1, "timeMode": 1, "time": tc["min"], "increment": tc["inc"], "days": 1, "color": "random"},
            headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    red = lob.wait("redirect", 120)
    lob.close()
    if not red:
        return None
    take_cookie(gs, red[1])
    fid = redirect_fid(red[1])
    return AiGame(gs, fid) if has_ai(fid[:8]) else None


def ai_game_member(sess, tc):
    sri = new_sri()
    lob = Sock(f"/lobby/socket/v5?sri={sri}", sess)
    time.sleep(1)
    lob.send("poolIn", {"id": tc["id"], "ai": True})
    red = lob.wait("redirect", 120)
    lob.close()
    return AiGame(sess, redirect_fid(red[1])) if red and has_ai(redirect_fid(red[1])[:8]) else None


def has_ai(gid):
    """the game has an AI Player (not two people who happened to pair with each other)"""
    g = game_doc(gid) or {}
    return any((g.get(k) or {}).get("ai") for k in ("p0", "p1"))




def ai_game_guest_with(gs, tc):
    """a new Quick Pairing AI game for an existing visitor session (same cookie)"""
    sri = new_sri()
    lob = Sock(f"/lobby/socket/v5?sri={sri}", gs)
    time.sleep(1)
    gs.post(f"{BASE}/setup/hook/{sri}?ai=1",
            data={"variant": 1, "timeMode": 1, "time": tc["min"], "increment": tc["inc"], "days": 1, "color": "random"},
            headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    red = lob.wait("redirect", 120)
    lob.close()
    if not red:
        return None
    take_cookie(gs, red[1])
    fid = redirect_fid(red[1])
    return AiGame(gs, fid) if has_ai(fid[:8]) else None

import chess.engine

WELCOME = "member-welcome"


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("  [OK]   " if ok else "  [FAIL] ") + name + (": " + str(detail) if detail != "" else ""), flush=True)


def want(t):
    return not args.only or t in args.only.split(",")


def welcome_docs(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_move.find({_id:{$gte:%s,$lt:%s}},{ply:1,'decision.welcome':1})"
                 ".sort({_id:1}).toArray()))" % (json.dumps(gid + ":"), json.dumps(gid + ";"))) or []


def diff(gid):
    p = persona(gid) or {}
    return p.get("difficulty"), p.get("origin")


def play_out(g, engine, max_plies=400, think=0.05, clock_test=False):
    """the visitor plays Stockfish's moves until the game ends; returns (status, winner, plies, note)"""
    g.sync()
    note = ""
    waited = False
    while g.board.ply() < max_plies and not g.board.is_game_over():
        end = g.sock.find("endData")
        if end:
            break
        target = g.board.ply() + 1
        if g.board.turn == g.white:
            if clock_test and not waited and g.board.fullmove_number > 22:
                info = engine.analyse(g.board, chess.engine.Limit(time=0.1))
                sc = info["score"].pov(g.white).score(mate_score=100000)
                mv = [d for _, d in g.sock.find("move")]
                clk = (mv[-1].get("clock") or {}) if mv else {}
                mine = clk.get("white" if g.white else "black")
                if sc is not None and sc >= 500 and mine:
                    wait = max(0, mine - 15)
                    note = f"waited {wait:.0f} s at move {g.board.fullmove_number} (lead {sc} cp, clock {mine:.0f} s)"
                    time.sleep(wait)
                    waited = True
            r = engine.play(g.board, chess.engine.Limit(time=think))
            mv = r.move.uci()
            t0 = time.time()
            g.sock.send("move", {"u": mv})
            if not g.sock.wait("move", 15, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                if g.sock.find("endData"):
                    break
                return None, None, g.board.ply(), f"own move {mv} not confirmed"
            g.board.push_uci(mv)
        else:
            r = g.sock.wait("move", AI_WAIT, lambda d, p=target: d.get("ply") == p)
            if not r:
                if g.sock.wait("endData", 5):
                    break
                return None, None, g.board.ply(), "no AI move"
            g.board.push_uci(r[1]["uci"])
    g.sock.wait("endData", 10)
    time.sleep(1)
    doc = game_doc(g.gid) or {}
    return doc.get("s"), doc.get("w"), g.board.ply(), note


def status_name(s):
    return {30: "mate", 31: "resign", 32: "stalemate", 34: "draw", 35: "out of time", 60: "variant end"}.get(s, str(s))


def visitor_won(g, w):
    return w is not None and w == g.white


engine = chess.engine.SimpleEngine.popen_uci(args.stockfish)
engine.configure({"Threads": 1, "Hash": 32})
blitz, bullet = TCS["blitz"], TCS["bullet"]

if want("W1") or want("W2") or want("W3") or want("W4"):
    print("W1 a visitor's first game", flush=True)
    g = ai_game_guest(blitz)
    check("W1 a game against the AI", g)
    if g:
        d, o = diff(g.gid)
        check("W1 the welcome AI plays it", d == WELCOME, (d, o))
        check("W1 the visitor cookie is set", any(k.startswith("cm_visitor") for k in g.sess.cookies.get_dict()),
              sorted(g.sess.cookies.get_dict()))
        key = mongo("print(JSON.stringify(db.chessmen_guest_ai.findOne({pending:%s},{_id:1})))" % json.dumps(g.gid))
        check("W1 the game is kept for the visitor (anonymous key)", key and len(key.get("_id", "")) >= 32)
        err = g.play_until(6)
        g.resign()
        doc = game_doc(g.gid) or {}
        check("W2 the visitor lost (resigned)", doc.get("s") == 31 and doc.get("w") is not None and doc.get("w") != g.white,
              (doc.get("s"), doc.get("w"), err))
        t0 = time.time()
        g.sock.send("rematch-yes")
        red = g.sock.wait("redirect", 25, since=t0)
        check("W2 rematch after the loss", red)
        if red:
            take_cookie(g.sess, red[1])
            g2 = AiGame(g.sess, redirect_fid(red[1]))
            time.sleep(1)
            d, o = diff(g2.gid)
            check("W2 the rematch: the welcome AI again", d == WELCOME and o == "rematch", (d, o))
            print("W3 the visitor wins (Stockfish)", flush=True)
            s, w, plies, note = play_out(g2, engine)
            docs = welcome_docs(g2.gid)
            wl = [x.get("decision", {}).get("welcome") for x in docs if x.get("decision", {}).get("welcome")]
            why = next((x.get("resignWhy") for x in reversed(wl) if x.get("resign")), None)
            check("W3 the visitor won", visitor_won(g2, w), f"{status_name(s)} after {plies} plies {note}")
            check("W3 the welcome report is in the decision log", len(wl) > 0 and len(wl) >= len(docs) - 2,
                  f"{len(wl)} of {len(docs)} moves")
            if s == 31:
                check("W3 the AI resigned because tbase said so", why, why)
                lines = log_lines("ev=resign", g2.gid)
                check("W3 lila logged the resign with the reason", any("welcome=" in l for l in lines), lines[-1:] )
            print("W4 the next game after the win", flush=True)
            time.sleep(2)
            g3 = ai_game_guest_with(g.sess, blitz)
            check("W4 a game against the AI", g3)
            if g3:
                d, o = diff(g3.gid)
                check("W4 not the welcome AI any more (the win target's level)", d and d != WELCOME, (d, o))
                g3.play_until(2)
                g3.resign()

if want("W5"):
    print("W5 the visitor's clock", flush=True)
    g = ai_game_guest(bullet)
    check("W5 a bullet game against the welcome AI", g and diff(g.gid)[0] == WELCOME, g and diff(g.gid))
    if g:
        s, w, plies, note = play_out(g, engine, clock_test=True)
        wl = [x.get("decision", {}).get("welcome") for x in welcome_docs(g.gid) if x.get("decision", {}).get("welcome")]
        why = next((x.get("resignWhy") for x in reversed(wl) if x.get("resign")), None)
        check("W5 the visitor won", visitor_won(g, w), f"{status_name(s)} after {plies} plies; {note}")
        check("W5 the AI resigned for the visitor's clock", s == 31 and why == "clock", (status_name(s), why))

if want("W6"):
    print("W6 play link (no fixed level)", flush=True)
    vs = session()
    vs.headers.pop("Origin", None)
    for n in (1, 2):
        r = vs.post(f"{args.site}/play/{args.link}", data={"action": "play"}, headers={"Origin": args.site},
                    allow_redirects=False)
        loc = r.headers.get("Location", "")
        ok = r.status_code == 302 and "/play-link/enter/" in loc
        check(f"W6 link game {n}: the site starts it", ok, (r.status_code, loc[:60]))
        if not ok:
            break
        full = loc.rsplit("/", 1)[1]
        d, o = diff(full[:8])
        check(f"W6 link game {n}: the welcome AI", d == WELCOME, (d, o))
        vs.get(f"{BASE}/play-link/enter/{full}", allow_redirects=False)
        g = AiGame(vs, full)
        g.play_until(6)
        g.resign()
        time.sleep(1)

if want("W7"):
    print("W7 a signed-in member", flush=True)
    ms = login(args.member)
    g = ai_game_member(ms, blitz)
    check("W7 a member's Quick Pairing game", g)
    if g:
        d, o = diff(g.gid)
        check("W7 never the welcome AI", d != WELCOME, (d, o))
        g.play_until(4)
        wl = [x for x in welcome_docs(g.gid) if x.get("decision", {}).get("welcome")]
        check("W7 no welcome report", not wl, len(wl))
        g.resign()

engine.quit()
print("passed %d of %d" % (sum(results), len(results)))
