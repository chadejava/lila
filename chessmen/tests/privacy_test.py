"""chessmen: privacy test for the anonymous playground (docs/PRIVACY_PLAN.md).

Two registered test users play one game (via an open challenge link); checks that neither sees
the other's identity, that a third visitor cannot open the running game, that identity APIs are
blocked, and that the finished game replay is public but anonymous.

Usage (on the dev server, passwords stay there):
  python privacy_test.py https://dev.chess.men <seed-passwords-file> <userA> <userB>
Needs: requests.
"""
import json
import re
import sys

import requests

BASE, PWFILE, USER_A, USER_B = sys.argv[1:5]
password = dict(
    line.strip().split("=", 1) for line in open(PWFILE) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]

results = []


def check(name, ok, detail=""):
    results.append(ok)
    print(("PASS " if ok else "FAIL ") + name + (f"  ({detail})" if detail and not ok else ""))


def login(user):
    s = requests.Session()
    # Origin header: lila's CSRF check refuses form posts without it (browsers send it)
    s.headers.update({"User-Agent": "Mozilla/5.0 chessmen-privacy-test", "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    check(f"login {user}", r.ok, f"{r.status_code} {r.text[:120]}")
    return s


a, b = login(USER_A), login(USER_B)
anon = requests.Session()
anon.headers["User-Agent"] = "Mozilla/5.0 chessmen-privacy-test"

# open challenge, then A takes white and B takes black
ch = anon.post(f"{BASE}/api/challenge/open", data={"clock.limit": 600, "clock.increment": 0}).json()
game_id = ch["id"]
check("open challenge created", bool(game_id))
ra = a.post(f"{BASE}/challenge/{game_id}/accept?color=white", allow_redirects=False)
rb = b.post(f"{BASE}/challenge/{game_id}/accept?color=black", allow_redirects=False)
check("both players accepted", ra.status_code == 303 and rb.status_code == 303, f"{ra.status_code} {rb.status_code}")

page_a = a.get(f"{BASE}/game/{game_id}").text
page_b = b.get(f"{BASE}/game/{game_id}/black").text
check("A sees the game as a player", '"player":' in page_a and '"opponent":' in page_a, page_a[:200])
check("B sees the game as a player", '"player":' in page_b and '"opponent":' in page_b, page_b[:200])
check("A's page does not contain B's username", USER_B.lower() not in page_a.lower())
check("B's page does not contain A's username", USER_A.lower() not in page_b.lower())
check("no rating fields in A's page data", '"rating"' not in page_a and '"ratingDiff"' not in page_a)
aliases = re.findall(r'"name":"([A-Z][a-z]+ [A-Z][a-z]+)"', page_a)
check("aliases present in A's page", len(set(aliases)) >= 1, str(aliases[:4]))
print("   aliases seen by A:", sorted(set(aliases)))

r = anon.get(f"{BASE}/game/{game_id}")
check("third visitor cannot open the running game", r.status_code == 404, str(r.status_code))
r = anon.get(f"{BASE}/game/export/{game_id}")
check("running game export blocked", r.status_code == 404, str(r.status_code))
r = anon.get(f"{BASE}/export/gif/thumbnail/{game_id}.gif")
check("running game thumbnail blocked", r.status_code == 404, str(r.status_code))


def watch_socket_status(gid):
    """Status of a spectator WebSocket handshake to lila-ws (101 = accepted)."""
    try:
        r = requests.get(f"{BASE}/watch/{gid}/white/v6?sri=privacytest", stream=True, timeout=(20, 5), headers={
            "Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
            "Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ==", "Origin": BASE,
            "User-Agent": "Mozilla/5.0 chessmen-privacy-test"})
        code = r.status_code
        r.close()
        return code
    except requests.exceptions.RequestException as e:
        return str(e)[:60]


code = watch_socket_status(game_id)
check("spectator socket refused on running game", code == 404, str(code))
for path in (f"/api/user/{USER_A}", "/api/users/status?ids=" + USER_A, f"/api/games/user/{USER_A}",
             f"/api/crosstable/{USER_A}/{USER_B}", f"/api/game/{game_id}", f"/api/stream/game/{game_id}",
             f"/@/{USER_A}"):
    r = anon.get(BASE + path, allow_redirects=False)
    check(f"blocked {path.split('?')[0]}", r.status_code in (303, 404), str(r.status_code))

# Play two moves each and resign through the Board API (temporary personal tokens), then the replay
# must be public and anonymous


def token(sess):
    sess.post(f"{BASE}/account/oauth/token/create",
              data={"description": "chessmen privacy test", "scopes[]": "board:play"})
    m = re.search(r"(lip_[A-Za-z0-9]+)", sess.get(f"{BASE}/account/oauth/token").text)
    return m.group(1) if m else None


def delete_tokens(sess):
    page = sess.get(f"{BASE}/account/oauth/token").text
    for tid in set(re.findall(r"/account/oauth/token/([^/\"]+)/delete", page)):
        sess.post(f"{BASE}/account/oauth/token/{tid}/delete")


ta, tb = token(a), token(b)
check("board tokens created", bool(ta and tb))
for tok, uci in ((ta, "e2e4"), (tb, "e7e5"), (ta, "g1f3"), (tb, "b8c6")):
    r = requests.post(f"{BASE}/api/board/game/{game_id}/move/{uci}", headers={"Authorization": f"Bearer {tok}"})
    check(f"move {uci}", r.ok, f"{r.status_code} {r.text[:100]}")
r = requests.post(f"{BASE}/api/board/game/{game_id}/resign", headers={"Authorization": f"Bearer {ta}"})
check("A resigned", r.ok, f"{r.status_code} {r.text[:100]}")
delete_tokens(a)
delete_tokens(b)

code = watch_socket_status(game_id)
check("spectator socket allowed after the game", code == 101, str(code))
r = anon.get(f"{BASE}/game/{game_id}")
check("finished game replay is public", r.status_code == 200, str(r.status_code))
check("replay shows no usernames",
      USER_A.lower() not in r.text.lower() and USER_B.lower() not in r.text.lower())
pgn = anon.get(f"{BASE}/game/export/{game_id}").text
check("PGN has no usernames or Elo",
      USER_A.lower() not in pgn.lower() and USER_B.lower() not in pgn.lower() and "Elo" not in pgn, pgn[:300])
print("   PGN players:", re.findall(r'\[(White|Black) "([^"]*)"\]', pgn))

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
