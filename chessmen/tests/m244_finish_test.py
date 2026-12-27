#!/usr/bin/env python3
"""M-244 "Can you finish it?" on dev, as a GUEST (run on Bima with the seed venv: requests, websocket-client).

python m244_finish_test.py <site> <play> <code> <quiet-move> <mate-move>
e.g. python m244_finish_test.py https://web.chess.men https://dev.chess.men bgdumrkz a1b1 b1b8
(position 7k/8/6K1/8/8/8/8/Q7 w: Qb1 Kg8 forced, then Qb8 mate).

Presses Play on the site's finish page, enters the game on the playground, plays the quiet move, waits for the AI's
reply (prints its thinking time), plays the mate and reads the after-game panel ("One more" after a win). Prints the
game id and a JSON line with the checks. No accounts, no secrets.
"""
import json
import random
import string
import sys
import threading
import time

import requests
import websocket

UA = "Mozilla/5.0 chessmen-m244-test"


class Sock:
    def __init__(self, url, origin, cookies):
        hdr = [f"User-Agent: {UA}", f"Origin: {origin}", "Cookie: " + "; ".join(f"{k}={v}" for k, v in cookies.items())]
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
                hit = [(ts, d) for ts, tt, d in self.msgs if tt == t and ts >= since and pred(d)]
            if hit:
                return hit[0]
            time.sleep(0.1)
        return None


def main():
    site, play, code, quiet, mate = sys.argv[1].rstrip("/"), sys.argv[2].rstrip("/"), sys.argv[3], sys.argv[4], sys.argv[5]
    out = {}
    s = requests.Session()
    s.headers.update({"User-Agent": UA})
    r = s.get(f"{site}/finish/{code}?lang=id")
    out["page"] = r.status_code == 200 and "Mainkan posisi ini" in r.text
    r = s.post(f"{site}/finish/{code}", data={"action": "play"}, headers={"Origin": site}, allow_redirects=False)
    loc = r.headers.get("Location", "")
    out["start"] = r.status_code == 302 and "/play-link/enter/" in loc
    if not out["start"]:
        print(json.dumps(out | {"location": loc, "status": r.status_code}))
        return
    full = loc.rsplit("/", 1)[1]
    r = s.get(f"{play}/play-link/enter/{full}", allow_redirects=False)
    cookies = {k: v for k, v in s.cookies.get_dict(domain=play.split("//")[1]).items()} or s.cookies.get_dict()
    print("game", full[:8])
    sock = Sock(play.replace("https://", "wss://") + f"/play/{full}/v6?sri=" +
                "".join(random.choice(string.ascii_letters) for _ in range(12)), play, cookies)
    time.sleep(1.5)
    t0 = time.time()
    sock.send("move", {"u": quiet})
    own = sock.wait("move", 20, lambda d: d.get("uci") == quiet, since=t0 - 0.2)
    out["ownMove"] = own is not None
    ai = sock.wait("move", 120, lambda d: d.get("uci") != quiet and d.get("ply", 0) >= 2, since=t0)
    out["aiMove"] = ai[1].get("uci") if ai else None
    out["aiSeconds"] = round(ai[0] - own[0], 1) if ai and own else None
    t1 = time.time()
    sock.send("move", {"u": mate})
    end = sock.wait("endData", 20, lambda d: True, since=t1 - 0.2)
    out["won"] = bool(end and end[1].get("winner") == "white")
    time.sleep(2)
    r = s.get(f"{play}/play-link/after/{full}", headers={"Accept": "application/json", "Accept-Language": "id"})
    p = r.json() if r.ok else {}
    out["after"] = {"kind": p.get("kind"), "again": (p.get("again") or {}).get("text"), "href": (p.get("again") or {}).get("href")}
    r = s.get(f"{site}/finish/next?after={code}", allow_redirects=False)
    out["next"] = r.headers.get("Location", "")
    sock.alive = False
    print(json.dumps(out))


if __name__ == "__main__":
    main()
