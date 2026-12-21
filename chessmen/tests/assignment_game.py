#!/usr/bin/env python3
"""CM-P037 A4 (lila-fork docs/reports/CM-P037_A4_REPORT.md): plays one coach-assignment game on the dev playground
as the student, for the chess.men role test (ChessMen\\tests\\coach_access_test.py on YUDIS runs it over ssh).

Reads one JSON object from stdin: {"base": "https://dev.chess.men", "cookies": {...the student's playground session},
"fullId": "<12 chars>", "color": "white"|"black", "line": [UCI ...], "leaveAt": <ply or null>, "plies": 24}.
The student plays the line's moves on its turns (at ply leaveAt, 1-based, another legal move instead), then random
moves of Stockfish (/usr/games/stockfish, 0.1 s; random legal moves without it) so the game lasts; it waits for the AI's replies, and resigns after "plies" plies. Prints one JSON line:
{"ok": true|false, "plies": n, "moves": [UCI ...], "error": "..."}. Needs python-chess and websocket-client (the seed venv).
"""
import json
import random
import string
import sys
import threading
import time

import chess
import chess.engine
import requests
import websocket

UA = "Mozilla/5.0 chessmen-assignment-test"


class Sock:
    def __init__(self, url, base, cookies):
        hdr = [f"User-Agent: {UA}", f"Origin: {base}", "Cookie: " + "; ".join(f"{k}={v}" for k, v in cookies.items())]
        for n in range(8):
            try:
                self.ws = websocket.create_connection(url, header=hdr, timeout=20)
                break
            except (TimeoutError, OSError, websocket.WebSocketException):
                if n == 7:
                    raise
                time.sleep(2 + 2 * n)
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
            except Exception:
                break

    def send(self, t, d=None):
        self.ws.send(json.dumps({"t": t, "d": d} if d is not None else {"t": t}))

    def wait(self, t, seconds, pred, since=0.0):
        end = time.time() + seconds
        while time.time() < end:
            with self.lock:
                hit = [d for ts, tt, d in self.msgs if tt == t and ts >= since and pred(d)]
            if hit:
                return hit[0]
            time.sleep(0.1)
        return None

    def close(self):
        self.alive = False
        try:
            self.ws.close()
        except Exception:
            pass


def main():
    a = json.load(sys.stdin)
    base, fid = a["base"].rstrip("/"), a["fullId"]
    white = a["color"] == "white"
    line, leave, plies = a.get("line") or [], a.get("leaveAt"), int(a.get("plies") or 24)
    sess = requests.Session()
    sess.headers.update({"User-Agent": UA})
    for k, v in a["cookies"].items():
        sess.cookies.set(k, v)
    sock = Sock(base.replace("https://", "wss://") + f"/play/{fid}/v6?sri=" +
                "".join(random.choice(string.ascii_letters) for _ in range(12)), base, a["cookies"])
    time.sleep(1.5)
    # the position so far (the AI may already have played its first move)
    r = sess.get(f"{base}/{fid}", headers={"Accept": "application/vnd.lichess.v5+json"})
    steps = r.json().get("steps") if r.ok and "json" in r.headers.get("Content-Type", "") else None
    moves = [s["uci"] for s in (steps or []) if s.get("uci")]
    board = chess.Board()
    for u in moves:
        board.push_uci(u)
    try:
        engine = chess.engine.SimpleEngine.popen_uci("/usr/games/stockfish")
    except Exception:
        engine = None
    err = ""
    while board.ply() < plies and not board.is_game_over():
        target = board.ply() + 1
        if board.turn == white:
            legal = sorted(m.uci() for m in board.legal_moves)
            i = board.ply()
            if i < len(line) and (leave is None or target < leave) and line[i] in legal:
                mv = line[i]
            elif leave is not None and target == leave and i < len(line):
                other = [m for m in legal if m != line[i]]
                mv = random.choice(other or legal)
            elif engine is not None:
                mv = engine.play(board, chess.engine.Limit(time=0.1)).move.uci()
            else:
                quiet = [m for m in board.legal_moves if not board.is_capture(m) and not board.gives_check(m)]
                mv = random.choice(quiet or list(board.legal_moves)).uci()
            t0 = time.time()
            sock.send("move", {"u": mv})
            if not sock.wait("move", 20, lambda d, p=target: d.get("ply") == p, since=t0 - 0.2):
                err = f"own move {mv} at ply {target} not confirmed"
                break
            board.push_uci(mv)
            moves.append(mv)
        else:
            d = sock.wait("move", 120, lambda d, p=target: d.get("ply") == p)
            if not d:
                err = f"no AI move at ply {target} within 120 s"
                break
            board.push_uci(d["uci"])
            moves.append(d["uci"])
    if not board.is_game_over():
        sock.send("resign")
        time.sleep(3)
    sock.close()
    if engine is not None:
        engine.quit()
    print(json.dumps({"ok": err == "", "plies": board.ply(), "moves": moves, "error": err}))


if __name__ == "__main__":
    main()
