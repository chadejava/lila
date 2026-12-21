#!/usr/bin/env python3
"""chessmen CM-P039 (lila-fork docs/reports/CM-P039_REPORT.md): real dev games against the AI with planted chances.

A member plays Quick Pairing AI games (the pool, "Play with AI") as a tester who gets member-master on dev
(chessmen.ai-fallback.master.testers). The member plays a limited Stockfish (UCI_Elo, so the game stays balanced);
after every AI move the script reads that move's decision record (chessmen_ci_move.decision.chance):
  --mode found   when a chance is open, the member plays the solution's next move;
  --mode missed  when a chance is open, the member plays another move (the engine's best move that is not the solution).
The game is played to its end (or resigned at --plies). Prints one line per chance and a JSON summary.

Afterwards undo the game's rating effects (memory rule for CM test games): restore the member's user_perf for the speed,
mark the chessmen_internal_rating records testGame: true; a chance game does not change the AI's rating (CM-P039).

Usage (on the dev server):
  cd ~/lila-fork && cp lila/chessmen/tests/chance_game_test.py . && \
  lila-db-seed/venv/bin/python chance_game_test.py https://dev.chess.men seed-passwords.txt boris --tc bullet --mode found
"""
import argparse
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
import chess.engine
import requests
import websocket
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

ap = argparse.ArgumentParser()
ap.add_argument("base")
ap.add_argument("passwords")
ap.add_argument("member")
ap.add_argument("--tc", default="bullet", choices=["bullet", "blitz"])
ap.add_argument("--mode", default="found", choices=["found", "missed"])
ap.add_argument("--elo", type=int, default=2200, help="the member's Stockfish strength (UCI_Elo)")
ap.add_argument("--plies", type=int, default=240)
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
D = os.path.expanduser("~/lila-fork")
UA = "Mozilla/5.0 chessmen-chance-test"
AI_WAIT = 90
TCS = {"bullet": {"id": "2+1", "think": 0.15}, "blitz": {"id": "5+3", "think": 0.4}}
password = dict(
    line.strip().split("=", 1) for line in open(args.passwords) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
dropped = []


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







def decision(gid, ply):
    """the AI's decision record for the move that reached this ply (the record's ply is the position's ply)"""
    for _ in range(20):
        d = mongo("print(JSON.stringify(db.chessmen_ci_move.findOne({_id:{$gte:%s,$lt:%s},ply:%d},"
                  "{'decision.chance':1,'decision.chanceSearch':1,'move.uci':1})))" % (json.dumps(gid + ":"), json.dumps(gid + ";"), ply - 1))
        if d:
            return d
        time.sleep(0.3)
    return None


def main():
    tc = TCS[args.tc]
    sess = login(args.member)
    sri = new_sri()
    lob = Sock(f"/lobby/socket/v5?sri={sri}", sess)
    time.sleep(1)
    lob.send("poolIn", {"id": tc["id"], "ai": True})
    red = lob.wait("redirect", 150)
    lob.close()
    assert red, "no game from the pool"
    g = AiGame(sess, redirect_fid(red[1]))
    p = persona(g.gid) or {}
    print(f"game {g.gid} member {'white' if g.white else 'black'} level {p.get('level') or p.get('profile')}", flush=True)
    eng = chess.engine.SimpleEngine.popen_uci("/usr/games/stockfish")
    eng.configure({"Threads": 1, "Hash": 16, "UCI_LimitStrength": True, "UCI_Elo": args.elo})
    full = chess.engine.SimpleEngine.popen_uci("/usr/games/stockfish")
    full.configure({"Threads": 1, "Hash": 16})
    open_chance, chances, err, end = None, [], "", ""
    while g.board.ply() < args.plies:
        if g.board.is_game_over():
            end = "board " + g.board.result()
            break
        if g.sock.find("endData"):
            end = "endData"
            break
        target = g.board.ply() + 1
        if g.board.turn == g.white:
            mv = None
            if open_chance:
                sol, idx = open_chance.get("solution") or [], open_chance.get("index", 0)
                want = sol[2 * idx] if 2 * idx < len(sol) else None
                if args.mode == "found" and want:
                    mv = want
                elif args.mode == "missed" and want:
                    infos = full.analyse(g.board, chess.engine.Limit(time=0.2), multipv=3)
                    other = [i["pv"][0].uci() for i in infos if i.get("pv") and i["pv"][0].uci() != want]
                    mv = other[0] if other else None
            if mv is None or chess.Move.from_uci(mv) not in g.board.legal_moves:
                mv = eng.play(g.board, chess.engine.Limit(time=tc["think"])).move.uci()
            t0 = time.time()
            g.sock.send("move", {"u": mv})
            if not g.sock.wait("move", 15, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                if g.sock.find("endData"):
                    end = "endData"
                    break
                err = f"own move {mv} at ply {target - 1} not confirmed"
                break
            g.board.push_uci(mv)
        else:
            r = g.sock.wait("move", AI_WAIT, lambda d, p=target: d.get("ply") == p)
            if not r:
                if g.sock.find("endData"):
                    end = "endData"
                    break
                err = f"no AI move at ply {target - 1} within {AI_WAIT} s"
                break
            u = r[1]["uci"]
            try:
                g.board.push_uci(u)
            except ValueError:  # a promotion comes without its piece in the socket's uci; the san has it
                g.board.push_san(r[1].get("san") or (u + "q"))
            d = decision(g.gid, target) or {}
            ch = (d.get("decision") or {}).get("chance") or {}
            st = ch.get("status")
            if st and st not in ("off", "no-roll") and not str(st).startswith("skip"):
                srch = (d.get("decision") or {}).get("chanceSearch") or {}
                print(f"  ply {target - 1} AI {r[1]['uci']} chance {st} band {ch.get('band')} "
                      f"engine {srch.get('engineMs')} ms rounds {srch.get('rounds')}"
                      + (f" solution {' '.join((ch.get('planted') or {}).get('solution') or [])}" if st == "planted" else ""), flush=True)
                chances.append({"ply": target - 1, "status": st, "engineMs": srch.get("engineMs"), "rounds": srch.get("rounds")})
            if st == "planted":
                pl = ch.get("planted") or {}
                open_chance = {"solution": pl.get("solution") or [], "index": 0}
            elif st == "defend" and open_chance:
                open_chance["index"] = ch.get("index", open_chance["index"] + 1)
            elif st in ("solved", "found", "missed", "partial"):
                open_chance = None
    else:
        g.resign()
        end = "resigned at the ply limit"
    time.sleep(3)
    gd = game_doc(g.gid) or {}
    g.sock.close()
    eng.quit()
    full.quit()
    print(json.dumps({"game": g.gid, "tc": args.tc, "mode": args.mode, "plies": g.board.ply(), "end": end, "error": err,
                      "status": gd.get("s"), "winner": gd.get("w"), "chances": chances}), flush=True)


if __name__ == "__main__":
    main()
