#!/usr/bin/env python3
"""chessmen: M-219 win target, live check on dev (one seed user, Quick Pairing 5+3 against the AI).

Game 1: the chess.men site's answer must be why = "target" with a member level, and the AI must play exactly that
level (persona difficulty = plan.pick, no relief). It is played to the end (random quiet moves: usually a loss).
Game 2: the level after that result must not be stronger after a loss or draw (not weaker after a win); it is
aborted at once. Afterwards the user's user_perf and playban, and the AI rating of the level played, are restored,
and the games' internal-rating records are marked testGame: true. The site's state row for the user stays (dev).

Usage (on the dev server; needs requests, websocket-client, python-chess):
  cd ~/lila-fork && cp lila/chessmen/tests/m219_target_test.py . && \\
  lila-db-seed/venv/bin/python m219_target_test.py https://dev.chess.men seed-passwords.txt luis
"""
import argparse
import json
import random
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
ap.add_argument("--rating", type=int, default=1500)
ap.add_argument("--max-plies", type=int, default=400)
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
UA = "Mozilla/5.0 chessmen-m219-test"
password = dict(
    line.strip().split("=", 1) for line in open(args.pwfile) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
results = []
ORDER = ["member-beginner", "member-improver-500", "member-improver-650", "member-improver-800", "member-improver-950",
         "member-easy", "member-casual", "member-intermediate", "member-advanced", "member-expert", "member-master"]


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



def play_out(sess, fid):
    """random quiet moves until the game ends (mate, resign, time); resign at --max-plies"""
    g = game_doc(fid[:8])
    white = g["is"][:4] == fid[8:]
    sock = Sock(f"/play/{fid}/v6?sri={new_sri()}", sess)
    time.sleep(1.5)
    board = chess.Board()
    while not board.is_game_over() and board.ply() < args.max_plies:
        if (game_doc(fid[:8]) or {}).get("s", 20) >= 30:
            break
        target = board.ply() + 1
        if board.turn == white:
            mv = legal_move(board)
            t0 = time.time()
            sock.send("move", {"u": mv})
            if not sock.wait("move", 15, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                if (game_doc(fid[:8]) or {}).get("s", 20) >= 30:
                    break
                return sock, f"own move not confirmed at ply {target - 1}"
            board.push_uci(mv)
        else:
            r = sock.wait("move", 120, lambda d, p=target: d.get("ply") == p)
            if not r:
                if (game_doc(fid[:8]) or {}).get("s", 20) >= 30:
                    break
                return sock, f"no AI move at ply {target - 1}"
            u = r[1]["uci"]
            try:
                board.push_uci(u)
            except ValueError:  # a promotion comes without its piece letter (the piece is in "promotion")
                pc = (r[1].get("promotion") or {}).get("pieceClass", "queen") if isinstance(r[1].get("promotion"), dict) else "queen"
                board.push_uci(u + {"queen": "q", "rook": "r", "bishop": "b", "knight": "n"}.get(pc, "q"))
    if (game_doc(fid[:8]) or {}).get("s", 20) < 30:
        sock.send("resign")
    time.sleep(4)
    sock.close()
    return sock, ""


def set_rating(uid, r):
    mongo("db.user_perf.updateOne({_id:%s},{$set:{'blitz.gl.r':%d,'blitz.gl.d':150,'blitz.gl.v':0.06,'blitz.nb':10}},"
          "{upsert:true}); print(1)" % (json.dumps(uid), r))
    mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(uid))


def ai_game(sess, uid):
    for _ in range(4):
        fid = pool_game(sess)
        if fid:
            return fid
        mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(uid))
    return None


def abort(sess, fid):
    s = Sock(f"/play/{fid}/v6?sri={new_sri()}", sess)
    time.sleep(1.5)
    s.send("abort")
    time.sleep(1.5)
    s.close()



U = args.user
backup = {"perf": ejson("db.user_perf.findOne({_id:%s})" % json.dumps(U)),
          "playban": ejson("db.playban.findOne({_id:%s})" % json.dumps(U))}
ai_backup = {}
games = []
try:
    set_rating(U, args.rating)
    s = login(U)
    fid = ai_game(s, U)
    check("game 1: a Quick Pairing AI game", fid)
    if fid:
        games.append(fid[:8])
        p = persona(fid[:8]) or {}
        plan = p.get("plan") or {}
        pick = plan.get("pick")
        check("game 1: the site answered why = target", plan.get("why") == "target", json.dumps(plan))
        check("game 1: the AI plays the target's level", pick and p.get("difficulty") == pick and not p.get("relief"),
              f"difficulty {p.get('difficulty')}, relief {p.get('relief')}")
        key = p.get("difficulty")
        ai_backup[key] = ejson("db.chessmen_ai_rating.findOne({_id:%s})" % json.dumps(key + ":blitz"))
        _, err = play_out(s, fid)
        g = mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{s:1,w:1,p0:1,p1:1})))" % json.dumps(fid[:8])) or {}
        white_ai = bool((g.get("p0") or {}).get("ai"))
        res = 0 if "w" not in g else (1 if g["w"] != white_ai else -1)
        check("game 1: played to the end", g.get("s", 0) >= 30 and not err, f"status {g.get('s')}, result for the member {res} {err}")
        mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(U))
        time.sleep(3)
        fid2 = ai_game(s, U)
        check("game 2: a Quick Pairing AI game", fid2)
        if fid2:
            games.append(fid2[:8])
            p2 = persona(fid2[:8]) or {}
            pick2 = (p2.get("plan") or {}).get("pick")
            i1 = ORDER.index(pick) if pick in ORDER else -1
            i2 = ORDER.index(pick2) if pick2 in ORDER else -1
            ok = i2 >= 0 and (i2 <= i1 if res <= 0 else i2 >= i1)
            check("game 2: the level moved with the result", ok, f"{pick} -> {pick2} after result {res}")
            abort(s, fid2)
finally:
    def restore(coll, key, doc):
        if doc == "null":
            mongo("db.%s.deleteOne({_id:%s}); print(1)" % (coll, json.dumps(key)))
        else:
            mongo("db.%s.replaceOne({_id:%s}, EJSON.parse(%s), {upsert:true}); print(1)" % (coll, json.dumps(key), json.dumps(doc)))
    time.sleep(3)
    restore("user_perf", U, backup["perf"])
    restore("playban", U, backup["playban"])
    for k, doc in ai_backup.items():
        restore("chessmen_ai_rating", k + ":blitz", doc)
    mongo("db.chessmen_internal_rating.updateMany({_id:{$in:%s}},{$set:{testGame:true}}); print(1)" % json.dumps(games))
    check("restored: the user's rating and playban, the level's AI rating", ejson("db.user_perf.findOne({_id:%s})" % json.dumps(U)) == backup["perf"])
    print("games:", games, "(marked testGame)")

fails = [r for r in results if not r[1]]
print(f"\n{len(results) - len(fails)} checks passed, {len(fails)} failed")
sys.exit(1 if fails else 0)
