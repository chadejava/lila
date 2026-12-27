#!/usr/bin/env python3
"""M-245 "Can you finish it?" with two opponents, as a GUEST (run on Bima with the seed venv: requests,
websocket-client, python-chess; m244_finish_test.py next to it).

python m245_finish_test.py <site> <play> <mate-in-2 code> <quiet> <mate>
e.g. python m245_finish_test.py https://web.chess.men https://dev.chess.men xfzwqz7b b1c1 c1c8

A. at your level: win -> the after page offers perfect defense and "One more"
B. perfect defense on the same position (the after page's button): win -> "One more" and "A harder one"; harder = a
   position one step up
C. a collection position against perfect defense, one move then resign -> "Try again" keeps perfect defense, the page
   preselects it and offers "Another position" (an easier one)
Prints one JSON line per part and the browser's cm_play cookie (for the sign-in test on YUDIS). No accounts, no secrets.
"""
import json
import random
import re
import string
import sys
import time

import chess
import requests

from m244_finish_test import UA, Sock


def enter(s, play, loc):
    full = loc.rsplit("/", 1)[1]
    s.get(f"{play}/play-link/enter/{full}", allow_redirects=False)
    return full


def sock_for(s, play, full):
    cookies = s.cookies.get_dict(domain=play.split("//")[1]) or s.cookies.get_dict()
    return Sock(play.replace("https://", "wss://") + f"/play/{full}/v6?sri=" +
                "".join(random.choice(string.ascii_letters) for _ in range(12)), play, cookies)


def play_mate(s, play, full, quiet, mate):
    sock = sock_for(s, play, full)
    time.sleep(1.5)
    t0 = time.time()
    sock.send("move", {"u": quiet})
    ai = sock.wait("move", 120, lambda d: d.get("uci") != quiet and d.get("ply", 0) >= 2, since=t0)
    sock.send("move", {"u": mate})
    end = sock.wait("endData", 20, lambda d: True, since=time.time() - 0.2)
    sock.alive = False
    return (ai[1].get("uci") if ai else None), bool(end and end[1].get("winner"))


def after_json(s, play, full):
    time.sleep(2)
    r = s.get(f"{play}/play-link/after/{full}", headers={"Accept": "application/json", "Accept-Language": "id"})
    p = r.json() if r.ok else {}
    return (p.get("again") or {}).get("text"), (p.get("again") or {}).get("href", "")


def texts(html):
    return [t for t in ("Main melawan pertahanan sempurna", "Satu lagi", "Yang lebih sulit", "Coba lagi", "Posisi lain",
                        "Bagus sekali.", "Anda menyelesaikannya melawan pertahanan sempurna.", "Belum selesai kali ini.",
                        "Masuk untuk menyimpan permainan ini") if t in html]


def main():
    site, play, code, quiet, mate = [a.rstrip("/") for a in sys.argv[1:6]]
    s = requests.Session()
    s.headers.update({"User-Agent": UA})
    post = {"Origin": site}

    # A. at your level
    r = s.post(f"{site}/finish/{code}?lang=id", data={"action": "play", "vs": "level"}, headers=post, allow_redirects=False)
    full = enter(s, play, r.headers.get("Location", ""))
    ai, won = play_mate(s, play, full, quiet, mate)
    text, href = after_json(s, play, full)
    page = s.get(href + "&lang=id").text if href.startswith(site) else ""
    print(json.dumps({"A": {"game": full[:8], "ai": ai, "won": won, "panel": text, "href": href.replace(site, ""),
                            "page": texts(page)}}, ensure_ascii=False))

    # B. perfect defense on the same position, from the after page's button
    r = s.post(href + "&lang=id", data={"action": "play", "vs": "defense"}, headers=post, allow_redirects=False)
    loc = r.headers.get("Location", "")
    if "/play-link/enter/" not in loc:
        print(json.dumps({"B": {"start": False, "status": r.status_code, "location": loc}}))
        return
    full = enter(s, play, loc)
    ai, won = play_mate(s, play, full, quiet, mate)
    text, href = after_json(s, play, full)
    page = s.get(href + "&lang=id").text if href.startswith(site) else ""
    harder = s.get(f"{site}/finish/next?after={code}&mode=harder", allow_redirects=False).headers.get("Location", "")
    print(json.dumps({"B": {"game": full[:8], "ai": ai, "won": won, "panel": text, "page": texts(page), "harder": harder}},
                     ensure_ascii=False))

    # C. a collection position, perfect defense, one move then resign
    start = s.get(f"{site}/finish/next?mode=start", allow_redirects=False).headers.get("Location", "")
    c2 = start.rsplit("/", 1)[-1]
    r = s.post(f"{site}/finish/{c2}?lang=id", data={"action": "play", "vs": "defense"}, headers=post, allow_redirects=False)
    full = enter(s, play, r.headers.get("Location", ""))
    game = s.get(f"{play}/{full}", headers={"Accept": "text/html"}).text
    m = re.search(r'"fen":"([^"]+)"', game)
    board = chess.Board(m.group(1)) if m else None
    sock = sock_for(s, play, full)
    time.sleep(1.5)
    t0 = time.time()
    first = next(iter(board.legal_moves)).uci() if board else ""
    sock.send("move", {"u": first})
    ai = sock.wait("move", 120, lambda d: d.get("uci") != first and d.get("ply", 0) >= 2, since=t0)
    time.sleep(1)
    sock.send("resign")
    end = sock.wait("endData", 20, lambda d: True, since=time.time() - 0.2)
    sock.alive = False
    text, href = after_json(s, play, full)
    page = s.get(href + "&lang=id").text if href.startswith(site) else ""
    checked = re.search(r'value="defense" checked', page) is not None
    easier = s.get(f"{site}/finish/next?after={c2}&mode=easier", allow_redirects=False).headers.get("Location", "")
    print(json.dumps({"C": {"start": c2, "game": full[:8], "ai": ai[1].get("uci") if ai else None, "over": bool(end),
                            "panel": text, "href": href.replace(site, ""), "defenseChecked": checked, "page": texts(page),
                            "easier": easier}}, ensure_ascii=False))
    print("cm_play", s.cookies.get("cm_play", domain=site.split("//")[1]) or s.cookies.get("cm_play"))


if __name__ == "__main__":
    main()
