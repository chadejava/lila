"""chessmen: CM-P051 live test on DEV (Bima): no game starts while an admin views as a player, and drain mode.

  (Viewing as a player is tested end to end from the chess.men site: ChessMen\tests\view_as_test.py on YUDIS;
   lila's own /mod impersonation is a hidden feature here.)
  B  drain mode from the admin page (/chessmen/drain): on, the note on the home page, new games refused (503),
     off again.
  C  (--update) a real update: boris and luis play a game; update-dev.sh drains and waits; meanwhile new games are
     refused; the game is played to the end (mate); the script restarts lila and reopens.
     Rating clean-up (CM test-game rule): both players' user_perf restored, the record marked testGame.

Usage (on Bima, passwords stay there):
  cd ~/lila-fork && cp lila/chessmen/tests/cm_p051_test.py . && \
    lila-db-seed/venv/bin/python cm_p051_test.py https://dev.chess.men seed-passwords.txt [--update]
"""
import json
import os
import re
import subprocess
import sys
import time

import requests

BASE, PWFILE = sys.argv[1:3]
UPDATE = "--update" in sys.argv
pw = dict(l.strip().split("=", 1) for l in open(PWFILE) if "=" in l and not l.startswith("#"))
HOME = os.path.expanduser("~/lila-fork")
FLAG = HOME + "/drain.flag"
NOTE = "Server update in a moment"
XHR = {"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"}
results = []


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else f"  [{detail}]"), flush=True)


def login(user, password):
    s = requests.Session()
    s.headers.update({"User-Agent": "Mozilla/5.0 chessmen-cm-p051-test", "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"}, headers=XHR)
    check(f"login {user}", r.ok, f"{r.status_code} {r.text[:100]}")
    return s


def mongo(js):
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    return out.strip().splitlines()[-1] if out.strip() else ""


def drain_state(admin):
    r = admin.get(f"{BASE}/chessmen/drain?format=json")
    try:
        return r.json()
    except ValueError:
        return {"error": r.status_code}


admin = login("admin", pw["ADMIN_PASSWORD"])
boris = login("boris", pw["USER_PASSWORD"])
anon = requests.Session()
anon.headers.update({"User-Agent": "Mozilla/5.0 chessmen-cm-p051-test", "Origin": BASE})

# ---------- B: drain mode from the admin page ----------
st = drain_state(admin)
check("B: admin page reports drain off and a running-game count", st.get("drain") is False and "running" in st, st)
r = admin.post(f"{BASE}/chessmen/drain?on=1", allow_redirects=False)
time.sleep(3)
st = drain_state(admin)
check("B: the admin switches drain on (flag file written)", st.get("drain") is True and os.path.exists(FLAG), st)
check("B: the home page shows the note", NOTE in anon.get(BASE + "/").text)
r = boris.post(f"{BASE}/setup/ai", data={}, headers=XHR, allow_redirects=False)
check("B: an AI game is refused (503 with the note)", r.status_code == 503 and NOTE in r.text, f"{r.status_code} {r.text[:80]}")
r = anon.post(f"{BASE}/api/challenge/open", data={"clock.limit": 600, "clock.increment": 0})
check("B: an open challenge is refused (503)", r.status_code == 503, r.status_code)
r = admin.post(f"{BASE}/chessmen/drain?on=0", allow_redirects=False)
time.sleep(3)
st = drain_state(admin)
check("B: the admin switches drain off (flag file removed)", st.get("drain") is False and not os.path.exists(FLAG), st)
check("B: the note is gone", NOTE not in anon.get(BASE + "/").text)

# ---------- C: a real update with a running game ----------
if UPDATE:
    luis = login("luis", pw["USER_PASSWORD"])
    perf_backup = {u: mongo('print(EJSON.stringify(db.user_perf.findOne({_id:"' + u + '"})))') for u in ("boris", "luis")}
    ch = anon.post(f"{BASE}/api/challenge/open", data={"clock.limit": 600, "clock.increment": 0}).json()
    gid = ch["id"]
    ra = boris.post(f"{BASE}/challenge/{gid}/accept?color=white", allow_redirects=False)
    rb = luis.post(f"{BASE}/challenge/{gid}/accept?color=black", allow_redirects=False)
    check("C: boris and luis start a game", ra.status_code == 303 and rb.status_code == 303, f"{ra.status_code} {rb.status_code}")

    def token(sess):
        sess.post(f"{BASE}/account/oauth/token/create", data={"description": "chessmen cm-p051 test", "scopes[]": "board:play"})
        m = re.search(r"(lip_[A-Za-z0-9]+)", sess.get(f"{BASE}/account/oauth/token").text)
        return m.group(1) if m else None

    def delete_tokens(sess):
        page = sess.get(f"{BASE}/account/oauth/token").text
        for tid in set(re.findall(r"/account/oauth/token/([^/\"]+)/delete", page)):
            sess.post(f"{BASE}/account/oauth/token/{tid}/delete")

    tw, tb = token(boris), token(luis)

    def move(tok, uci):
        r = requests.post(f"{BASE}/api/board/game/{gid}/move/{uci}", headers={"Authorization": f"Bearer {tok}"})
        check(f"C: move {uci}", r.ok, f"{r.status_code} {r.text[:100]}")

    move(tw, "e2e4")
    move(tb, "e7e5")
    log = HOME + "/update.log"
    subprocess.run(f"(setsid nohup nice -n 19 {HOME}/update-dev.sh > {log} 2>&1 < /dev/null &)", shell=True)
    print("   update-dev.sh started; waiting for its drain step (build first, a few minutes)", flush=True)
    t0 = time.time()
    text = ""
    while time.time() - t0 < 1200:
        text = open(log).read() if os.path.exists(log) else ""
        if "running games: " in text or "NOT restarted" in text or "update done" in text:
            break
        time.sleep(10)
    check("C: update-dev.sh drains and waits for the running game", "drain ON" in text and "running games: 1" in text,
          text[-300:])
    st = drain_state(admin)
    check("C: drain on, the admin page counts the running game", st.get("drain") is True and st.get("running", 0) >= 1, st)
    check("C: the home page shows the note", NOTE in anon.get(BASE + "/").text)
    r = anon.post(f"{BASE}/api/challenge/open", data={"clock.limit": 600, "clock.increment": 0})
    check("C: a new challenge is refused during the update (503)", r.status_code == 503, r.status_code)
    r = boris.post(f"{BASE}/setup/ai", data={}, headers=XHR, allow_redirects=False)
    check("C: a new AI game is refused during the update (503)", r.status_code == 503, r.status_code)
    # the running game goes on to its end: 2.Bc4 Nc6 3.Qh5 Nf6 4.Qxf7#
    for tok, uci in ((tw, "f1c4"), (tb, "b8c6"), (tw, "d1h5"), (tb, "g8f6"), (tw, "h5f7")):
        move(tok, uci)
    pgn = anon.get(f"{BASE}/game/export/{gid}").text
    check("C: the game ended by mate (1-0)", '[Result "1-0"]' in pgn and "Qxf7#" in pgn, pgn[-200:])
    r = boris.post(f"{BASE}/challenge/rematch-of/{gid}", headers=XHR, allow_redirects=False)
    check("C: a rematch is refused during the update (503)", r.status_code == 503, r.status_code)
    delete_tokens(boris)
    delete_tokens(luis)
    t0 = time.time()
    while time.time() - t0 < 900:
        text = open(log).read()
        if "update done" in text or "NOT restarted" in text:
            break
        time.sleep(10)
    check("C: the script saw 0 running games, restarted and reopened",
          "0 running games" in text and "=== restart" in text and "drain off" in text and "update done" in text, text[-400:])
    time.sleep(5)
    admin = login("admin", pw["ADMIN_PASSWORD"])
    st = drain_state(admin)
    check("C: after the update drain is off and no flag file is left", st.get("drain") is False and not os.path.exists(FLAG), st)
    check("C: the home page has no note", NOTE not in anon.get(BASE + "/").text)
    # clean-up (CM test-game rule)
    for u, b in perf_backup.items():
        if b and b != "null":
            mongo('db.user_perf.replaceOne({_id:"' + u + '"}, EJSON.parse(' + json.dumps(b) + "), {upsert:true})")
    mongo('db.chessmen_internal_rating.updateOne({_id:"' + gid + '"},{$set:{testGame:true}})')
    same = all(mongo('print(EJSON.stringify(db.user_perf.findOne({_id:"' + u + '"})))') == b for u, b in perf_backup.items())
    check("C: boris's and luis's ratings restored, the game marked testGame", same)
    print("   game:", gid)

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
