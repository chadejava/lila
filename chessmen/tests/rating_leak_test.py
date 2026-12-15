"""chessmen: rating leak test (TASK #005 phase 0).

Rule: numerical player ratings never reach a browser or a player's API client: not the opponent's, not the
player's own. This test signs in as two seeded users, plays a rated game between them, and searches every
reachable page, API answer, PGN, game replay and WebSocket message for:
  - rating keys ("rating", "ratingDiff", "perfs", "prov", "provisional", "...Elo"), and
  - the users' actual rating numbers, read from MongoDB (their perfs), as whole numbers.
Number hits are printed with context, because a number can also appear for other reasons (a clock, an id).

Usage (on the dev server; passwords stay there, mongosh reads the ratings):
  venv/bin/python rating_leak_test.py https://dev.chess.men <seed-passwords-file> <userA> <userB> <lila conf/routes>
Needs: requests, websocket-client.
"""
import json
import re
import subprocess
import sys
import threading
import time

import requests
import websocket

BASE, PWFILE, USER_A, USER_B, ROUTES = sys.argv[1:6]
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
password = dict(
    line.strip().split("=", 1) for line in open(PWFILE) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
UA = "Mozilla/5.0 chessmen-rating-leak-test"

# ---------- the users' rating numbers (server side, MongoDB) ----------


def ratings(user):
    js = ("const p=db.user_perf.findOne({_id:%s}); const o=[]; for (const k in p) if (p[k] && p[k].gl) "
          "o.push(Math.floor(p[k].gl.r), Math.round(p[k].gl.r)); print(JSON.stringify(o))") % json.dumps(user.lower())
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    return {n for n in json.loads(out.strip().splitlines()[-1]) if n >= 100}


NUMBERS = ratings(USER_A) | ratings(USER_B)
KEY_RE = re.compile(r'"(rating|ratingDiff|ratingMap|rd|prov|provisional|ratingRange|[A-Za-z]*Elo)"\s*:')
NUM_RE = re.compile(r"(?<![\w.#/%-])(" + "|".join(str(n) for n in sorted(NUMBERS)) + r")(?![\w%])")
findings = []


def scan(where, text):
    if not text:
        return
    for m in KEY_RE.finditer(text):
        findings.append(("KEY", where, text[max(0, m.start() - 60): m.end() + 40].replace("\n", " ")))
    for m in NUM_RE.finditer(text):
        ctx = text[max(0, m.start() - 50): m.end() + 30].replace("\n", " ")
        # ignore asset hashes, svg paths, css and timestamps
        if re.search(r"(\.js|\.css|\.svg|\.png|\.woff|viewBox|d=\"|path|@media|px|ms\b|\d{10})", ctx):
            continue
        findings.append(("NUMBER " + m.group(1), where, ctx))


# ---------- sessions ----------


def login(user):
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    assert r.ok, f"login {user}: {r.status_code}"
    return s


def token(sess):
    sess.post(f"{BASE}/account/oauth/token/create",
              data={"description": "chessmen rating leak test", "scopes[]": ["board:play", "challenge:read"]})
    m = re.search(r"(lip_[A-Za-z0-9]+)", sess.get(f"{BASE}/account/oauth/token").text)
    return m.group(1) if m else None


def delete_tokens(sess):
    page = sess.get(f"{BASE}/account/oauth/token").text
    for tid in set(re.findall(r"/account/oauth/token/([^/\"]+)/delete", page)):
        sess.post(f"{BASE}/account/oauth/token/{tid}/delete")


def get(sess, path, where=None, accept=None, timeout=8, stream=False, headers=None):
    h = dict(headers or {})
    if accept:
        h["Accept"] = accept
    try:
        if stream:   # ndjson streams: read for a few seconds
            r = sess.get(BASE + path, headers=h, stream=True, timeout=(20, timeout))  # connect limit: reaching dev through Cloudflare can take up to 8 s (see waiting_test.py ws_connect)
            buf, t0 = b"", time.time()
            for chunk in r.iter_content(1024):
                buf += chunk
                if time.time() - t0 > 4 or len(buf) > 200_000:
                    break
            r.close()
            text = buf.decode("utf-8", "replace")
        else:
            r = sess.get(BASE + path, headers=h, timeout=(20, timeout), allow_redirects=False)
            if r.is_redirect and r.headers.get("Location", "").startswith("/"):   # follow only inside the site
                r = sess.get(BASE + r.headers["Location"], headers=h, timeout=(20, timeout), allow_redirects=False)
            text = r.text
        scan(where or path, text)
        return r.status_code, text
    except requests.exceptions.RequestException as e:
        return str(e)[:40], ""


def socket_log(path, cookies, seconds, label, out):
    """Collect every message of a lila-ws socket for `seconds`."""
    hdr = [f"User-Agent: {UA}", f"Origin: {BASE}",
           "Cookie: " + "; ".join(f"{k}={v}" for k, v in cookies.items())]
    try:
        ws = websocket.create_connection(WS + path, header=hdr, timeout=20)  # connect limit: reaching dev through Cloudflare can take up to 8 s (see waiting_test.py ws_connect)
        ws.settimeout(3)
    except Exception as e:
        out.append((label, "CONNECT FAILED " + str(e)[:80]))
        return
    t0 = time.time()
    while time.time() - t0 < seconds:
        try:
            ws.send("null")   # ping
            msg = ws.recv()
            out.append((label, msg))
        except websocket.WebSocketTimeoutException:
            continue
        except Exception as e:
            out.append((label, "CLOSED " + str(e)[:60]))
            break
    ws.close()


a, b = login(USER_A), login(USER_B)
ta, tb = token(a), token(b)
bearer = lambda t: {"Authorization": f"Bearer {t}"}   # noqa: E731
print("numbers searched:", len(NUMBERS), " tokens:", bool(ta), bool(tb))

# ---------- a rated game between A and B, watched over the sockets ----------

ch = requests.post(f"{BASE}/api/challenge/open", headers={"User-Agent": UA},
                   data={"clock.limit": 600, "clock.increment": 5, "rated": "true"}).json()
gid = ch.get("id")
ra = a.post(f"{BASE}/challenge/{gid}/accept?color=white", allow_redirects=False)
b.post(f"{BASE}/challenge/{gid}/accept?color=black", allow_redirects=False)
m = re.search(r'"player":\{"color":"white"[^}]*?"id":"(\w{4})"', a.get(f"{BASE}/game/{gid}").text)
full_a = gid + m.group(1) if m else None
print("game", gid, "rated" if ch.get("rated") else "casual", "fullId", full_a)

msgs = []
threads = [
    threading.Thread(target=socket_log, args=(f"/play/{full_a}/v6?sri=leaktestA", a.cookies.get_dict(), 14, "round socket A", msgs)),
    threading.Thread(target=socket_log, args=("/lobby/socket/v5?sri=leaktestL", a.cookies.get_dict(), 14, "lobby socket A", msgs)),
]
for t in threads:
    t.start()
time.sleep(2)
stream_texts = {}


def read_stream(path, tok, label):
    st, text = get(requests.Session(), path, where=label, stream=True, headers=bearer(tok))
    stream_texts[label] = (st, text[:3000])


st_threads = [threading.Thread(target=read_stream, args=(f"/api/board/game/stream/{gid}", ta, "board stream A")),
              threading.Thread(target=read_stream, args=("/api/stream/event", ta, "event stream A"))]
for t in st_threads:
    t.start()
for tok, uci in ((ta, "e2e4"), (tb, "e7e5"), (ta, "g1f3"), (tb, "b8c6")):
    requests.post(f"{BASE}/api/board/game/{gid}/move/{uci}", headers=bearer(tok))
    time.sleep(0.5)
time.sleep(1)
requests.post(f"{BASE}/api/board/game/{gid}/resign", headers=bearer(tb))
for t in threads + st_threads:
    t.join()
for label, msg in msgs:
    scan(label, msg)
# the opponent's account must not appear in what A receives during the game
for label, text in [(l, m) for l, m in msgs] + [(k, v[1]) for k, v in stream_texts.items()]:
    if re.search(r"\b" + re.escape(USER_B) + r"\b", text, re.I):
        findings.append(("OPPONENT", label, text[:160]))
print("socket messages:", {l: sum(1 for x in msgs if x[0] == l) for l in {x[0] for x in msgs}}, [m for l, m in msgs if m.startswith(("CONNECT", "CLOSED"))][:3], " streams:", {k: v[0] for k, v in stream_texts.items()})

# ---------- game pages, replay, exports (as A, as B, and as a stranger) ----------

anon = requests.Session()
anon.headers["User-Agent"] = UA
for sess, who in ((a, "A"), (b, "B"), (anon, "stranger")):
    for path in (f"/{gid}", f"/{gid}/white", f"/{gid}/black", f"/game/export/{gid}", f"/game/export/{gid}.pgn"):
        get(sess, path, where=f"{who} {path}")
    get(sess, f"/game/export/{gid}", where=f"{who} json export", accept="application/json")
r = requests.post(f"{BASE}/api/games/export/_ids", data=gid, headers={"User-Agent": UA, "Accept": "application/x-ndjson"})
scan("POST /api/games/export/_ids", r.text)
if full_a:
    get(a, f"/{full_a}", where="A player page (finished)")

# ---------- own account APIs with the token ----------

for path in ("/api/account", "/api/account/playing", "/api/account/preferences", "/api/challenge",
             f"/api/user/{USER_A}", "/api/games/user/" + USER_A):
    get(requests.Session(), path, where="token " + path, headers=bearer(ta), accept="application/json")

# ---------- every GET route, as A (params filled with this game and user) ----------

subst = {"gameId": gid, "id": gid, "fullId": full_a or gid, "username": USER_A, "name": USER_A, "user": USER_A,
         "color": "white", "userId": USER_A.lower()}
skip = re.compile(r"(logout|/stream/|/export/gif|/fishnet|/api/broadcast|/oauth|/tv/feed|\.(gif|png)\b)")
paths = set()
for line in open(ROUTES):
    m = re.match(r"GET\s+(\S+)\s", line)
    if not m:
        continue
    p = m.group(1)
    ok = True

    def rep(mm):
        global ok
        name = mm.group(1)
        if name in subst:
            return subst[name]
        ok = False
        return ""
    p = re.sub(r"\$(\w+)<[^>]*>", rep, p)
    p = re.sub(r":(\w+)", rep, p)
    if ok and "*" not in p and not skip.search(p):
        paths.add(p)
t0 = time.time()
status = {}
for p in sorted(paths):
    st, _ = get(a, p, where="A " + p, timeout=6)
    status[st] = status.get(st, 0) + 1
print("routes crawled:", len(paths), "statuses:", status, "seconds:", round(time.time() - t0))

delete_tokens(a)
delete_tokens(b)

# ---------- report ----------

seen = set()
keys = [f for f in findings if f[0] in ("KEY", "OPPONENT")]
nums = [f for f in findings if f[0] != "KEY"]
print(f"\nKEY findings: {len(keys)}   NUMBER findings: {len(nums)}")
for kind, where, ctx in keys + nums:
    k = (kind.split()[0], where, ctx[:70])
    if k in seen:
        continue
    seen.add(k)
    print(f"{kind:12} | {where[:60]:60} | {ctx}")
sys.exit(0 if not findings else 1)
