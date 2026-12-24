"""chessmen: M-159, no public spectator room on game pages (anonymous playground).

A finished game and a running game, seen as a player, as another member and as a guest: no spectator messages
(also not old ones) in the page, the page data or the APIs; nobody can write there (socket); "Notes" stay and
are private to their writer. Plants one old spectator message on the finished game and removes it at the end.

Usage (on the dev server, passwords stay there; needs requests and websocket-client):
  python spectator_room_test.py https://dev.chess.men <seed-passwords-file> <playerA> <playerB> <member> <finishedGameId>
"""
import json
import re
import subprocess
import sys
import time

import requests
import websocket

BASE, PWFILE, USER_A, USER_B, USER_C, DONE = sys.argv[1:7]
password = dict(
    line.strip().split("=", 1) for line in open(PWFILE) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
OLD = "M159OLDLINE"
NEW = "M159NEWLINE"
NOTE = "M159PRIVATENOTE"
UA = "Mozilla/5.0 chessmen-m159-test"
results = []


def check(name, ok, detail=""):
    results.append(ok)
    print(("PASS " if ok else "FAIL ") + name + (f"  ({detail})" if detail and not ok else ""), flush=True)


def mongo(js):
    return subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout.strip()


def login(user):
    s = requests.Session()
    s.headers.update({"User-Agent": UA, "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    check(f"login {user}", r.ok, f"{r.status_code}")
    return s


def chat_data(html):
    """The chat object in the page module data (None when the page has no chat)."""
    k = html.find('"chat":{')
    if k < 0:
        return None
    i = k + 7
    depth, j = 0, i
    while j < len(html):
        if html[j] == "{":
            depth += 1
        elif html[j] == "}":
            depth -= 1
            if depth == 0:
                break
        j += 1
    try:
        return json.loads(html[i:j + 1])
    except ValueError:
        return {"raw": html[i:j + 1][:200]}


def socket_talk(sess, gid, text):
    """As a spectator of game gid: open the watch socket and send a chat message."""
    cookie = "; ".join(f"{k}={v}" for k, v in sess.cookies.items())
    ws_url = BASE.replace("https://", "wss://").replace("http://", "ws://") + f"/watch/{gid}/white/v6?sri=m159test"
    try:
        w = websocket.create_connection(ws_url, header=[f"User-Agent: {UA}", f"Cookie: {cookie}"], origin=BASE, timeout=10)
    except Exception as e:
        return "no socket: " + str(e)[:60]
    w.send(json.dumps({"t": "talk", "d": text}))
    time.sleep(2)
    w.close()
    return "sent"


a, b, c = login(USER_A), login(USER_B), login(USER_C)
guest = requests.Session()
guest.headers["User-Agent"] = UA

# ---- the finished game: an old spectator message must stay unseen ----
mongo(f'db.chat.updateOne({{_id: "{DONE}/w"}}, {{$push: {{l: "{USER_C} {OLD}"}}}}, {{upsert: true}})')
check("an old spectator message is planted (test data)", OLD in mongo(f'JSON.stringify(db.chat.findOne({{_id: "{DONE}/w"}}))'))
for who, s in (("player", a), ("other member", c), ("guest", guest)):
    r = s.get(f"{BASE}/{DONE}")
    check(f"finished game opens for {who}", r.status_code == 200, str(r.status_code))
    check(f"{who}: the old spectator message is not in the page", OLD not in r.text)
    ch = chat_data(r.text)
    if who == "guest":
        check("guest: no chat box at all", ch is None, str(ch)[:120])
    else:
        ok = ch is not None and ch.get("kidMode") is True and ch.get("writeable") is False and ch.get("data", {}).get("lines") == [] and ch.get("noteId")
        check(f"{who}: only the private Notes tab (no messages, no writing)", bool(ok), str(ch)[:200])
    r = s.get(f"{BASE}/api/game/{DONE}/chat")
    check(f"{who}: /api/game/{{id}}/chat refused", r.status_code in (303, 404) and OLD not in r.text, str(r.status_code))
    r = s.get(f"{BASE}/{DONE}", headers={"Accept": "application/vnd.lichess.v6+json"})
    check(f"{who}: the game's JSON has no spectator messages", OLD not in r.text, str(r.status_code))
    r = s.get(f"{BASE}/game/export/{DONE}")
    check(f"{who}: the PGN export has no spectator messages", OLD not in r.text)

# writing: the socket ignores spectator messages
print("   socket:", socket_talk(c, DONE, NEW))
time.sleep(1)
check("a member cannot write in the spectator room (socket)", NEW not in mongo(f'JSON.stringify(db.chat.findOne({{_id: "{DONE}/w"}}))'))

# notes: private to the writer
a.post(f"{BASE}/game/{DONE}/note", data={"text": NOTE})
check("the player's note is saved", a.get(f"{BASE}/game/{DONE}/note").text == NOTE)
check("another member cannot read it", NOTE not in c.get(f"{BASE}/game/{DONE}/note").text)
r = guest.get(f"{BASE}/game/{DONE}/note", allow_redirects=False)
check("a guest cannot read it", NOTE not in r.text, str(r.status_code))
a.post(f"{BASE}/game/{DONE}/note", data={"text": ""})

# ---- a running game ----
ch = guest.post(f"{BASE}/api/challenge/open", data={"clock.limit": 600, "clock.increment": 0}).json()
gid = ch["id"]
ra = a.post(f"{BASE}/challenge/{gid}/accept?color=white", allow_redirects=False)
rb = b.post(f"{BASE}/challenge/{gid}/accept?color=black", allow_redirects=False)
check("a running game between two members", ra.status_code == 303 and rb.status_code == 303, f"{ra.status_code} {rb.status_code}")
r = a.get(f"{BASE}/{gid}")
pch = chat_data(r.text)
check("running game, player: no spectator room in the page", "spectatorRoom" not in r.text and (pch is None or pch.get("kidMode") or "Spectator" not in json.dumps(pch)), str(pch)[:150])
for who, s in (("other member", c), ("guest", guest)):
    r = s.get(f"{BASE}/{gid}")
    check(f"running game, {who}: 404", r.status_code == 404 and r.url.rstrip("/").split("/")[-1] in (gid, "white", "black"), f"{r.status_code} {r.url}")
    r = s.get(f"{BASE}/api/game/{gid}/chat")
    check(f"running game, {who}: chat API refused", r.status_code in (303, 404), str(r.status_code))
print("   socket on the running game:", socket_talk(c, gid, NEW))
check("running game: nothing written in its spectator room", NEW not in mongo(f'JSON.stringify(db.chat.findOne({{_id: "{gid}/w"}}))'))
# end it: abort before any move (Board API, a temporary personal token)
a.post(f"{BASE}/account/oauth/token/create", data={"description": "chessmen m159 test", "scopes[]": "board:play"})
tok = re.search(r"(lip_[A-Za-z0-9]+)", a.get(f"{BASE}/account/oauth/token").text)
if tok:
    requests.post(f"{BASE}/api/board/game/{gid}/abort", headers={"Authorization": f"Bearer {tok.group(1)}", "User-Agent": UA})
page = a.get(f"{BASE}/account/oauth/token").text
for tid in set(re.findall(r"/account/oauth/token/([^/\"]+)/delete", page)):
    a.post(f"{BASE}/account/oauth/token/{tid}/delete")
time.sleep(1)
st = mongo(f'db.game5.findOne({{_id: "{gid}"}}, {{s: 1}}).s')
check("the test game is ended (aborted)", st not in ("", "10", "20"), st)

# ---- clean up the planted message ----
mongo(f'db.chat.updateOne({{_id: "{DONE}/w"}}, {{$pull: {{l: "{USER_C} {OLD}"}}}})')
check("the planted message is removed again", OLD not in mongo(f'JSON.stringify(db.chat.findOne({{_id: "{DONE}/w"}}))'))

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
