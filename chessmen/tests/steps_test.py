#!/usr/bin/env python3
"""chessmen: M-140 rating steps (Improver 500 / 650 / 800), live check on dev.

Three seed users. Their blitz hidden rating is set for the test only, then Quick Pairing AI games (5+3) are started:
  user A (with 2 losses since the last win in 24 h): 400 and 1000 -> no step (aborted at once); 900 -> a relief
          game: normal member-improver-800, played member-improver-650, played to the end.
  user B (no relief): 900 -> member-improver-800 and 620 -> member-improver-500, played to the end.
  user C (no relief): 770 -> member-improver-650, played to the end.
The test side plays random quiet moves, so it usually loses.
Checked per game: persona step / difficulty / relief, and for a counted game the AI side's internal-rating key
(member-improver-<n>, one rating across speeds: speed "all") and its seed.
Afterwards the users' user_perf and playban documents are restored, the member-improver-* AI rating documents are
deleted (they start again from the seeds) and the games' internal-rating records are marked testGame: true.

Usage (on the dev server; needs requests, websocket-client, python-chess):
  cd ~/lila-fork && cp lila/chessmen/tests/steps_test.py . && \\
  lila-db-seed/venv/bin/python steps_test.py https://dev.chess.men seed-passwords.txt luis boris bobby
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
ap.add_argument("user_a")
ap.add_argument("user_b")
ap.add_argument("user_c")
ap.add_argument("--skip-outside", action="store_true", help="skip the 400 and 1000 checks")
ap.add_argument("--max-plies", type=int, default=400)
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
UA = "Mozilla/5.0 chessmen-steps-test"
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


played = []


def case(uid, sess, rating, want_step, want_played, end):
    set_rating(uid, rating)
    fid = ai_game(sess, uid)
    if not fid:
        check(f"{uid} {rating}: an AI game", False)
        return
    gid = fid[:8]
    p = persona(gid) or {}
    rel = p.get("relief") or {}
    info = {k: p.get(k) for k in ("step", "difficulty", "ladder", "character", "origin")}
    info["relief"] = rel or None
    if p.get("character"):  # a roaming character took this game: try once more
        abort(sess, fid)
        mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(uid))
        return case(uid, sess, rating, want_step, want_played, end)
    if want_step is None:  # outside the range: what it got before M-140 (dev: a ladder level), never a step
        ok = p.get("step") is None and not str(p.get("difficulty")).startswith("member-improver")
    else:
        ok = p.get("step") == want_step and p.get("difficulty") == want_played
    if want_step and want_played != want_step:
        ok = ok and rel.get("normal") == want_step and rel.get("played") == want_played
    check(f"{uid} {rating}: step {want_step}, plays {want_played or 'as before'}", ok, info)
    if not end:
        abort(sess, fid)
        check(f"{uid} {rating}: aborted", (game_doc(gid) or {}).get("s") == 25)
        return
    _, err = play_out(sess, fid)
    g = game_doc(gid) or {}
    check(f"{uid} {rating}: played to the end", not err and g.get("s", 0) >= 30, err or {"status": g.get("s"), "turns": g.get("t")})
    played.append(gid)
    time.sleep(3)
    ir = mongo("print(JSON.stringify(db.chessmen_internal_rating.findOne({_id:%s})))" % json.dumps(gid)) or {}
    sides = [ir.get("white") or {}, ir.get("black") or {}]
    ai = next((s for s in sides if s.get("kind") == "ai"), {})
    if want_played == want_step:
        doc = mongo("print(JSON.stringify(db.chessmen_ai_rating.findOne({_id:%s})))" % json.dumps(want_step + ":all")) or {}
        seed = int(want_step.rsplit("-", 1)[1])
        check(f"{uid} {rating}: AI rated as {want_step}, one rating across speeds, seed {seed}",
              ai.get("key") == want_step and ai.get("updated") is True and doc.get("seed") == seed,
              {"before": ai.get("before"), "after": ai.get("after"), "doc": {k: doc.get(k) for k in ("speed", "seed", "nb")}})
    else:
        check(f"{uid} {rating}: relief game: the AI's rating is not updated", ai.get("updated") is not True,
              {k: ai.get(k) for k in ("key", "updated")})
    mongo("db.chessmen_internal_rating.updateOne({_id:%s},{$set:{testGame:true}}); print(1)" % json.dumps(gid))


A, B, C = args.user_a.lower(), args.user_b.lower(), args.user_c.lower()
USERS = (A, B, C)
backup = {u: {"perf": ejson("db.user_perf.findOne({_id:%s})" % json.dumps(u)),
              "playban": ejson("db.playban.findOne({_id:%s})" % json.dumps(u))} for u in USERS}
backup["ai"] = mongo("print(JSON.stringify(db.chessmen_ai_rating.find({_id:/^member-improver-/}).toArray()))")
with open("steps-test-backup.json", "w") as f:
    json.dump(backup, f)
print("backup kept in steps-test-backup.json", flush=True)
try:
    sa = login(A)
    if not args.skip_outside:
        case(A, sa, 400, None, None, False)
        case(A, sa, 1000, None, None, False)
    # user A must have 2 losses since the last win in the last 24 h: a relief game, one step down
    case(A, sa, 900, "member-improver-800", "member-improver-650", True)
    sb = login(B)
    case(B, sb, 900, "member-improver-800", "member-improver-800", True)
    case(B, sb, 620, "member-improver-500", "member-improver-500", True)
    sc = login(C)
    case(C, sc, 770, "member-improver-650", "member-improver-650", True)
finally:
    def restore(coll, key, doc):
        if doc == "null":
            mongo("db.%s.deleteOne({_id:%s}); print(1)" % (coll, json.dumps(key)))
        else:
            mongo("db.%s.replaceOne({_id:%s}, EJSON.parse(%s), {upsert:true}); print(1)" % (coll, json.dumps(key), json.dumps(doc)))
    for u in USERS:
        restore("user_perf", u, backup[u]["perf"])
        restore("playban", u, backup[u]["playban"])
    mongo("db.chessmen_ai_rating.deleteMany({_id:/^member-improver-/}); print(1)")
    check("restored: users' ratings; improver AI ratings back to their seeds",
          all(ejson("db.user_perf.findOne({_id:%s})" % json.dumps(u)) == backup[u]["perf"] for u in USERS))
    print("games:", played, "(marked testGame)")

fails = [r for r in results if not r[1]]
print(f"\n{len(results) - len(fails)} checks passed, {len(fails)} failed")
sys.exit(1 if fails else 0)
