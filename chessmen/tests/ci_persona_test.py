#!/usr/bin/env python3
"""chessmen: AI persona and game context regression suite (TASK #024 phase 2).

Plays real games on dev through the real lobby and round websockets (as the browser does) and checks the persona
record (chessmen_ci_persona), the decision log's persona part (chessmen_ci_move.persona) and the MCP tools:

  P1  guest new AI game: one record, baseline ids, settings version pinned, first AI ply, opponent band unknown, no
      identity; every AI move asked with the ci block (or a named fallback), context fresh, evaluations growing.
  P2  synthetic member new AI game (Quick Pairing pool): opponent band 1-5, no account in the record.
  P3  rematches, three in a row: same persona (ids, level, version, band), origin rematch, linked to the previous
      game, depth 1-2-3, fresh game memory; accepting twice creates one game and one record.
  P4  AI substitution (two guests, one leaves): a new record, origin substitution, linked to the original game,
      first AI ply = the continuation's first AI turn, standard strategy.
  P5  lila restart during active games (rapid): a normal game (restored), the substitution game (origin kept from the
      record), a game whose record was removed (derived baseline), a game with a logged move removed and a
      different pinned settings version (partial, config fallback), a game whose record names an id tbase cannot
      play (persona-unsupported: CI-1.3 request). Every AI must move again.
  P6  browser /ai: a ci block from the browser is removed; the answer equals the answer without it.
  P7  MCP tools: get_game, get_ci_decisions, get_ci_move, get_recent_games, get_ci_configuration, get_ci_statistics
      show persona, relationships, recovery and fallbacks; the historical game 3Ur7G42l has no record and says so.

The records changed in P5 belong to the suite's own guest games only. lila (not lila-ws) is restarted once.

Usage (on the dev server; passwords stay there; needs requests, websocket-client, python-chess, pymongo for P7):
  cd ~/lila-fork && cp lila/chessmen/tests/ci_persona_test.py . && \\
  lila-db-seed/venv/bin/python ci_persona_test.py https://dev.chess.men seed-passwords.txt boris luis
Options: --skip-restart, --out <dir> (default test-results). Writes <out>/ci-persona-<UTC time>.md and .json.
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
ap.add_argument("user_a")
ap.add_argument("user_b")
ap.add_argument("--skip-restart", action="store_true")
ap.add_argument("--out", default="test-results")
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
D = os.path.expanduser("~/lila-fork")
A_ID, B_ID = args.user_a.lower(), args.user_b.lower()
UA = "Mozilla/5.0 chessmen-ci-persona-test"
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


def capabilities_version():
    m = mongo("print(JSON.stringify(db.chessmen_ci_meta.findOne({_id:'capabilities'},{configVersion:1,ci:1})))") or {}
    return m.get("configVersion"), (m.get("ci") or {}).get("channel")


def check_record_common(rec, gid, p, g):
    check(rec, "one persona record", p is not None)
    if not p:
        return
    ai_white = (g.get("p0") or {}).get("ai") is not None
    level = (g.get("p0") if ai_white else g.get("p1")).get("ai")
    check(rec, "level = the game's aiLevel; colour = the AI's side",
          p.get("level") == level and p.get("aiColor") == ("white" if ai_white else "black"),
          f"level {p.get('level')}/{level}, colour {p.get('aiColor')}")
    check(rec, "only persona fields: no user, account, name or rating", set(p) <= PERSONA_KEYS, sorted(set(p) - PERSONA_KEYS))
    check(rec, "no 10-digit number or user name anywhere in the record",
          not re.search(r"(?<!\d)\d{10}(?!\d)", json.dumps(p)) and A_ID not in json.dumps(p).lower()
          and B_ID not in json.dumps(p).lower())
    check(rec, "schema version 1", p.get("v") == 1)


def check_moves(rec, gid, first_ai_ply, expect_recovery="fresh", label=""):
    docs = move_docs(gid)
    check(rec, f"{label}decision records with a persona part", docs and all("persona" in d for d in docs), f"{len(docs)} records")
    if not docs:
        return docs
    sent = [d for d in docs if d["persona"].get("sent")]
    notsent = [d for d in docs if not d["persona"].get("sent")]
    check(rec, f"{label}every AI move sent the ci block or names a fallback",
          all(d["persona"].get("fallbacks") for d in notsent), f"sent {len(sent)}, not sent {len(notsent)}: "
          f"{sorted({f for d in notsent for f in d['persona'].get('fallbacks') or []})}")
    applied_ok = all((d["persona"].get("applied") or {}).get("playing") == "balanced@1" for d in sent)
    check(rec, f"{label}tbase applied the baseline on every sent request", applied_ok)
    check(rec, f"{label}algorithmVersion recorded (TASK #022 fix)", all((d.get("ci") or {}).get("algorithmVersion") for d in docs),
          {(d.get("ci") or {}).get("algorithmVersion") for d in docs})
    hist = [(d["ply"], (d["persona"].get("context") or {}).get("evalHistory")) for d in docs]
    if expect_recovery == "fresh":
        ok = all(h == i for i, (_, h) in enumerate(hist))
        check(rec, f"{label}context fresh; evaluations sent grow by one per AI move", ok and all(
            (d["persona"].get("context") or {}).get("recovery") == "fresh" for d in docs), hist)
        check(rec, f"{label}first AI decision at the persona's first AI ply", docs[0]["ply"] == first_ai_ply,
              f"{docs[0]['ply']} / {first_ai_ply}")
    check(rec, f"{label}every decision recorded its evaluation", all(d["persona"].get("eval") for d in docs))
    return docs


# ---------------------------------------------------------------- P1 guest
def p1_guest():
    rec = new_rec("P1 guest new AI game", tc="2+1")
    g = ai_game_guest(TCS["bullet"])
    check(rec, "AI Player game after the waiting time", g)
    if not g:
        return None
    rec["game"] = g.gid
    p = persona(g.gid)
    check_record_common(rec, g.gid, p, game_doc(g.gid))
    if p:
        cv, channel = capabilities_version()
        rec["channel"] = channel
        check(rec, "baseline ids, origin new-game, depth 0",
              (p["playing"], p["strategy"], p["algorithm"]) == BASELINE and p["origin"] == "new-game"
              and p.get("rematchDepth") == 0 and not p.get("from"), (p["playing"], p["strategy"], p["algorithm"], p["origin"]))
        check(rec, "settings version pinned = tbase's current one", p.get("configVersion") and p.get("configVersion") == cv,
              f"{p.get('configVersion')} / {cv}")
        check(rec, "guest: opponent band unknown (not stored)", p.get("opponentBand") is None)
        check(rec, "first AI ply by colour", p["firstAiPly"] == (0 if p["aiColor"] == "white" else 1))
        check(rec, "time control and speed", p.get("timeControl") == "2+1" and p.get("speed") == "bullet")
    err = g.play_until(12)
    check(rec, "12 plies played against the AI", not err, err)
    time.sleep(2)
    if p:
        check_moves(rec, g.gid, p["firstAiPly"])
    cg = ci_game(g.gid) or {}
    check(rec, "decision log game document carries the persona", (cg.get("persona") or {}).get("status") == "recorded",
          cg.get("persona"))
    check(rec, "log line ev=persona once", len(log_lines("ev=persona ", f"game={g.gid} ")) == 1)
    return g


# ---------------------------------------------------------------- P2 member
def p2_member(member):
    rec = new_rec("P2 synthetic member new AI game", tc="2+1")
    mongo("db.playban.deleteMany({_id:{$in:%s}}); print(1)" % json.dumps([A_ID, B_ID]))
    g = ai_game_member(member, TCS["bullet"])
    check(rec, "AI Player game from the pool", g)
    if not g:
        return
    rec["game"] = g.gid
    gd = game_doc(g.gid)
    p = persona(g.gid)
    check_record_common(rec, g.gid, p, gd)
    if p:
        check(rec, "member: opponent band 1-5", isinstance(p.get("opponentBand"), int) and 1 <= p["opponentBand"] <= 5,
              p.get("opponentBand"))
        check(rec, "baseline ids, origin new-game", (p["playing"], p["strategy"], p["algorithm"]) == BASELINE and p["origin"] == "new-game")
    err = g.play_until(6)
    check(rec, "6 plies played", not err, err)
    if p:
        docs = check_moves(rec, g.gid, p["firstAiPly"])
        check(rec, "band sent to tbase as given (in the context)",
              all((d["persona"].get("context") or {}).get("opponentBand") == p.get("opponentBand") for d in docs))
    g.resign()
    g.sock.close()


# ---------------------------------------------------------------- P3 rematches
def p3_rematches(g):
    rec = new_rec("P3 three rematches in a row", first=g.gid if g else None)
    if not g:
        check(rec, "a P1 game to rematch", False)
        return
    prev, prev_p = g, persona(g.gid)
    for n in (1, 2, 3):
        prev.resign()
        t0 = time.time()
        prev.sock.send("rematch-yes")
        if n == 2:
            prev.sock.send("rematch-yes")  # accepted twice: still one game, one record
        red = prev.sock.wait("redirect", 20, since=t0)
        check(rec, f"rematch {n}: new game", red)
        if not red:
            return
        take_cookie(prev.sess, red[1])
        nxt = AiGame(prev.sess, redirect_fid(red[1]))
        time.sleep(1)
        p = persona(nxt.gid)
        check(rec, f"rematch {n}: record exists", p)
        if not p:
            return
        same = all(p.get(k) == prev_p.get(k) for k in ("playing", "strategy", "algorithm", "level", "configVersion", "opponentBand"))
        check(rec, f"rematch {n}: same AI (personality, strategy, algorithm, strength and thinking, version, band)", same,
              {k: (prev_p.get(k), p.get(k)) for k in ("playing", "level", "configVersion")})
        check(rec, f"rematch {n}: origin rematch, from the previous game, depth {n}",
              p["origin"] == "rematch" and p.get("from") == prev.gid and p.get("rematchDepth") == n,
              (p["origin"], p.get("from"), p.get("rematchDepth")))
        kids = personas_from(prev.gid)
        check(rec, f"rematch {n}: exactly one record made from the previous game", len(kids) == 1, [k["_id"] for k in kids])
        err = nxt.play_until(4)
        check(rec, f"rematch {n}: game plays", not err, err)
        time.sleep(2)
        docs = move_docs(nxt.gid)
        first = docs[0]["persona"] if docs else {}
        ctx = first.get("context") or {}
        check(rec, f"rematch {n}: fresh game memory (no evaluations, no losses, no expected reply carried over)",
              docs and ctx.get("evalHistory") == 0 and ctx.get("recentLosses") == 0 and ctx.get("recovery") == "fresh", ctx)
        prev.sock.close()
        prev, prev_p = nxt, p
    prev.resign()
    prev.sock.close()


# ---------------------------------------------------------------- P4 substitution
def two_guests_rapid():
    s1, s2 = guest(), guest()
    sri1, sri2 = new_sri(), new_sri()
    l1, l2 = Sock(f"/lobby/socket/v5?sri={sri1}", s1), Sock(f"/lobby/socket/v5?sri={sri2}", s2)
    time.sleep(1)
    tc = TCS["rapid"]
    for s, sri in ((s1, sri1), (s2, sri2)):
        s.post(f"{BASE}/setup/hook/{sri}?ai=1",
               data={"variant": 1, "timeMode": 1, "time": tc["min"], "increment": tc["inc"], "days": 1, "color": "random"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
        time.sleep(1.5)
    r1, r2 = l1.wait("redirect", 40), l2.wait("redirect", 40)
    l1.close(), l2.close()
    if not (r1 and r2) or redirect_fid(r1[1])[:8] != redirect_fid(r2[1])[:8]:
        return None
    take_cookie(s1, r1[1]), take_cookie(s2, r2[1])
    f1, f2 = redirect_fid(r1[1]), redirect_fid(r2[1])
    gd = game_doc(f1[:8])
    w1 = gd["is"][:4] == f1[8:]
    return (s1, f1, w1), (s2, f2, not w1)


def p4_substitution():
    rec = new_rec("P4 AI substitution", tc="10+5")
    pair = two_guests_rapid()
    check(rec, "two guests paired", pair)
    if not pair:
        return None
    (s1, f1, w1), (s2, f2, w2) = pair
    gid = f1[:8]
    rec["game"] = gid
    k1, k2 = Sock(f"/play/{f1}/v6?sri={new_sri()}", s1), Sock(f"/play/{f2}/v6?sri={new_sri()}", s2)
    time.sleep(1.5)
    socks = {True: k1 if w1 else k2, False: k2 if w1 else k1}
    for i, u in enumerate(MOVES[:10]):
        t0 = time.time()
        socks[i % 2 == 0].send("move", {"u": u})
        if not k2.wait("move", 10, lambda d, p=i + 1: d.get("ply") == p, since=t0 - 0.2):
            check(rec, "10 plies played", False, f"ply {i}")
            return None
        time.sleep(0.4)
    # White leaves (it is White's turn at ply 10): the AI takes White, its first AI ply is 10
    leaver, stay_sess, stay_fid, stay_sock = (k1, s2, f2, k2) if w1 else (k2, s1, f1, k1)
    t_leave = time.time()
    leaver.close()
    red = stay_sock.wait("redirect", TCS["rapid"]["grace"] + 30, since=t_leave)
    check(rec, "takeover", red)
    if not red:
        return None
    cont_fid = redirect_fid(red[1])
    cont = cont_fid[:8]
    rec["continuation"] = cont
    p = persona(cont)
    check_record_common(rec, cont, p, game_doc(cont))
    if p:
        check(rec, "origin substitution, from the original game, standard strategy, baseline ids",
              p["origin"] == "substitution" and p.get("from") == gid and (p["playing"], p["strategy"], p["algorithm"]) == BASELINE,
              (p["origin"], p.get("from"), p["strategy"]))
        check(rec, "first AI ply = the continuation's first AI turn (ply 10, White)", p["firstAiPly"] == 10 and p["aiColor"] == "white",
              (p["firstAiPly"], p["aiColor"]))
    stay_sock.close()
    c = AiGame(stay_sess, cont_fid)
    c.sync(known=MOVES[:10])
    err = c.play_until(14)
    check(rec, "continuation plays (AI moves)", not err, err)
    time.sleep(2)
    if p:
        docs = check_moves(rec, cont, p["firstAiPly"])
        check(rec, "decision records name the substitution", all(d["persona"].get("origin") == "substitution" for d in docs))
    cg = ci_game(cont) or {}
    check(rec, "decision log game document: origin substitution, original game", cg.get("origin") == "substitution"
          and cg.get("originalGame") == gid, (cg.get("origin"), cg.get("originalGame")))
    return c


# ---------------------------------------------------------------- P5 restart
def restart_lila():
    subprocess.run(f"kill $(cat {D}/logs/lila.pid) && rm -f {D}/logs/lila.pid", shell=True)
    time.sleep(5)
    subprocess.run(f"{D}/start-dev.sh", shell=True, capture_output=True)
    t0 = time.time()
    while time.time() - t0 < 300:
        try:
            if requests.get(f"{BASE}/", timeout=10, headers={"User-Agent": UA}).status_code == 200:
                return time.time() - t0
        except requests.RequestException:
            pass
        time.sleep(3)
    return None


def p5_restart(cont):
    rec = new_rec("P5 lila restart during active games", tc="10+5")
    games = {}
    # one after the other: guests searching at the same time are paired with each other, not with the AI
    for name in ("normal", "derived", "partial", "unsupported"):
        games[name] = ai_game_guest(TCS["rapid"])
    ids = [v.gid for v in games.values() if v]
    check(rec, "four rapid AI games", len(set(ids)) == 4, {k: (v.gid if v else None) for k, v in games.items()})
    games = {k: v for k, v in games.items() if v}
    for name, g in games.items():
        err = g.play_until(8 if g.white else 9)  # ends on the human's turn: the AI has just moved
        check(rec, f"{name}: played to the human's turn", not err, f"{g.gid} {err}")
        rec[name] = g.gid
    if cont:
        err = cont.play_until(cont.board.ply() + 2 if cont.board.turn == cont.white else cont.board.ply() + 1)
        check(rec, "substitution game: AI moved before the restart", not err, err)
        rec["substitution"] = cont.gid
    time.sleep(3)
    before = {name: move_docs(g.gid) for name, g in games.items()}
    if "derived" in games:
        mongo("db.chessmen_ci_persona.deleteOne({_id:%s}); print(1)" % json.dumps(games["derived"].gid))
    if "partial" in games:
        gid = games["partial"].gid
        docs = before["partial"]
        removed = docs[1]["ply"] if len(docs) >= 3 else None
        rec["partial_removed_ply"] = removed
        if removed is not None:
            mongo("db.chessmen_ci_move.deleteOne({_id:%s}); print(1)" % json.dumps(f"{gid}:{removed:04d}"))
        mongo("db.chessmen_ci_persona.updateOne({_id:%s},{$set:{configVersion:'cfg-000000000000'}}); print(1)" % json.dumps(gid))
    if "unsupported" in games:
        mongo("db.chessmen_ci_persona.updateOne({_id:%s},{$set:{playing:'attacker@1'}}); print(1)"
              % json.dumps(games["unsupported"].gid))
    secs = restart_lila()
    rec["restart_s"] = secs and round(secs)
    check(rec, "lila back after the restart", secs, f"{secs and round(secs)} s")
    if not secs:
        return
    time.sleep(10)
    for name, g in list(games.items()) + ([("substitution", cont)] if cont else []):
        g.connect()
        g.sync()
        n = len(move_docs(g.gid))
        err = g.play_until(g.board.ply() + 4)
        check(rec, f"{name}: the AI moves again after the restart", not err, f"{g.gid} {err}")
        time.sleep(2)
        docs = move_docs(g.gid)
        after = docs[n:] if len(docs) > n else []
        first = (after[0]["persona"] if after else {})
        ctx = first.get("context") or {}
        if name == "normal":
            prev_ai = len(before["normal"])
            check(rec, "normal: context restored, every earlier AI evaluation back, losses back",
                  ctx.get("recovery") == "restored" and ctx.get("evalHistory") == prev_ai and first.get("status") == "recorded",
                  f"{ctx}, earlier AI moves {prev_ai}")
            check(rec, "normal: still the baseline with the ci block", first.get("sent") and first.get("playing") == "balanced@1",
                  (first.get("sent"), first.get("fallbacks")))
        elif name == "derived":
            check(rec, "record removed: persona derived (baseline), context restored, ci block still sent",
                  first.get("status") == "derived" and first.get("playing") == "balanced@1" and ctx.get("recovery") == "restored"
                  and first.get("sent"), (first.get("status"), ctx.get("recovery"), first.get("sent")))
            check(rec, "record removed: not recreated", persona(g.gid) is None)
        elif name == "partial":
            check(rec, "logged move removed: context partial, the missing ply named",
                  ctx.get("recovery") == "partial" and rec.get("partial_removed_ply") in (ctx.get("missingPlies") or []), ctx)
            check(rec, "other pinned settings version: a named fallback (config-not-pinned or config-changed)",
                  {"config-not-pinned", "config-changed"} & set(first.get("fallbacks") or []), first.get("fallbacks"))
        elif name == "unsupported":
            check(rec, "id tbase cannot play: CI-1.3 request (no ci block), fallback persona-unsupported:attacker@1",
                  first.get("sent") is False and "persona-unsupported:attacker@1" in (first.get("fallbacks") or []),
                  (first.get("sent"), first.get("fallbacks")))
        elif name == "substitution":
            cg = ci_game(g.gid) or {}
            check(rec, "substitution: origin kept from the record after the restart",
                  first.get("origin") == "substitution" and cg.get("origin") == "substitution", (first.get("origin"), cg.get("origin")))
            check(rec, "substitution: context restored", ctx.get("recovery") == "restored", ctx)
    lines = log_lines("ev=context ")
    ms = [int(m.group(1)) for l in lines for m in [re.search(r" ms=(\d+)", l)] if m]
    rec["recovery_ms"] = ms
    check(rec, "recovery logged once per game (ev=context), its time measured", len(lines) >= len(games), f"{len(lines)} lines, ms {ms}")
    for g in list(games.values()) + ([cont] if cont else []):
        g.resign()
        g.sock.close()


# ---------------------------------------------------------------- P6 browser /ai
def p6_browser():
    rec = new_rec("P6 browser /ai: ci block removed")
    s = guest()
    r = s.post(f"{BASE}/ai/session", headers={"Accept": "application/json"})
    check(rec, "session", r.ok, r.status_code)
    if not r.ok:
        return
    sj = r.json()
    body = {"sessionId": sj["sessionId"], "sessionToken": sj["sessionToken"], "requestId": "p6-1",
            "fen": "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1", "ply": 1, "difficulty": "advanced",
            "candidates": [{"move": "e7e5", "score": {"type": "cp", "value": -20}},
                           {"move": "c7c5", "score": {"type": "cp", "value": -25}},
                           {"move": "e7e6", "score": {"type": "cp", "value": -30}}],
            "timing": {"timeControl": "blitz", "personality": "normal"}}
    plain = s.post(f"{BASE}/ai/move", data=json.dumps(body), headers={"Content-Type": "application/json"})
    evil = dict(body, ci={"contract": 1, "channel": "dev", "persona": {"playing": "attacker@1", "configVersion": "cfg-000000000000"},
                          "state": {"opponentBand": 5}})
    stripped = s.post(f"{BASE}/ai/move", data=json.dumps(evil), headers={"Content-Type": "application/json"})
    check(rec, "a request with a forged ci block is not refused", stripped.status_code == 200, stripped.status_code)
    a, b = plain.json() if plain.ok else {}, stripped.json() if stripped.ok else {}
    check(rec, "same move and thinking time as without the block", a.get("move") and a.get("move") == b.get("move")
          and a.get("thinkingTimeMs") == b.get("thinkingTimeMs"), (a.get("move"), b.get("move")))
    check(rec, "no diagnostics in the answer", "diagnostics" not in b and "diagnostics" not in a)


# ---------------------------------------------------------------- P7 MCP
def p7_mcp(gids):
    rec = new_rec("P7 MCP tools")
    code = r'''
import json, sys, os
sys.path.insert(0, os.path.expanduser("~/lila-fork/mcp"))
import chessmen_mcp as m
gids = json.loads(sys.argv[1])
out = {}
for k, g in gids.items():
    out[k] = json.loads(m.get_game(g))
out["decisions"] = json.loads(m.get_ci_decisions(gids["p1"], 0, 40, 5))
out["move"] = json.loads(m.get_ci_move(gids["p1"], out["decisions"]["decisions"][0]["ply"])) if out["decisions"].get("decisions") else {}
out["config"] = json.loads(m.get_ci_configuration(""))
out["stats"] = json.loads(m.get_ci_statistics("", "", "", ""))
out["recent"] = json.loads(m.get_recent_games("9990000077", 5, True, "", 30))
print(json.dumps(out, default=str))
'''
    env = dict(os.environ, CM_ENV="dev", CM_HOST="dev.chess.men", CM_TOOLS=f"{D}/lila/chessmen/tools",
               CM_MCP_ADMINS="", CM_MCP_PLAYER_NUMBERS="9990000000-9990000999")
    r = subprocess.run([f"{D}/mcp-venv/bin/python", "-c", code, json.dumps(gids)], capture_output=True, text=True, env=env)
    try:
        o = json.loads(r.stdout.strip().splitlines()[-1])
    except Exception:
        check(rec, "MCP functions ran", False, (r.stderr or r.stdout)[-400:])
        return
    p1 = (o.get("p1") or {}).get("ci") or {}
    check(rec, "get_game: persona recorded with ids, thinking, strength, version, origin",
          (p1.get("persona") or {}).get("status") == "recorded" and p1["persona"].get("playing") == "balanced@1"
          and p1["persona"].get("thinking") and p1["persona"].get("configVersion"), p1.get("persona"))
    check(rec, "get_game: rematch relationship (P1 lists its rematch)", (p1.get("persona") or {}).get("rematches"),
          (p1.get("persona") or {}).get("rematches"))
    check(rec, "get_game: ciRequests counts", p1.get("ciRequests"), p1.get("ciRequests"))
    if "cont" in o:
        c = (o["cont"].get("ci") or {}).get("persona") or {}
        check(rec, "get_game: substitution relationship", c.get("origin") == "substitution" and c.get("substitutionOf") == gids.get("orig"),
              (c.get("origin"), c.get("substitutionOf")))
        orig = (o.get("orig") or {}).get("ci") or {}
        check(rec, "get_game on the original game: continuedAs", (orig.get("continuedAs") or {}).get("gameId") == gids["cont"],
              orig.get("continuedAs"))
    if "normal" in o:
        n = (o["normal"].get("ci") or {})
        check(rec, "get_game: context recoveries after the restart", any(x.get("recovery") == "restored" for x in n.get("contextRecoveries") or []),
              n.get("contextRecoveries"))
    h = (o.get("hist") or {}).get("ci") or {}
    check(rec, "3Ur7G42l (before phase 2): no persona record, said so; decision logs still complete",
          (h.get("persona") or {}).get("status") == "none" and (h.get("decisionLogging") or {}).get("status") == "available"
          and (h.get("decisionLogging") or {}).get("logged") == 15, (h.get("persona"), h.get("decisionLogging")))
    d = o.get("decisions") or {}
    check(rec, "get_ci_decisions: persona part on each decision", d.get("decisions") and all("persona" in x for x in d["decisions"]))
    check(rec, "get_ci_move: persona conventions documented", "persona" in ((o.get("move") or {}).get("conventions") or {}))
    cfg = o.get("config") or {}
    check(rec, "get_ci_configuration: tbase capabilities and persona mix", cfg.get("ciCapabilities") and cfg.get("personaRecordedLast30Days"),
          (cfg.get("ciCapabilities") or {}).get("ci"))
    st = (o.get("stats") or {}).get("persona") or {}
    check(rec, "get_ci_statistics: persona breakdown, fallbacks, recovery", st.get("gamesWithRecord") and "fallbacks" in st
          and st.get("contextRecovery"), {k: st.get(k) for k in ("gamesWithRecord", "origin", "fallbacks", "contextRecovery")})
    txt = json.dumps(o)
    check(rec, "no user names in the MCP answers", A_ID not in txt.lower() and B_ID not in txt.lower())


# ---------------------------------------------------------------- run
members = (login(args.user_a), login(args.user_b))
g1 = None
gids = {"hist": "3Ur7G42l"}
for f in ("p1", "p2", "p3", "p4", "p5", "p6"):
    try:
        if f == "p1":
            g1 = p1_guest()
            if g1:
                gids["p1"] = g1.gid
        elif f == "p2":
            p2_member(members[0])
        elif f == "p3":
            p3_rematches(g1)
        elif f == "p4":
            cont = p4_substitution()
            if cont:
                gids["cont"] = cont.gid
                gids["orig"] = (persona(cont.gid) or {}).get("from")
        elif f == "p5":
            if args.skip_restart:
                print("\n== P5 skipped (--skip-restart)")
                if cont:
                    cont.resign()
            else:
                p5_restart(cont if "cont" in gids else None)
                for r in records:
                    if r["label"].startswith("P5") and r.get("normal"):
                        gids["normal"] = r["normal"]
        elif f == "p6":
            p6_browser()
    except Exception as e:  # one broken scenario must not stop the suite
        rec = records[-1] if records else new_rec(f)
        check(rec, "scenario ran without an exception", False, f"{type(e).__name__}: {e}")
time.sleep(5)
try:
    p7_mcp({k: v for k, v in gids.items() if v})
except Exception as e:
    check(records[-1], "scenario ran without an exception", False, f"{type(e).__name__}: {e}")

fails = [r for r in results if not r[2]]
os.makedirs(args.out, exist_ok=True)
stamp = started.strftime("%Y%m%d-%H%M")
with open(os.path.join(args.out, f"ci-persona-{stamp}.json"), "w") as f:
    json.dump({"started": started.isoformat(), "records": records, "dropped": dropped}, f, indent=1)
with open(os.path.join(args.out, f"ci-persona-{stamp}.md"), "w") as f:
    f.write(f"# AI persona and game context regression, {started:%Y-%m-%d %H:%M} UTC\n\n")
    f.write(f"{len(results) - len(fails)} checks passed, {len(fails)} failed.\n\n")
    for r in records:
        f.write(f"## {r['label']}\n\n" + ", ".join(f"{k}={v}" for k, v in r.items() if k not in ("label", "checks")) + "\n\n")
        for c in r["checks"]:
            f.write(f"- {'PASS' if c['ok'] else 'FAIL'} {c['check']}" + (f" ({c['detail']})" if c["detail"] else "") + "\n")
        f.write("\n")
    if dropped:
        f.write(f"Connections dropped by the network during the run: {dropped}\n")
print(f"\n{len(results) - len(fails)} passed, {len(fails)} failed; report {args.out}/ci-persona-{stamp}.md")
for r in fails:
    print("FAIL", r[0], "-", r[1], "-", r[3])
sys.exit(1 if fails else 0)
