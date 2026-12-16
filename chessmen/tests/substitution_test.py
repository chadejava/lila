#!/usr/bin/env python3
"""chessmen: AI Player substitution regression suite (TASK #020 phase 1).

Plays real games on dev through the real lobby and round websockets (as the browser does) and checks what
happens when one player leaves a Quick Pairing game:

  A. pairing order, for guests and for members: the player who searched first or second leaves, on their own
     turn or on the opponent's turn (4 combinations); each run gives every combination another time control,
     so --runs 3 covers Bullet, Blitz, Rapid and Classical several times. Per game it checks:
       - the takeover comes after the grace period of the speed;
       - the original game ends by abandonment (Timeout), the remaining player wins;
       - exactly one continuation, linked to the original (same player ids, the log names both games);
       - same moves, same colours, same anonymous names, casual, no rating fields;
       - both clocks as they were (side to move: minus its thinking time only; other side: unchanged);
       - the AI plays a legal move, once per ply (no duplicate engine request);
       - the departed player cannot move: not in the original game, not in the continuation (with the
         player's own id), every AI-side move in the continuation is the one the AI logged;
       - members: the original game counts once in the ratings, the continuation changes nothing;
       - privacy: no rating keys, user names or account numbers in what the remaining player receives;
       - the diagnostic log line (ev=substitute-pending) is written.
  B. negative cases, no takeover: fewer than 5 moves each; coming back within the grace period; a friend
     challenge (open challenge link); an AI opponent; a game that already ended.
     "Substitution disabled" and "no engine capacity" are not played on dev, so no other dev user is affected:
     they are covered by the unit test lila/modules/round/src/test/ChessmenSubstitutionTest.scala.

Usage (on the dev server; passwords stay there; needs requests, websocket-client and python-chess):
  cd ~/lila-fork && cp lila/chessmen/tests/substitution_test.py . && \
  lila-db-seed/venv/bin/python substitution_test.py https://dev.chess.men seed-passwords.txt boris luis \
      logs/lila.out --runs 3
Options: --only guests|members|negative (default: all), --out <dir> (default test-results).
Writes <out>/substitution-<UTC time>.md (table of games, timings, clock differences, failures) and .json.
The members' playban records are cleared before each of their games: the suite makes them leave games on
purpose, and a ban would stop their next pairing. Only the two given test users are touched.
"""
import argparse
import datetime
import io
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
import chess.pgn
import requests
import websocket
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

ap = argparse.ArgumentParser()
ap.add_argument("base")
ap.add_argument("pwfile")
ap.add_argument("user_a")
ap.add_argument("user_b")
ap.add_argument("log")
ap.add_argument("--runs", type=int, default=3)
ap.add_argument("--only", choices=["all", "guests", "members", "negative"], default="all")
ap.add_argument("--out", default="test-results")
args = ap.parse_args()

BASE = args.base.rstrip("/")
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
A_ID, B_ID = args.user_a.lower(), args.user_b.lower()
UA = "Mozilla/5.0 chessmen-substitution-test"
password = dict(
    line.strip().split("=", 1) for line in open(args.pwfile) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]

# the time controls of Quick Pairing (pool ids) and their grace periods on dev (chessmen.ai-substitution)
TCS = [
    {"min": 2, "inc": 1, "id": "2+1", "speed": "bullet", "grace": 10},
    {"min": 5, "inc": 3, "id": "5+3", "speed": "blitz", "grace": 20},
    {"min": 10, "inc": 5, "id": "10+5", "speed": "rapid", "grace": 40},
    {"min": 25, "inc": 5, "id": "25+5", "speed": "classical", "grace": 75},
]
BULLET, BLITZ = TCS[0], TCS[1]
# an Italian opening: 11 legal plies (5 moves each, then White castles), no capture, no check
MOVES = ["e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "c2c3", "g8f6", "d2d3", "d7d6", "e1g1"]
AI_TIMEOUT = 150  # seconds for one AI move (classical thinking time included)
STATUS_TIMEOUT, STATUS_RESIGN = 33, 31

results = []  # (scenario label, check name, ok, detail)
records = []  # one dict per game
dropped = []
log_start = sum(1 for _ in open(args.log, encoding="utf-8", errors="replace"))
started = datetime.datetime.now(datetime.timezone.utc)


def check(rec, name, ok, detail=""):
    ok = bool(ok)
    results.append((rec["label"], name, ok, detail))
    rec["checks"].append({"check": name, "ok": ok, "detail": detail})
    print(("  PASS " if ok else "  FAIL ") + name + (f"  ({detail})" if detail else ""), flush=True)


def mongo(js):
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    lines = out.strip().splitlines()
    return json.loads(lines[-1]) if lines else None


def game_doc(gid):
    return mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{s:1,w:1,t:1,ra:1,is:1,us:1,so:1,p0:1,p1:1,ca:1})))"
                 % json.dumps(gid))


def games_with_ids(player_ids, but):
    return mongo("print(JSON.stringify(db.game5.find({is:%s,_id:{$ne:%s}},{_id:1,ra:1,s:1,us:1,p0:1,p1:1,so:1}).toArray()))"
                 % (json.dumps(player_ids), json.dumps(but))) or []


def perf_snapshot():
    docs = mongo("print(JSON.stringify(db.user_perf.find({_id:{$in:%s}}).toArray()))" % json.dumps([A_ID, B_ID])) or []
    return {d["_id"]: {k: (v.get("nb", 0), round(v.get("gl", {}).get("r", 0), 4))
                       for k, v in d.items() if isinstance(v, dict) and "gl" in v} for d in docs}


def clear_playbans():
    mongo("db.playban.deleteMany({_id:{$in:%s}}); print(1)" % json.dumps([A_ID, B_ID]))


def log_lines(*needles):
    with open(args.log, encoding="utf-8", errors="replace") as f:
        lines = f.readlines()[log_start:]
    out = []
    for l in lines:
        l = re.sub(r"\x1b\[[0-9;]*m", "", l).strip()
        if all(n in l for n in needles):
            out.append(l)
    return out


def ai_moves_logged(cont):
    """ply (before the move) -> list of moves the AI logged for the continuation"""
    out = {}
    for l in log_lines("ev=move ", f"game={cont} "):
        m1, m2 = re.search(r" ply=(\d+)", l), re.search(r" move=(\w+)", l)
        if m1 and m2:
            out.setdefault(int(m1.group(1)), []).append(m2.group(1))
    return out


def new_sri():
    return "".join(random.choice(string.ascii_letters + string.digits) for _ in range(12))


# Bima resolves names through its home router, which sometimes fails for a few seconds (2026-12-16 smoke run:
# "Failed to resolve dev.chess.men"). Connection errors are retried; a request that reached lila is never sent
# twice (read=0, status=0), so no search or move is duplicated.
RETRY = Retry(total=8, connect=8, read=0, status=0, other=0, backoff_factor=1.0, allowed_methods=None)


def session():
    s = requests.Session()
    s.mount("https://", HTTPAdapter(max_retries=RETRY))
    s.mount("http://", HTTPAdapter(max_retries=RETRY))
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    return s


HTTP = None  # plain requests (no Origin header), with the retries; set below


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


def ws_connect(url, hdr, tries=6):
    # reaching dev through Cloudflare can take up to 8 s for one handshake (see waiting_test.py)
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


class Seat:
    def __init__(self, sess, fid, searched):
        self.sess, self.fid, self.searched = sess, fid, searched
        self.gid, self.pid = fid[:8], fid[8:]
        self.color = None


def redirect_fid(d):
    fid = (d or {}).get("id") or (d or {}).get("url", "").strip("/")
    return fid.split("/")[-1][:12]


def take_cookie(sess, d):
    c = (d or {}).get("cookie")
    if isinstance(c, dict) and c.get("name"):
        sess.cookies.set(c["name"], c["value"])


def guest_hook(gs, sri, tc, ai=True):
    return gs.post(f"{BASE}/setup/hook/{sri}" + ("?ai=1" if ai else ""),
                   data={"variant": 1, "timeMode": 1, "time": tc["min"], "increment": tc["inc"], "days": 1,
                         "color": "random"},
                   headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"}).status_code


def pair(kind, tc, members):
    """two searches, the second 1.5 s after the first; returns (first, second) seats or (None, reason)"""
    if kind == "guest":
        s1, s2 = guest(), guest()
    else:
        clear_playbans()
        s1, s2 = members
    sri1, sri2 = new_sri(), new_sri()
    l1, l2 = Sock(f"/lobby/socket/v5?sri={sri1}", s1), Sock(f"/lobby/socket/v5?sri={sri2}", s2)
    time.sleep(1)
    if kind == "guest":
        st1 = guest_hook(s1, sri1, tc)
        time.sleep(1.5)
        st2 = guest_hook(s2, sri2, tc)
    else:
        l1.send("poolIn", {"id": tc["id"], "ai": True})
        time.sleep(1.5)
        l2.send("poolIn", {"id": tc["id"], "ai": True})
        st1 = st2 = "pool"
    r1, r2 = l1.wait("redirect", 40), l2.wait("redirect", 40)
    l1.close(), l2.close()
    if not (r1 and r2) or redirect_fid(r1[1])[:8] != redirect_fid(r2[1])[:8]:
        return None, f"searches {st1}/{st2}, redirects {bool(r1)}/{bool(r2)}"
    take_cookie(s1, r1[1]), take_cookie(s2, r2[1])
    first, second = Seat(s1, redirect_fid(r1[1]), "first"), Seat(s2, redirect_fid(r2[1]), "second")
    g = game_doc(first.gid)
    for seat in (first, second):
        seat.color = "white" if g["is"][:4] == seat.pid else "black"
    return (first, second), ""


def other(c):
    return "black" if c == "white" else "white"


def play(socks, moves, start_ply, watcher):
    """socks: color -> round socket; every move is confirmed by the watcher's socket before the next one"""
    for i, uci in enumerate(moves):
        ply = start_ply + i
        color = "white" if ply % 2 == 0 else "black"
        t0 = time.time()
        socks[color].send("move", {"u": uci})
        if not watcher.wait("move", 10, lambda d, p=ply + 1: d.get("ply") == p, since=t0 - 0.2):
            return f"no confirmation of ply {ply + 1} ({uci})"
        time.sleep(0.4)
    return ""


def round_json(sess, fid):
    r = sess.get(f"{BASE}/{fid}", headers={"Accept": "application/vnd.lichess.v5+json"})
    try:
        return r.json(), r.text
    except ValueError:
        return None, r.text


def names(j):
    out = []
    for k in ("player", "opponent"):
        p = (j or {}).get(k) or {}
        u = p.get("user") or {}
        out.append(p.get("name") or u.get("name") or u.get("username"))
    return tuple(out)


def privacy_problems(text):
    probs = [k for k in ('"rating"', '"ratingDiff"', '"provisional"', '"prov"') if k in text]
    low = text.lower()
    probs += [f"user name {u}" for u in (A_ID, B_ID) if re.search(rf"\b{re.escape(u)}\b", low)]
    if re.search(r"(?<![\d.])\d{10}(?![\d.])", text):
        probs.append("10-digit number")
    return probs


def export_ucis(gid):
    r = HTTP.get(f"{BASE}/game/export/{gid}?clocks=false&evals=false&opening=false",
                     headers={"User-Agent": UA})
    g = chess.pgn.read_game(io.StringIO(r.text)) if r.ok else None
    if g is None:
        return None
    b = g.board()
    out = []
    for m in g.mainline_moves():
        out.append(m.uci())
        b.push(m)
    return out


def legal_move(board):
    moves = sorted(board.legal_moves, key=lambda m: m.uci())
    quiet = [m for m in moves if not board.is_capture(m) and not board.gives_check(m)]
    return random.choice(quiet or moves).uci()


def new_rec(label, kind, tc, **kw):
    rec = {"label": label, "kind": kind, "tc": tc["id"], "speed": tc["speed"], "checks": [],
           "started": datetime.datetime.now(datetime.timezone.utc).strftime("%H:%M:%S")}
    rec.update(kw)
    records.append(rec)
    print(f"\n== {label}: {kind} {tc['id']} " + " ".join(f"{k}={v}" for k, v in kw.items()), flush=True)
    return rec


# ---------------------------------------------------------------- A. substitution, pairing order
def substitution(kind, tc, leaver_role, leave_on, label, members):
    rec = new_rec(label, kind, tc, leaver=leaver_role, leaves_on=leave_on + " turn")
    before = perf_snapshot() if kind == "member" else None
    seats, why = pair(kind, tc, members)
    check(rec, "paired", seats, why)
    if not seats:
        return
    first, second = seats
    leaver, stayer = (first, second) if leaver_role == "first" else (second, first)
    gid = first.gid
    rec.update(game=gid, leaver_color=leaver.color)
    to_move = leaver.color if leave_on == "own" else other(leaver.color)
    plies = 10 if to_move == "white" else 11
    s_leave = Sock(f"/play/{leaver.fid}/v6?sri={new_sri()}", leaver.sess)
    s_stay = Sock(f"/play/{stayer.fid}/v6?sri={new_sri()}", stayer.sess)
    time.sleep(1.5)
    socks = {leaver.color: s_leave, stayer.color: s_stay}
    err = play(socks, MOVES[:plies], 0, s_stay)
    check(rec, f"{plies} plies played", not err, err)
    if err:
        s_stay.send("resign"), time.sleep(1), s_leave.close(), s_stay.close()
        return
    last_ts, last_d = s_stay.find("move")[-1]
    orig_json, _ = round_json(stayer.sess, stayer.fid)
    names_before = names(orig_json)
    t_leave = time.time()
    s_leave.close()
    rec["left_at"] = datetime.datetime.now(datetime.timezone.utc).strftime("%H:%M:%S")
    red = s_stay.wait("redirect", tc["grace"] + 25, since=t_leave)
    if not red:
        refused = [l.split("cmai ", 1)[-1] for l in log_lines("cmai", f"game={gid}")]
        check(rec, "takeover happened", False, f"no takeover within {tc['grace'] + 25} s; log: {refused}")
        s_stay.send("resign"), time.sleep(1), s_stay.close()
        return
    t_red, red_d = red
    cont_fid = redirect_fid(red_d)
    cont = cont_fid[:8]
    # the continuation as the remaining player's browser loads it, at once
    t0 = time.time()
    cj, ctext = round_json(stayer.sess, cont_fid)
    t_fetch = (t0 + time.time()) / 2
    rec.update(continuation=cont, takeover_s=round(t_red - t_leave, 1))
    check(rec, "takeover after the grace period", tc["grace"] - 1 <= t_red - t_leave <= tc["grace"] + 15,
          f"{t_red - t_leave:.1f} s after leaving, grace {tc['grace']} s")
    # clocks: the remaining player's last view (the last move) against the continuation
    if cj and cj.get("clock") and (cj.get("game") or {}).get("turns", plies) == plies:
        running = "white" if plies % 2 == 0 else "black"
        exp_run = last_d["clock"][running] - (t_fetch - last_ts)
        d_run = cj["clock"][running] - exp_run
        d_oth = cj["clock"][other(running)] - last_d["clock"][other(running)]
        rec.update(clock_running_diff=round(d_run, 2), clock_other_diff=round(d_oth, 2))
        check(rec, f"clock of the side to move ({running}) kept: no reset, no increment", abs(d_run) <= 2.0,
              f"{d_run:+.2f} s")
        check(rec, "other clock unchanged: no increment added or lost", abs(d_oth) <= 0.5, f"{d_oth:+.2f} s")
    else:
        check(rec, "continuation loaded before the AI's first move (clock comparison)", False,
              f"json={bool(cj)}, turns={(cj or {}).get('game', {}).get('turns')}")
    names_after = names(cj)
    check(rec, "same anonymous names", all(names_before) and names_after == names_before,
          f"{names_before} -> {names_after}")
    probs = privacy_problems(ctext or "")
    check(rec, "privacy: no rating, user name or account number", not probs, ", ".join(probs))
    # the departed player tries to move in the original game
    s_old = Sock(f"/play/{leaver.fid}/v6?sri={new_sri()}", leaver.sess)
    time.sleep(1)
    b0 = chess.Board()
    for u in MOVES[:plies]:
        b0.push_uci(u)
    s_old.send("move", {"u": legal_move(b0)})
    time.sleep(2)
    s_old.close()
    og = game_doc(gid)
    check(rec, "original game ended by abandonment, remaining player won",
          og.get("s") == STATUS_TIMEOUT and og.get("w") == (stayer.color == "white"),
          f"status {og.get('s')}, white won={og.get('w')}")
    check(rec, "departed player cannot move in the original game", og.get("t") == plies, f"plies {og.get('t')}")
    conts = games_with_ids(og["is"], gid)
    check(rec, "exactly one continuation", len(conts) == 1 and conts[0]["_id"] == cont,
          f"{[c['_id'] for c in conts]}")
    sub = log_lines("ev=substitute ", f"game={gid} ")
    check(rec, "linked: logged once, original -> continuation", len(sub) == 1 and f"cont={cont}" in sub[0],
          f"{len(sub)} lines")
    check(rec, "diagnostic line ev=substitute-pending", log_lines("ev=substitute-pending", f"game={gid} "))
    c = conts[0] if conts else {}
    ai_p, hu_p = (c.get("p0", {}), c.get("p1", {})) if leaver.color == "white" else (c.get("p1", {}), c.get("p0", {}))
    check(rec, "continuation: casual, AI on the departed side, no rating fields",
          not c.get("ra") and ai_p.get("ai") and "e" not in ai_p and "d" not in ai_p and "d" not in hu_p,
          f"ra={c.get('ra')}, ai={ai_p.get('ai')}, fields {sorted(ai_p)} / {sorted(hu_p)}")
    if kind == "member":
        uid = A_ID if stayer.sess is members[0] else B_ID
        us = ((c.get("us") or []) + ["", ""])[:2]  # the database leaves out a trailing empty entry
        idx = 0 if stayer.color == "white" else 1
        check(rec, "same colours: remaining member on the same side, AI side has no account",
              us[idx] == uid and not us[1 - idx], f"us={us}")
    after_takeover = None
    if kind == "member":
        time.sleep(2)
        after_takeover = perf_snapshot()
    # the game goes on: the AI moves; the departed player tries to move for the AI side with its own player id
    s_cont = Sock(f"/play/{cont_fid}/v6?sri={new_sri()}", stayer.sess)
    try:
        s_att = Sock(f"/play/{cont}{leaver.pid}/v6?sri={new_sri()}", leaver.sess)
    except websocket.WebSocketBadStatusException as e:
        # members: lila-ws refuses the AI side to the departed account (it is no longer that side's player)
        s_att = None
        check(rec, "departed player cannot open the AI side of the continuation", True,
              f"refused: {str(e).split(' -+-+-')[0]}")
    time.sleep(1.5)
    board = chess.Board()
    for u in (export_ucis(cont) or MOVES[:plies]):
        board.push_uci(u)
    ai_white = leaver.color == "white"
    if board.turn != ai_white:  # the remaining player moves first
        mv = legal_move(board)
        t0 = time.time()
        s_cont.send("move", {"u": mv})
        ok = s_cont.wait("move", 10, lambda d, p=board.ply() + 1: d.get("ply") == p, since=t0 - 0.2)
        check(rec, "remaining player can move in the continuation", ok, mv)
        board.push_uci(mv)
    target = board.ply() + 1
    if s_att:
        s_att.send("move", {"u": legal_move(board)})
    ai = s_cont.wait("move", AI_TIMEOUT, lambda d, p=target: d.get("ply") == p) or \
        (s_att and s_att.wait("move", 1, lambda d, p=target: d.get("ply") == p))
    check(rec, "AI Player moved", ai, f"ply {target}" + (f" after {ai[0] - t_red:.1f} s" if ai else ""))
    s_cont.send("resign")
    time.sleep(2.5)
    s_cont.close(), s_stay.close()
    if s_att:
        s_att.close()
    cd = game_doc(cont)
    check(rec, "continuation ended normally (remaining player resigned)", cd and cd.get("s") == STATUS_RESIGN,
          f"status {cd and cd.get('s')}")
    ucis = export_ucis(cont) or []
    check(rec, "same moves as the original game", ucis[:plies] == MOVES[:plies], " ".join(ucis[:plies]))
    logged = ai_moves_logged(cont)
    dups = {p: m for p, m in logged.items() if len(m) > 1}
    check(rec, "no duplicate engine move for one ply", not dups, str(dups))
    ai_plies = [p for p in range(plies, len(ucis)) if (p % 2 == 0) == ai_white]
    foreign = [(p, ucis[p]) for p in ai_plies if ucis[p] not in logged.get(p, [])]
    check(rec, "every AI-side move came from the AI (the departed player could not move)",
          ai_plies and not foreign, f"AI plies {ai_plies}, not from the AI: {foreign}")
    if kind == "member":
        time.sleep(1)
        end = perf_snapshot()
        check(rec, "continuation changed no rating", end == after_takeover)
        perf = tc["speed"]
        diffs = {u: end.get(u, {}).get(perf, (0, 0))[0] - before.get(u, {}).get(perf, (0, 0))[0] for u in (A_ID, B_ID)}
        check(rec, "original game counted once per player in the ratings", all(v == 1 for v in diffs.values()),
              f"{perf} games +{diffs}")
        check(rec, "original game rated (Quick Pairing, members)", og.get("ra"))


# ---------------------------------------------------------------- B. no takeover
def no_takeover_wait(rec, s_stay, gid, seconds, t_leave):
    red = s_stay.wait("redirect", seconds, since=t_leave)
    check(rec, f"no takeover within {seconds} s", not red)
    og = game_doc(gid)
    conts = games_with_ids(og["is"], gid) if og else []
    check(rec, "no continuation game", not conts, f"{[c['_id'] for c in conts]}")
    return og


def two_guests(tc):
    seats, why = pair("guest", tc, None)
    if not seats:
        return None
    a, b = seats
    sa = Sock(f"/play/{a.fid}/v6?sri={new_sri()}", a.sess)
    sb = Sock(f"/play/{b.fid}/v6?sri={new_sri()}", b.sess)
    time.sleep(1.5)
    return a, b, sa, sb


def negative_few_moves():
    rec = new_rec("N1 fewer than 5 moves each", "guest", BULLET)
    g = two_guests(BULLET)
    check(rec, "paired", g)
    if not g:
        return
    a, b, sa, sb = g
    rec["game"] = a.gid
    err = play({a.color: sa, b.color: sb}, MOVES[:8], 0, sb)
    check(rec, "8 plies played", not err, err)
    t_leave = time.time()
    sa.close()
    no_takeover_wait(rec, sb, a.gid, BULLET["grace"] + 15, t_leave)
    check(rec, "normal 'opponent left' countdown shown", sb.find("goneIn", since=t_leave) or sb.find("gone", since=t_leave))
    lines = log_lines("ev=substitute-refused", f"game={a.gid} ")
    check(rec, "diagnostic reason plies-8-below-10", any("reason=plies-8-below-10" in l for l in lines), str(lines[-1:]))
    sb.send("resign"), time.sleep(1), sb.close()


def negative_reconnect():
    rec = new_rec("N2 back within the grace period", "guest", BLITZ)
    g = two_guests(BLITZ)
    check(rec, "paired", g)
    if not g:
        return
    a, b, sa, sb = g
    rec["game"] = a.gid
    err = play({a.color: sa, b.color: sb}, MOVES[:10], 0, sb)
    check(rec, "10 plies played", not err, err)
    t_leave = time.time()
    sa.close()
    time.sleep(BLITZ["grace"] * 0.4)
    sa = Sock(f"/play/{a.fid}/v6?sri={new_sri()}", a.sess)
    og = no_takeover_wait(rec, sb, a.gid, BLITZ["grace"] + 15, t_leave)
    check(rec, "diagnostic line ev=substitute-pending", log_lines("ev=substitute-pending", f"game={a.gid} "))
    # White to move after 10 plies: whoever is White plays on
    sw, sbl = (sa, sb) if a.color == "white" else (sb, sa)
    t0 = time.time()
    sw.send("move", {"u": "e1g1"})
    check(rec, "game goes on normally", sb.wait("move", 10, lambda d: d.get("ply") == 11, since=t0 - 0.2),
          f"status {og and og.get('s')}")
    sb.send("resign"), time.sleep(1), sa.close(), sb.close()


def negative_friend():
    rec = new_rec("N3 friend challenge (open challenge link)", "guest", BULLET)
    r = HTTP.post(f"{BASE}/api/challenge/open", headers={"User-Agent": UA},
                      data={"clock.limit": 120, "clock.increment": 1}).json()
    gid = r.get("id")
    ga, gb = guest(), guest()
    ga.post(f"{BASE}/challenge/{gid}/accept?color=white", allow_redirects=False)
    gb.post(f"{BASE}/challenge/{gid}/accept?color=black", allow_redirects=False)
    time.sleep(1.5)
    g = game_doc(gid) if gid else None
    check(rec, "challenge game started", g and g.get("is"), f"game {gid}")
    if not (g and g.get("is")):
        return
    rec["game"] = gid
    sa = Sock(f"/play/{gid}{g['is'][:4]}/v6?sri={new_sri()}", ga)
    sb = Sock(f"/play/{gid}{g['is'][4:]}/v6?sri={new_sri()}", gb)
    time.sleep(1.5)
    err = play({"white": sa, "black": sb}, MOVES[:10], 0, sb)
    check(rec, "10 plies played", not err, err)
    t_leave = time.time()
    sa.close()
    no_takeover_wait(rec, sb, gid, BULLET["grace"] + 15, t_leave)
    lines = log_lines("ev=substitute-refused", f"game={gid} ")
    check(rec, "diagnostic reason source-friend", any("reason=source-friend" in l for l in lines), str(lines[-1:]))
    sb.send("resign"), time.sleep(1), sb.close()


def negative_ai_opponent():
    rec = new_rec("N4 opponent already an AI Player", "guest", BULLET)
    gs, sri = guest(), new_sri()
    lob = Sock(f"/lobby/socket/v5?sri={sri}", gs)
    time.sleep(1)
    guest_hook(gs, sri, BULLET)
    red = lob.wait("redirect", 40)
    lob.close()
    check(rec, "AI Player game after the waiting time", red)
    if not red:
        return
    take_cookie(gs, red[1])
    fid = redirect_fid(red[1])
    gid = fid[:8]
    rec["game"] = gid
    g = game_doc(gid)
    me_white = g["is"][:4] == fid[8:]
    s = Sock(f"/play/{fid}/v6?sri={new_sri()}", gs)
    time.sleep(1.5)
    board = chess.Board()
    ok = True
    while board.ply() < 10 and ok:
        if board.is_game_over():  # random moves can be mated early: the AI-opponent rule is still checked below
            break
        if board.turn == me_white:
            mv = legal_move(board)
            t0 = time.time()
            s.send("move", {"u": mv})
            ok = s.wait("move", 10, lambda d, p=board.ply() + 1: d.get("ply") == p, since=t0 - 0.2)
            board.push_uci(mv)
        else:
            r = s.wait("move", 60, lambda d, p=board.ply() + 1: d.get("ply") == p)
            ok = bool(r)
            if r:
                board.push_uci(r[1]["uci"])
    check(rec, "10 plies played against the AI (or the game ended sooner)", ok, f"ply {board.ply()}, over {board.is_game_over()}")
    t_leave = time.time()
    s.close()
    time.sleep(BULLET["grace"] + 15)
    conts = games_with_ids(g["is"], gid)
    check(rec, "no continuation game", not conts, f"{[c['_id'] for c in conts]}")
    check(rec, "no substitution logged", not log_lines("ev=substitute ", f"game={gid} "))


def negative_ended():
    rec = new_rec("N5 game already ended", "guest", BULLET)
    g = two_guests(BULLET)
    check(rec, "paired", g)
    if not g:
        return
    a, b, sa, sb = g
    rec["game"] = a.gid
    err = play({a.color: sa, b.color: sb}, MOVES[:10], 0, sb)
    check(rec, "10 plies played", not err, err)
    sa.send("resign")
    time.sleep(1.5)
    t_leave = time.time()
    sa.close()
    og = no_takeover_wait(rec, sb, a.gid, BULLET["grace"] + 15, t_leave)
    check(rec, "game stays resigned", og and og.get("s") == STATUS_RESIGN, f"status {og and og.get('s')}")
    sb.close()


# ---------------------------------------------------------------- run
HTTP = requests.Session()
HTTP.mount("https://", HTTPAdapter(max_retries=RETRY))
HTTP.mount("http://", HTTPAdapter(max_retries=RETRY))
members = None
if args.only in ("all", "members"):
    members = (login(args.user_a), login(args.user_b))
combos = [("first", "own"), ("first", "opponent's"), ("second", "own"), ("second", "opponent's")]
n = 0
for run in range(1, args.runs + 1):
    if args.only == "negative":
        break
    for k, (role, on) in enumerate(combos):
        tc = TCS[(k + run - 1) % 4]
        for kind in ("guest", "member"):
            if args.only not in ("all", kind + "s"):
                continue
            n += 1
            label = f"R{run}.{k + 1} {kind}"
            try:
                substitution(kind, tc, role, "own" if on == "own" else "opp", label, members)
            except Exception as e:  # one broken game must not stop the suite
                rec = records[-1] if records and records[-1]["label"] == label else new_rec(label, kind, tc)
                check(rec, "scenario ran without an exception", False, f"{type(e).__name__}: {e}")
            if kind == "member":
                time.sleep(16)  # a member just paired is not taken again by the next pool wave (upstream rule)
if args.only in ("all", "negative"):
    for f in (negative_few_moves, negative_reconnect, negative_friend, negative_ai_opponent, negative_ended):
        try:
            f()
        except Exception as e:
            rec = records[-1]
            check(rec, "scenario ran without an exception", False, f"{type(e).__name__}: {e}")

# ---------------------------------------------------------------- report
fails = [r for r in results if not r[2]]
os.makedirs(args.out, exist_ok=True)
stamp = started.strftime("%Y%m%d-%H%M")
with open(os.path.join(args.out, f"substitution-{stamp}.json"), "w") as f:
    json.dump({"started": started.isoformat(), "records": records, "dropped": dropped}, f, indent=1)
with open(os.path.join(args.out, f"substitution-{stamp}.md"), "w") as f:
    f.write(f"# AI substitution regression, {started:%Y-%m-%d %H:%M} UTC\n\n")
    f.write(f"{len(results) - len(fails)} checks passed, {len(fails)} failed. Runs: {args.runs}, part: {args.only}.\n\n")
    f.write("| Scenario | TC | Leaver | Leaves on | Game | Continuation | Left (UTC) | Takeover s | Clock to move | Other clock | Failed checks |\n")
    f.write("|---|---|---|---|---|---|---|---|---|---|---|\n")
    for r in records:
        bad = "; ".join(f"{c['check']} ({c['detail']})" if c["detail"] else c["check"] for c in r["checks"] if not c["ok"])
        f.write(f"| {r['label']} | {r['tc']} | {r.get('leaver', '')} {r.get('leaver_color', '')} | "
                f"{r.get('leaves_on', '')} | {r.get('game', '')} | {r.get('continuation', '')} | {r.get('left_at', '')} | "
                f"{r.get('takeover_s', '')} | {r.get('clock_running_diff', '')} | {r.get('clock_other_diff', '')} | "
                f"{bad or 'none'} |\n")
    if dropped:
        f.write(f"\nConnections dropped by the network during the run: {dropped}\n")
print(f"\n{len(results) - len(fails)} passed, {len(fails)} failed; report {args.out}/substitution-{stamp}.md")
for r in fails:
    print("FAIL", r[0], "-", r[1], "-", r[3])
sys.exit(1 if fails else 0)
