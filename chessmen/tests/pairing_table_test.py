#!/usr/bin/env python3
"""chessmen: M-146 fair pairing (CL Lab's quick fix + master mix), live check on dev: which AI level each hidden rating
gets, per speed, normally and after 2 losses.

Two seed users. Their hidden rating for the speed is set for the test only; each case starts a Quick Pairing AI game
(bullet 2+1, blitz 5+3, rapid 10+5, classical 30+20), reads the game's persona record and aborts the game (aborted
games never count). User R first loses 2 short games (4 plies, then resigns) so every game of R is a relief game.
Master mix: user A plays --mix-games games at 2250 blitz; no two masters in a row, about 40% master.
Afterwards the users' user_perf and playban documents are restored and their test games are marked testGame: true.

Usage (on the dev server; needs requests, websocket-client, python-chess):
  cd ~/lila-fork && cp lila/chessmen/tests/pairing_table_test.py . && \\
  lila-db-seed/venv/bin/python pairing_table_test.py https://dev.chess.men seed-passwords.txt luis boris
"""
import argparse
import json
import random
import signal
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
ap.add_argument("user_r")
ap.add_argument("--mix-games", type=int, default=20)
ap.add_argument("--speeds", default="bullet,blitz,rapid,classical", help="comma list; empty = only the mix")
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
UA = "Mozilla/5.0 chessmen-pairing-test"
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


def _unused_pool_game(sess):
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




SPEEDS = [(p, tc) for p, tc in [("bullet", "2+1"), ("blitz", "5+3"), ("rapid", "10+5"), ("classical", "30+20")]
          if p in args.speeds.split(",")]
RATINGS = [450, 700, 950, 1100, 1316, 1500, 1760, 2016, 2093, 2250, 2500]
TARGETS = [("member-improver-500", 500), ("member-improver-650", 650), ("member-improver-800", 800),
           ("member-casual", 1430), ("member-intermediate", 1560), ("member-advanced", 1750), ("member-expert", 1920)]


def expected(rating, relief):
    """the quick fix: the step closest to rating - 150 (from 500 to 2739); master from 2200 (mix); relief one down"""
    if rating >= 2200:
        return {"member-master", "member-expert"} if not relief else {"member-expert"}
    if rating < 500:
        return None
    goal = rating - 150
    i = min(range(len(TARGETS)), key=lambda k: (abs(TARGETS[k][1] - goal), k))
    if relief:
        return {TARGETS[i - 1][0] if i > 0 else "member-beginner-real"}
    return {TARGETS[i][0]}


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


games = []


def ai_case(uid, sess, perf, tc, rating):
    """the persona of a new AI game (a roaming character is skipped: aborted and tried again)"""
    set_rating(uid, perf, rating)
    for _ in range(6):
        fid = pool_game(sess, tc)
        if not fid:
            mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(uid))
            continue
        games.append(fid[:8])
        p = persona(fid[:8]) or {}
        abort(sess, fid)
        mongo("db.playban.deleteMany({_id:%s}); print(1)" % json.dumps(uid))
        if p.get("character"):
            continue
        return p
    return None


def lose_short(uid, sess):
    perf, tc = SPEEDS[0]  # the run's own pool: parallel runs (one per speed) never meet each other
    set_rating(uid, perf, 1500)
    fid = pool_game(sess, tc)
    if not fid:
        return False
    games.append(fid[:8])
    sock, err = play(sess, fid, 4)
    sock.send("resign")
    time.sleep(3)
    sock.close()
    return not err and (game_doc(fid[:8]) or {}).get("s", 0) >= 30


signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(KeyboardInterrupt()))  # kill: still restore
A, R = args.user_a.lower(), args.user_r.lower()
backup = {u: {"perf": ejson("db.user_perf.findOne({_id:%s})" % json.dumps(u)),
              "playban": ejson("db.playban.findOne({_id:%s})" % json.dumps(u))} for u in (A, R)}
with open(f"pairing-test-backup-{A}.json", "w") as f:
    json.dump(backup, f)
table = {}
try:
    sa, sr = login(A), login(R)
    lost = 0 if SPEEDS else 2
    for _ in range(6 if SPEEDS else 0):  # 2 counted losses (a pairing or a move can time out: try again)
        lost += 1 if lose_short(R, sr) else 0
        if lost == 2:
            break
    if SPEEDS:
        check(f"{R}: 2 short losses (relief from now on)", lost == 2, lost)
    for perf, tc in SPEEDS:
        for rating in RATINGS:
            for uid, sess, relief in ((A, sa, False), (R, sr, True)):
                p = ai_case(uid, sess, perf, tc, rating) or {}
                rel = p.get("relief") or {}
                got = rel.get("played") or p.get("difficulty")
                want = expected(rating, relief)
                ok = (got is not None and not str(got).startswith("member-improver") and got not in {t[0] for t in TARGETS[3:]}) if want is None else got in want
                ok = ok and bool(rel) == relief and (not relief or rel.get("chance") is not True)
                table[(perf, rating, relief)] = got
                check(f"{perf} {rating}{' after 2 losses' if relief else ''}: {got}", ok,
                      {"want": sorted(want) if want else "as before (below the steps)", "step": p.get("step"),
                       "master": p.get("master"), "relief": rel or None})
    # the master mix: never twice in a row, about 40%
    seq = []
    for _ in range(args.mix_games):  # (none when --mix-games 0)
        p = ai_case(A, sa, "blitz", "3+2", 2250) or {}  # 3+2: not the blitz table's pool
        seq.append("M" if p.get("difficulty") == "member-master" else "E")
    if seq:
        twice = any(a == b == "M" for a, b in zip(seq, seq[1:]))
        share = seq.count("M") / max(1, len(seq))
        check(f"2250 blitz 3+2, {len(seq)} games in a row: {''.join(seq)}", not twice and 0.15 <= share <= 0.6,
              f"master {share:.0%}, never twice in a row: {not twice}")
finally:
    def restore(coll, key, doc):
        if doc == "null":
            mongo("db.%s.deleteOne({_id:%s}); print(1)" % (coll, json.dumps(key)))
        else:
            mongo("db.%s.replaceOne({_id:%s}, EJSON.parse(%s), {upsert:true}); print(1)" % (coll, json.dumps(key), json.dumps(doc)))
    for u in (A, R):
        restore("user_perf", u, backup[u]["perf"])
        restore("playban", u, backup[u]["playban"])
    for g in games:
        mongo("db.chessmen_internal_rating.updateOne({_id:%s},{$set:{testGame:true}}); print(1)" % json.dumps(g))
    check("restored: the users' ratings", all(ejson("db.user_perf.findOne({_id:%s})" % json.dumps(u)) == backup[u]["perf"] for u in (A, R)))

print("\nTABLE (normal / after 2 losses)")
print("rating | " + " | ".join(p for p, _ in SPEEDS))
for rating in RATINGS:
    cells = []
    for perf, _ in SPEEDS:
        n, r = table.get((perf, rating, False)), table.get((perf, rating, True))
        cells.append(f"{(n or '-').replace('member-', '')} / {(r or '-').replace('member-', '')}")
    print(f"{rating} | " + " | ".join(cells))
fails = [r for r in results if not r[1]]
print(f"\n{len(results) - len(fails)} checks passed, {len(fails)} failed")
sys.exit(1 if fails else 0)
