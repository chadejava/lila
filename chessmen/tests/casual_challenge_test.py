"""chessmen: casual-only challenges and rematches (TASK #005 phase 2a).

Rule: a game where a player picks the opponent (challenge by name, link/QR code, API, open challenge, bulk
pairing, rematch) is always casual; only automatically paired games change ratings. This test plays real games on
dev between two seeded users and compares their ratings in MongoDB (rating, deviation, volatility, rated game
count, rating history) before and after each game.

Usage (on the dev server; passwords stay there, mongosh reads the database):
  venv/bin/python casual_challenge_test.py https://dev.chess.men <seed-passwords-file> <userA> <userB>
Pick two users with close rapid ratings (boris, luis), so automatic pairing finds them quickly.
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

BASE, PWFILE, USER_A, USER_B = sys.argv[1:5]
A_ID, B_ID = USER_A.lower(), USER_B.lower()
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
password = dict(
    line.strip().split("=", 1) for line in open(PWFILE) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
UA = "Mozilla/5.0 chessmen-casual-challenge-test"
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  ({detail})" if detail else ""), flush=True)


def mongo(js):
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    return json.loads(out.strip().splitlines()[-1])


def snapshot():
    """Rating state of both users: perfs (rating, deviation, volatility, game count, recent) and history."""
    js = ("print(JSON.stringify({perf: db.user_perf.find({_id:{$in:%s}}).toArray(), "
          "hist: db.history4.find({_id:{$in:%s}}).toArray(), "
          "count: db.user4.find({_id:{$in:%s}},{count:1}).toArray()}))") % ((json.dumps([A_ID, B_ID]),) * 3)
    return mongo(js)


def perf_only(s):
    return json.dumps({"perf": s["perf"], "hist": s["hist"]}, sort_keys=True)


def rated_counts(s):
    return {d["_id"]: (d.get("count") or {}).get("rated") for d in s["count"]}


def game(gid):
    seen.add(gid)
    return mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{ra:1,us:1,s:1,t:1})))" % json.dumps(gid))


def challenge_doc(cid):
    return mongo("print(JSON.stringify(db.challenge.findOne({_id:%s})))" % json.dumps(cid))


seen = set()  # games this test already made, never taken for a new one


def newest_game_between(after_ms):
    js = ("print(JSON.stringify(db.game5.find({us:{$all:%s}, ca:{$gte:new Date(%d)}, _id:{$nin:%s}},"
          "{_id:1,ra:1,us:1}).sort({ca:-1}).limit(1).toArray()))") % (
        json.dumps([A_ID, B_ID]), after_ms, json.dumps(sorted(seen)))
    r = mongo(js)
    return r[0] if r else None


# ---------- sessions and tokens ----------


def login(user):
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    assert r.ok, f"login {user}: {r.status_code}"
    return s


def guest():
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    s.get(f"{BASE}/")
    return s


def token(sess):
    sess.post(f"{BASE}/account/oauth/token/create",
              data={"description": "chessmen casual challenge test",
                    "scopes[]": ["board:play", "challenge:read", "challenge:write", "challenge:bulk"]})
    m = re.search(r"(lip_[A-Za-z0-9]+)", sess.get(f"{BASE}/account/oauth/token").text)
    return m.group(1) if m else None


def delete_tokens(sess):
    page = sess.get(f"{BASE}/account/oauth/token").text
    for tid in set(re.findall(r"/account/oauth/token/([^/\"]+)/delete", page)):
        sess.post(f"{BASE}/account/oauth/token/{tid}/delete")


def bearer(t):
    return {"Authorization": f"Bearer {t}", "User-Agent": UA}


a, b = login(USER_A), login(USER_B)
ta, tb = token(a), token(b)
tok = {A_ID: ta, B_ID: tb}
sess = {A_ID: a, B_ID: b}
print("tokens:", bool(ta), bool(tb), flush=True)


def play_and_resign(gid):
    """Six moves each through the Board API, then black resigns. At least 10 plies: lila marks a shorter rated
    game as "boosted" and then allows no rematch (upstream rule)."""
    g = game(gid)
    white, black = g["us"][0], g["us"][1]
    line = "e2e4 e7e5 g1f3 b8c6 f1c4 f8c5 c2c3 g8f6 d2d3 d7d6 e1g1 e8g8".split()
    for i, uci in enumerate(line):
        t = tok[white] if i % 2 == 0 else tok[black]
        r = requests.post(f"{BASE}/api/board/game/{gid}/move/{uci}", headers=bearer(t))
        if not r.ok:
            print("  move", uci, r.status_code, r.text[:120], flush=True)
        time.sleep(0.4)
    requests.post(f"{BASE}/api/board/game/{gid}/resign", headers=bearer(tok[black]))
    time.sleep(1.5)
    return game(gid)


def casual_game_test(name, gid):
    before = snapshot()
    g = game(gid)
    check(f"{name}: game is casual", g is not None and not g.get("ra"), f"game {gid}, ra={g and g.get('ra')}")
    g = play_and_resign(gid)
    finished = g and g.get("s", 0) >= 30
    after = snapshot()
    check(f"{name}: game finished", bool(finished), f"status {g and g.get('s')}")
    check(f"{name}: ratings, deviation, volatility, history unchanged", perf_only(before) == perf_only(after))
    check(f"{name}: rated game counts unchanged", rated_counts(before) == rated_counts(after),
          f"{rated_counts(before)} -> {rated_counts(after)}")


# ---------- 1. member vs member, challenge by name through the API, asking for rated ----------
r = requests.post(f"{BASE}/api/challenge/{USER_B}", headers=bearer(ta),
                  data={"clock.limit": 600, "clock.increment": 5, "rated": "true", "color": "white"}).json()
cid = r.get("id")
check("API challenge by name: answer says casual", r.get("rated") is False, f"rated={r.get('rated')}")
requests.post(f"{BASE}/api/challenge/{cid}/accept", headers=bearer(tb))
time.sleep(1)
casual_game_test("API challenge by name", cid)

# ---------- 2. open challenge (the link / QR code), asking for rated ----------
r = requests.post(f"{BASE}/api/challenge/open", headers={"User-Agent": UA},
                  data={"clock.limit": 600, "clock.increment": 5, "rated": "true"}).json()
oid = r.get("id")
check("open challenge (link, QR code): answer says casual", r.get("rated") is False, f"rated={r.get('rated')}")
link = a.get(f"{BASE}/{oid}")
check("open challenge link opens", link.status_code == 200, f"HTTP {link.status_code}")
a.post(f"{BASE}/challenge/{oid}/accept?color=white", allow_redirects=False)
b.post(f"{BASE}/challenge/{oid}/accept?color=black", allow_redirects=False)
time.sleep(1)
casual_game_test("open challenge", oid)

# ---------- 3. a challenge that was stored as rated before the rule (pending), then accepted ----------
r = requests.post(f"{BASE}/api/challenge/{USER_B}", headers=bearer(ta),
                  data={"clock.limit": 600, "clock.increment": 5, "color": "white"}).json()
pid = r.get("id")
mongo("db.challenge.updateOne({_id:%s},{$set:{rated:true}}); print(JSON.stringify(1))" % json.dumps(pid))
doc = challenge_doc(pid)
check("pending challenge set to rated in the database (as before the rule)", bool(doc and doc.get("rated")))
requests.post(f"{BASE}/api/challenge/{pid}/accept", headers=bearer(tb))
time.sleep(1)
casual_game_test("pending rated challenge", pid)

# ---------- 4. the "Play with a friend" form, as a member asking for rated; a guest accepts ----------
r = a.post(f"{BASE}/setup/friend", allow_redirects=False,
           data={"variant": 1, "timeMode": 1, "time": 10, "increment": 5, "days": 2, "mode": 1,
                 "color": "random"})
fid = (r.headers.get("Location") or "").strip("/").split("/")[-1] or (r.json().get("challenge", {}).get("id")
                                                                          if "json" in r.headers.get("Content-Type", "") else "")
check("friend form (member): challenge created", bool(fid), f"HTTP {r.status_code}, id {fid}")
doc = challenge_doc(fid) if fid else None
check("friend form (member) asking for rated: stored casual", bool(doc) and not doc.get("rated"),
      f"rated={doc and doc.get('rated')}")
gs = guest()
gs.post(f"{BASE}/challenge/{fid}/accept", allow_redirects=False)
time.sleep(1)
g = game(fid)
check("guest accepts a member's challenge: game is casual", g is not None and not g.get("ra"),
      f"game {fid}, ra={g and g.get('ra')}")
requests.post(f"{BASE}/api/board/game/{fid}/abort", headers=bearer(ta))

# ---------- 5. guest vs guest ----------
g1, g2 = guest(), guest()
r = g1.post(f"{BASE}/setup/friend", allow_redirects=False,
            data={"variant": 1, "timeMode": 1, "time": 10, "increment": 5, "days": 2, "mode": 1, "color": "random"})
check("guest asking for rated in the friend form: refused", r.status_code == 400, f"HTTP {r.status_code}")
r = g1.post(f"{BASE}/setup/friend", allow_redirects=False,
            data={"variant": 1, "timeMode": 1, "time": 10, "increment": 5, "days": 2, "mode": 0, "color": "random"})
gid = (r.headers.get("Location") or "").strip("/").split("/")[-1]
g2.post(f"{BASE}/challenge/{gid}/accept", allow_redirects=False)
time.sleep(1)
g = game(gid) if gid else None
check("guest vs guest: game is casual", g is not None and not g.get("ra"), f"game {gid}, ra={g and g.get('ra')}")

# ---------- 6. bulk pairing (coaches later), asking for rated ----------
r = requests.post(f"{BASE}/api/bulk-pairing", headers=bearer(ta),
                  data={"players": f"{ta}:{tb}", "clock.limit": 600, "clock.increment": 5, "rated": "true",
                        "startClocksAt": int(time.time() * 1000) + 3_600_000})
bulk = r.json() if r.headers.get("Content-Type", "").startswith("application/json") else {}
bgid = (bulk.get("games") or [{}])[0].get("id")
check("bulk pairing: created", bool(bgid), f"HTTP {r.status_code} {r.text[:100] if not bgid else ''}")
if bgid:
    g = game(bgid)
    check("bulk pairing asking for rated: game is casual", g is not None and not g.get("ra"), f"ra={g and g.get('ra')}")
    requests.post(f"{BASE}/api/board/game/{bgid}/abort", headers=bearer(ta))
    requests.delete(f"{BASE}/api/bulk-pairing/{bulk.get('id')}", headers=bearer(ta))

# ---------- 7. automatic pairing (rated seek, taken by the 10+5 pool): ratings DO change ----------


def end_open_games():
    """lila refuses a seek while a player still has a game going (e.g. the one with the guest)."""
    for t in (ta, tb):
        playing = requests.get(f"{BASE}/api/account/playing", headers=bearer(t)).json().get("nowPlaying", [])
        for p in playing:
            gid_ = p.get("gameId")
            r = requests.post(f"{BASE}/api/board/game/{gid_}/abort", headers=bearer(t))
            if not r.ok:
                requests.post(f"{BASE}/api/board/game/{gid_}/resign", headers=bearer(t))
    time.sleep(1)


end_open_games()
before = snapshot()
t0 = int(time.time() * 1000) - 2000


def seek(t):
    try:
        r = requests.post(f"{BASE}/api/board/seek", headers=bearer(t), timeout=120, stream=True,
                          data={"rated": "true", "time": 10, "increment": 5, "color": "random"})
        if not r.ok:
            print("  seek refused:", r.status_code, r.text[:120], flush=True)
            return
        for _ in r.iter_lines():  # the seek stays open until paired
            pass
    except requests.exceptions.RequestException:
        pass


threads = [threading.Thread(target=seek, args=(t,)) for t in (ta, tb)]
for t in threads:
    t.start()
pool_game = None
for _ in range(60):
    time.sleep(2)
    pool_game = newest_game_between(t0)
    if pool_game:
        break
for t in threads:
    t.join(timeout=1)
check("automatic pairing: the two users were paired", bool(pool_game), f"game {pool_game and pool_game['_id']}")
if pool_game:
    pgid = pool_game["_id"]
    check("automatic pairing: game is rated", bool(pool_game.get("ra")))
    g = play_and_resign(pgid)
    after = snapshot()
    check("automatic pairing: ratings changed after the finished game", perf_only(before) != perf_only(after))
    rb, ra_ = rated_counts(before), rated_counts(after)
    check("automatic pairing: rated game counts went up by one",
          all((ra_[u] or 0) == (rb[u] or 0) + 1 for u in (A_ID, B_ID)), f"{rb} -> {ra_}")

    # ---------- 8. two rematches in a row after the rated game ----------
    def full_id(user, gid):
        """The player's private game link (game id + per-game player id), from the database: a finished
        game's page shows players as spectators, without that id."""
        g = mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{is:1,us:1})))" % json.dumps(gid))
        i = g["us"].index(user)
        return gid + g["is"][i * 4:(i + 1) * 4]

    def rematch(gid):
        socks = []
        for u in (A_ID, B_ID):
            fid_ = full_id(u, gid)
            hdr = [f"User-Agent: {UA}", f"Origin: {BASE}",
                   "Cookie: " + "; ".join(f"{k}={v}" for k, v in sess[u].cookies.get_dict().items())]
            socks.append(websocket.create_connection(f"{WS}/play/{fid_}/v6?sri=casual{u[:6]}", header=hdr, timeout=20))  # connect limit: reaching dev through Cloudflare can take up to 8 s (see waiting_test.py ws_connect)
        start = int(time.time() * 1000) - 1000
        for s in socks:
            s.send(json.dumps({"t": "rematch-yes"}))
            time.sleep(0.5)
        nxt = None
        for _ in range(15):
            time.sleep(1)
            nxt = newest_game_between(start)
            if nxt and nxt["_id"] != gid:
                break
        for s in socks:
            s.close()
        return nxt

    prev = pgid
    for i in (1, 2):
        nxt = rematch(prev)
        check(f"rematch {i}: created", bool(nxt and nxt["_id"] != prev), f"game {nxt and nxt['_id']}")
        if not (nxt and nxt["_id"] != prev):
            break
        casual_game_test(f"rematch {i}", nxt["_id"])
        prev = nxt["_id"]
    g = game(pgid)
    check("original rated game keeps its result and stays rated", bool(g.get("ra")) and g.get("s", 0) >= 30,
          f"ra={g.get('ra')}, status {g.get('s')}")

delete_tokens(a)
delete_tokens(b)
fails = [r for r in results if not r[1]]
print(f"\n{len(results) - len(fails)} passed, {len(fails)} failed")
sys.exit(1 if fails else 0)
