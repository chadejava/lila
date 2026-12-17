#!/usr/bin/env python3
"""chessmen: Queen Odds regression suite (TASK #027, lila-fork/docs/QUEEN_ODDS.md).

Plays real games on dev through /queen-odds and the round websocket (as the browser does) and checks the game, the
AI's persona (strategy queenOdds@1, start position) and the decision log's plan (CI-QO 0.1 from tbase):

  Q1  guest plays White (5+3): the game starts from the position without Black's queen, casual, source position;
      persona queenOdds@1 with that start position; 24 plies; every AI move logged with a plan: opening mode with
      source Book or OpeningHeuristic (book status recorded), candidate features, then full strength (Stockfish)
      after computer move 10 or earlier on recovery, with the transition reason; material and evaluations recorded.
  Q2  guest plays Black (2+1): the computer (White, no queen) moves first; its first move is logged with a plan.
  Q3  rematch of Q1: the computer changes colour and starts without its (White) queen; persona kept (strategy,
      level), origin rematch, start position switched.
  Q4  random colour (10+5): a queen-odds game with the computer's queen missing on its own side.
  Q5  bad input (time 1+0, colour green): no game, back to /queen-odds.
  Q6  MCP: get_queen_odds_games lists Q1 with sources, book status, transition; get_game has the PGN with clocks;
      get_ci_decisions has the plan.

Usage (on the dev server):
  cd ~/lila-fork && cp lila/chessmen/tests/queen_odds_test.py . && lila-db-seed/venv/bin/python queen_odds_test.py https://dev.chess.men
Writes test-results/queen-odds-<UTC time>.md and .json.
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
ap.add_argument("--out", default="test-results")
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
D = os.path.expanduser("~/lila-fork")
UA = "Mozilla/5.0 chessmen-queen-odds-test"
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
                "speed", "rematchDepth"}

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



AI_WHITE_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNB1KBNR w KQkq - 0 1"
AI_BLACK_FEN = "rnb1kbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"


def board_of(fen):
    return (fen or "").split(" ")[0]


def plan_docs(gid):
    return mongo("print(JSON.stringify(db.chessmen_ci_move.find({_id:{$gte:%s,$lt:%s}},{ply:1,plan:1,'move.uci':1,"
                 "'candidates.features':1,'candidates.strategyFactor':1,'decision.reason':1,'persona.sent':1,"
                 "'persona.fallbacks':1}).sort({_id:1}).toArray()))" % (json.dumps(gid + ":"), json.dumps(gid + ";"))) or []


_last_post = [0.0]


def pace():
    """lila allows 5 setup POSTs a minute per address (Limiters.setupPost): one every 20 s to be safe"""
    wait = _last_post[0] + 20 - time.time()
    if wait > 0:
        time.sleep(wait)
    _last_post[0] = time.time()


def start_qo(color, tc):
    """POST /queen-odds as a new guest; returns (AiGame or None, status, location)"""
    gs = guest()
    pace()
    r = gs.post(f"{BASE}/queen-odds", data={"color": color, "tc": tc}, allow_redirects=False)
    loc = r.headers.get("Location", "")
    m = re.match(r"^/(?:game/)?([A-Za-z0-9]{8})", loc)
    if r.status_code not in (301, 302, 303) or not m:
        return None, r.status_code, loc
    gid = m.group(1)
    pid = gs.cookies.get("rk2")  # the anonymous player's id (lila.core.game.anonCookieName)
    if not pid:
        return None, r.status_code, loc
    ai = QoGame(gs, gid + pid)
    return ai, r.status_code, loc


class QoGame(AiGame):
    def __init__(self, sess, fid):
        super().__init__(sess, fid)
        fen = (game_doc(self.gid) or {}).get("if")
        self.board = chess.Board(fen) if fen else chess.Board()


def check_qo_game(rec, g, ai_white, tc):
    gd = game_doc(g.gid) or {}
    expect = AI_WHITE_FEN if ai_white else AI_BLACK_FEN
    check(rec, "game starts from the queen-odds position (computer without its queen)",
          board_of(gd.get("if")) == board_of(expect), gd.get("if"))
    check(rec, "casual (not rated)", not gd.get("ra"), gd.get("ra"))
    ai_col = "white" if (gd.get("p0") or {}).get("ai") else ("black" if (gd.get("p1") or {}).get("ai") else None)
    check(rec, f"the computer plays {'White' if ai_white else 'Black'}", ai_col == ("white" if ai_white else "black"), ai_col)
    lvl = max((gd.get("p0") or {}).get("ai") or 0, (gd.get("p1") or {}).get("ai") or 0)
    check(rec, "AI Player level 125 (expert, normal thinking)", lvl == 125, lvl)
    p = persona(g.gid) or {}
    check(rec, "persona: strategy queenOdds@1, start position recorded, no identity",
          p.get("strategy") == "queenOdds@1" and board_of((p.get("start") or {}).get("fen")) == board_of(expect)
          and not any(k in p for k in ("user", "userId", "number", "rating")),
          {k: p.get(k) for k in ("strategy", "start", "origin", "aiColor")})
    return p


def check_plans(rec, gid, label=""):
    docs = plan_docs(gid)
    check(rec, f"{label}AI decisions logged", docs, len(docs))
    if not docs:
        return docs
    plans = [d.get("plan") or {} for d in docs]
    check(rec, f"{label}every AI decision has a plan from tbase", all(p.get("mode") for p in plans),
          [p.get("mode") for p in plans])
    sent = [((d.get("persona") or {}).get("sent"), (d.get("persona") or {}).get("fallbacks")) for d in docs]
    check(rec, f"{label}every request carried the ci block (no fallback)", all(s for s, _ in sent), sent[:3])
    srcs = [(d["ply"], p.get("mode"), p.get("source"), ((p.get("strategy") or {}).get("transition") or {}).get("reason"),
             ((p.get("strategy") or {}).get("book") or {}).get("status")) for d, p in zip(docs, plans)]
    print("   plans:", srcs, flush=True)
    opening = [s for s in srcs if s[1] == "opening"]
    full = [s for s in srcs if s[1] == "full"]
    check(rec, f"{label}opening moves come from Book or OpeningHeuristic",
          opening and all(s[2] in ("Book", "OpeningHeuristic") for s in opening), opening[:3])
    check(rec, f"{label}book status recorded on opening moves (unavailable = played without the book)",
          all(s[4] in ("unavailable", "miss", "hit", "rejected") for s in opening), {s[4] for s in opening})
    check(rec, f"{label}full-strength moves come from Stockfish with a transition reason",
          all(s[2] == "Stockfish" and s[3] in ("move-limit", "recovered") for s in full), full[:3])
    if full:
        first_full = full[0]
        ai_move = first_full[0] // 2 + 1
        check(rec, f"{label}switch at computer move 11 (limit 10) or earlier on recovery",
              (first_full[3] == "move-limit" and ai_move == 11) or (first_full[3] == "recovered" and ai_move <= 11),
              (first_full[3], ai_move))
        check(rec, f"{label}no full-strength move before the switch, no opening move after it",
              [s[1] for s in srcs] == sorted([s[1] for s in srcs], key=lambda m: 0 if m == "opening" else 1))
    feats = any(any(c.get("features") for c in (d.get("candidates") or [])) for d in docs)
    heur = [d for d, p in zip(docs, plans) if p.get("source") == "OpeningHeuristic"]
    if heur:
        check(rec, f"{label}OpeningHeuristic decisions record candidate features and factors", feats)
    st0 = (plans[0].get("strategy") or {})
    check(rec, f"{label}material and evaluation from the AI's side recorded",
          isinstance(st0.get("material"), dict) and "evalCp" in st0, {k: st0.get(k) for k in ("material", "evalCp")})
    return docs


def q1():
    rec = new_rec("Q1 guest plays White, 5+3")
    g, status, loc = start_qo("white", "5+3")
    check(rec, "POST /queen-odds starts a game", g, (status, loc))
    if not g:
        return None
    rec["game"] = g.gid
    check_qo_game(rec, g, ai_white=False, tc="5+3")
    err = g.play_until(24)
    check(rec, "24 plies played (12 computer moves)", not err, err)
    time.sleep(3)
    check_plans(rec, g.gid)
    return g


def q2():
    rec = new_rec("Q2 guest plays Black, 2+1")
    g, status, loc = start_qo("black", "2+1")
    check(rec, "POST /queen-odds starts a game", g, (status, loc))
    if not g:
        return
    rec["game"] = g.gid
    check_qo_game(rec, g, ai_white=True, tc="2+1")
    err = g.play_until(6)
    check(rec, "the computer moved first; 6 plies played", not err, err)
    time.sleep(2)
    docs = check_plans(rec, g.gid)
    check(rec, "first logged decision is the computer's first move (ply 0)", docs and docs[0]["ply"] == 0,
          docs[0]["ply"] if docs else None)
    g.resign()
    g.sock.close()


def q3(g):
    rec = new_rec("Q3 rematch of Q1")
    if not g:
        check(rec, "a Q1 game to rematch", False)
        return
    prev_p = persona(g.gid) or {}
    g.resign()
    t0 = time.time()
    g.sock.send("rematch-yes")
    red = g.sock.wait("redirect", 20, since=t0)
    check(rec, "rematch: new game", red)
    if not red:
        return
    take_cookie(g.sess, red[1])
    nxt = QoGame(g.sess, redirect_fid(red[1]))
    rec["game"] = nxt.gid
    p = check_qo_game(rec, nxt, ai_white=True, tc="5+3")
    check(rec, "persona kept (strategy, level), origin rematch from Q1",
          p.get("strategy") == prev_p.get("strategy") and p.get("level") == prev_p.get("level")
          and p.get("origin") == "rematch" and p.get("from") == g.gid, {k: p.get(k) for k in ("strategy", "level", "origin", "from")})
    err = nxt.play_until(4)
    check(rec, "rematch plays", not err, err)
    time.sleep(2)
    check_plans(rec, nxt.gid, "rematch: ")
    nxt.resign()
    nxt.sock.close()
    g.sock.close()


def q4():
    rec = new_rec("Q4 random colour, 10+5")
    g, status, loc = start_qo("random", "10+5")
    check(rec, "POST /queen-odds starts a game", g, (status, loc))
    if not g:
        return
    rec["game"] = g.gid
    check_qo_game(rec, g, ai_white=not g.white, tc="10+5")
    err = g.play_until(2)
    check(rec, "plays", not err, err)
    g.resign()
    g.sock.close()


def q5():
    rec = new_rec("Q5 bad input")
    for data in ({"color": "white", "tc": "1+0"}, {"color": "green", "tc": "5+3"}, {}):
        gs = guest()
        pace()
        r = gs.post(f"{BASE}/queen-odds", data=data, allow_redirects=False)
        loc = r.headers.get("Location", "")
        check(rec, f"{data}: no game, back to /queen-odds", r.status_code in (301, 302, 303) and loc.startswith("/queen-odds"),
              (r.status_code, loc))
    r = requests.get(f"{BASE}/queen-odds", headers={"User-Agent": UA})
    check(rec, "the page shows the form", r.ok and "Play Queen Odds" in r.text and "Can you beat the computer?" in r.text,
          r.status_code)


def q6(gids):
    rec = new_rec("Q6 MCP")
    code = r'''
import json, sys, os
sys.path.insert(0, os.path.expanduser("~/lila-fork/mcp"))
import chessmen_mcp as m
gids = json.loads(sys.argv[1])
out = {"list": json.loads(m.get_queen_odds_games(20, 2)), "game": json.loads(m.get_game(gids["q1"])),
       "dec": json.loads(m.get_ci_decisions(gids["q1"], 0, 60, 60))}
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
    lst = {x["gameId"]: x for x in (o.get("list") or {}).get("games", [])}
    q = lst.get(gids["q1"]) or {}
    check(rec, "get_queen_odds_games lists Q1 with sources, book status and transition",
          q and q.get("sources") and q.get("bookStatus") and q.get("loggedDecisions"),
          {k: q.get(k) for k in ("sources", "bookStatus", "playedWithoutBook", "transition", "missingPlies")})
    check(rec, "get_queen_odds_games lists the rematch and Q2", all(gids[k] in lst for k in ("q3", "q2") if k in gids),
          list(lst)[:6])
    gm = o.get("game") or {}
    check(rec, "get_game: PGN with clocks, persona queenOdds@1",
          gm.get("pgn") and "%clk" in gm["pgn"] and ((gm.get("ci") or {}).get("persona") or {}).get("strategy") == "queenOdds@1",
          ((gm.get("ci") or {}).get("persona") or {}).get("strategy"))
    dec = (o.get("dec") or {}).get("decisions") or []
    check(rec, "get_ci_decisions: plan on every decision", dec and all(d.get("plan") for d in dec), len(dec))
    check(rec, "conventions explain queen odds", "queenOdds" in ((o.get("dec") or {}).get("conventions") or {}))


# ---------------------------------------------------------------- run
gids = {}
g1 = None
for f in ("q1", "q2", "q3", "q4", "q5"):
    try:
        if f == "q1":
            g1 = q1()
            if g1:
                gids["q1"] = g1.gid
        elif f == "q2":
            q2()
        elif f == "q3":
            q3(g1)
        elif f == "q4":
            q4()
        elif f == "q5":
            q5()
    except Exception as e:
        rec = records[-1] if records else new_rec(f)
        check(rec, "scenario ran without an exception", False, f"{type(e).__name__}: {e}")
for r in records:
    if r.get("game"):
        gids[r["label"].split()[0].lower()] = r["game"]
time.sleep(5)
if "q1" in gids:
    try:
        q6(gids)
    except Exception as e:
        check(new_rec("Q6 MCP"), "ran", False, f"{type(e).__name__}: {e}")
passed = sum(1 for x in results if x[2])
failed = [x for x in results if not x[2]]
print(f"\n{passed} passed, {len(failed)} failed")
for x in failed:
    print("FAILED:", x[0], "-", x[1], x[3][:300])
os.makedirs(args.out, exist_ok=True)
stamp = started.strftime("%Y%m%dT%H%M%SZ")
with open(f"{args.out}/queen-odds-{stamp}.json", "w") as f:
    json.dump({"records": records, "results": results, "dropped": dropped, "games": gids}, f, default=str, indent=1)
with open(f"{args.out}/queen-odds-{stamp}.md", "w") as f:
    f.write(f"# Queen Odds suite {stamp}\n\n{passed} passed, {len(failed)} failed\n\n")
    for r in records:
        f.write(f"## {r['label']}" + (f" ({r['game']})" if r.get("game") else "") + "\n\n")
        for c in r["checks"]:
            f.write(f"- {'PASS' if c['ok'] else 'FAIL'} {c['check']}" + (f": `{c['detail'][:300]}`" if c['detail'] else "") + "\n")
        f.write("\n")
print("games:", gids)
