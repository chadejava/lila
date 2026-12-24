#!/usr/bin/env python3
"""chessmen M-191 (lila-fork docs/reports/M-191_REPORT.md): real dev Quick Pairing games (1+0) against the AI, to check the
chess.men site's level plan. One command per call, the caller changes the site's settings in between:
  snapshot          save the member's user_perf and the AI ratings (~/lila-fork/m191-snapshot.json)
  game --end E      one pool game; E = resign (after 6 plies), abort (at once), flag (the member plays Stockfish until
                    clearly ahead, then lets the clock run out); prints the persona's plan, relief and difficulty, and
                    the internal rating's record of the game
  restore           restore the member's user_perf and the AI ratings changed since the snapshot; marks the games'
                    chessmen_internal_rating records testGame: true (memory rule for CM test games)
Usage (on the dev server):
  cd ~/lila-fork && cp lila/chessmen/tests/m191_level_test.py . && \
  lila-db-seed/venv/bin/python m191_level_test.py https://dev.chess.men seed-passwords.txt mary game --end resign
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
ap.add_argument("cmd", choices=["snapshot", "game", "restore", "flag"])
ap.add_argument("--game", default="")
ap.add_argument("--end", default="resign", choices=["resign", "abort", "flag"])
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
D = os.path.expanduser("~/lila-fork")
UA = "Mozilla/5.0 chessmen-m191-test"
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









SNAP = f"{D}/m191-snapshot.json"


def cmd_snapshot():
    snap = {"perf": mongo("print(JSON.stringify(db.user_perf.findOne({_id:%s})))" % json.dumps(args.member)),
            "ai": mongo("print(JSON.stringify(db.chessmen_ai_rating.find({}).toArray()))") or [],
            "at": time.time(), "games": []}
    json.dump(snap, open(SNAP, "w"))
    print("snapshot", len(snap["ai"]), "AI ratings")


def cmd_restore():
    snap = json.load(open(SNAP))
    p = snap["perf"]
    mongo("db.user_perf.replaceOne({_id:%s}, EJSON.parse(%s)); print(1)" % (json.dumps(args.member), json.dumps(json.dumps(p))))
    ids = snap["games"]
    mongo("db.chessmen_internal_rating.updateMany({_id:{$in:%s}},{$set:{testGame:true,testNote:'M-192 dev test of M-191'}}); print(1)" % json.dumps(ids))
    changed = 0
    for d in snap["ai"]:
        now = mongo("print(JSON.stringify(db.chessmen_ai_rating.findOne({_id:%s})))" % json.dumps(d["_id"]))
        if now and json.dumps(now, sort_keys=True) != json.dumps(d, sort_keys=True):
            mongo("db.chessmen_ai_rating.replaceOne({_id:%s}, EJSON.parse(%s)); print(1)" % (json.dumps(d["_id"]), json.dumps(json.dumps(d))))
            changed += 1
    print("restored perf of", args.member, "; AI ratings restored:", changed, "; games marked testGame:", len(ids))


def summary(gid):
    p = persona(gid) or {}
    return {"game": gid, "plan": p.get("plan"), "relief": p.get("relief"), "difficulty": p.get("difficulty"),
            "step": p.get("step"), "ladder": p.get("ladder"), "character": p.get("character"), "timeWin": p.get("timeWin")}


def cmd_game():
    sess = login(args.member)
    lob = Sock(f"/lobby/socket/v5?sri={new_sri()}", sess)
    time.sleep(1)
    lob.send("poolIn", {"id": "1+0", "ai": True})
    red = lob.wait("redirect", 150)
    lob.close()
    assert red, "no game from the pool"
    g = AiGame(sess, redirect_fid(red[1]))
    snap = json.load(open(SNAP))
    snap["games"].append(g.gid)
    json.dump(snap, open(SNAP, "w"))
    time.sleep(1)
    print("start", json.dumps(summary(g.gid)), flush=True)
    end = args.end
    if end == "abort":
        g.sock.send("abort")
        time.sleep(2)
    elif end == "resign":
        err = g.play_until(6)
        if err:
            print("play:", err)
        g.resign()
    else:
        eng = chess.engine.SimpleEngine.popen_uci("/usr/games/stockfish")
        eng.configure({"Threads": 1, "Hash": 16})
        ahead = 0
        while not g.board.is_game_over() and not g.sock.find("endData"):
            target = g.board.ply() + 1
            if g.board.turn == g.white:
                info = eng.analyse(g.board, chess.engine.Limit(time=0.05))
                sc = info["score"].pov(g.white).score(mate_score=10000)
                ahead = ahead + 1 if sc >= 600 else 0
                if ahead >= 3:
                    print(f"ahead {sc} cp at ply {g.board.ply()}: the member stops moving", flush=True)
                    break
                mv = eng.play(g.board, chess.engine.Limit(time=0.05)).move.uci()
                t0 = time.time()
                g.sock.send("move", {"u": mv})
                if not g.sock.wait("move", 15, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                    print("own move not confirmed"); break
                g.board.push_uci(mv)
            else:
                r = g.sock.wait("move", AI_WAIT, lambda d, p=target: d.get("ply") == p)
                if not r:
                    print("no AI move"); break
                g.board.push_uci(r[1]["uci"])
        eng.quit()
        for i in range(120):  # the clock runs out (1+0); a browser would claim the flag, so the test does
            if g.sock.find("endData") or (game_doc(g.gid) or {}).get("s", 20) > 20:
                break
            if i % 5 == 4:
                g.sock.send("flag", "white" if g.white else "black")
            time.sleep(1)
    for _ in range(20):
        doc = mongo("print(JSON.stringify(db.chessmen_internal_rating.findOne({_id:%s})))" % json.dumps(g.gid))
        if doc or end == "abort":
            break
        time.sleep(0.5)
    gd = game_doc(g.gid) or {}
    print("end", json.dumps({"status": gd.get("s"), "winnerWhite": gd.get("w"), "memberWhite": g.white,
                             "rating": doc and {k: doc.get(k) for k in ("counted", "reason", "winner", "relief", "reliefLosses")},
                             **summary(g.gid)}), flush=True)
    g.sock.close()


def cmd_flag():
    """claim the flag of a running game of the member (its clock ran out), then print the record"""
    sess = login(args.member)
    gd = game_doc(args.game)
    ids = gd["is"]
    us = gd.get("us") or []
    white = len(us) > 0 and us[0] == args.member
    g = AiGame(sess, args.game + (ids[:4] if white else ids[4:8]))
    for i in range(30):
        if (game_doc(g.gid) or {}).get("s", 20) > 20:
            break
        g.sock.send("flag", "white" if g.white else "black")
        time.sleep(2)
    time.sleep(2)
    doc = mongo("print(JSON.stringify(db.chessmen_internal_rating.findOne({_id:%s})))" % json.dumps(g.gid))
    print("end", json.dumps({"status": (game_doc(g.gid) or {}).get("s"), "rating": doc, **summary(g.gid)}))
    g.sock.close()


{"snapshot": cmd_snapshot, "game": cmd_game, "restore": cmd_restore, "flag": cmd_flag}[args.cmd]()
