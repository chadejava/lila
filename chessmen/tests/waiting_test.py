"""chessmen: waiting for an opponent (TASK #005 phase 2b follow-up).

Checks, on dev, through the real lobby websocket (as the home page uses it):
  1. a member's cancel is confirmed by the server ("cmWaitAck", not paired) and no game follows;
  2. two members are paired by quick pairing; the game is rated;
  3. after a short rated game (resign after 2 plies) and after a 4-ply checkmate, a rematch is possible
     and casual, and ratings do not change through the rematch;
  4. cancel at the same moment as a pairing (members and guests): the answer always matches reality
     (paired = a game exists and the page is sent to it; not paired = no game, ever);
  5. a lost connection: after reconnecting, the cancel is answered from the real server state;
  6. a guest's cancel is confirmed;
  7. the waiting log ("cmwait" lines): one start and one end per search, right event and reason, the two
     players of a game share a pairing id, no duplicates, no user names or account numbers.

Usage (on the dev server; passwords stay there):
  venv/bin/python waiting_test.py https://dev.chess.men <seed-passwords-file> <userA> <userB> <lila-log>
Pick two users with close ratings (boris, luis). Needs requests, websocket-client.
"""
import json
import queue
import random
import re
import string
import subprocess
import sys
import threading
import time

import requests
import websocket

BASE, PWFILE, USER_A, USER_B, LOG = sys.argv[1:6]
A_ID, B_ID = USER_A.lower(), USER_B.lower()
WS = BASE.replace("https://", "wss://").replace("http://", "ws://")
password = dict(
    line.strip().split("=", 1) for line in open(PWFILE) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]
UA = "Mozilla/5.0 chessmen-waiting-test"
results = []
log_start = sum(1 for _ in open(LOG, encoding="utf-8", errors="replace"))
my_sids = {}  # what this test expects per search, filled from the log later


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  ({detail})" if detail else ""), flush=True)


def mongo(js):
    out = subprocess.run(["mongosh", "--quiet", "lichess", "--eval", js], capture_output=True, text=True).stdout
    return json.loads(out.strip().splitlines()[-1])


def game(gid):
    return mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{ra:1,us:1,s:1,t:1,is:1})))" % json.dumps(gid))


def perfs():
    js = ("print(JSON.stringify({perf: db.user_perf.find({_id:{$in:%s}}).toArray(), "
          "hist: db.history4.find({_id:{$in:%s}}).toArray()}))") % ((json.dumps([A_ID, B_ID]),) * 2)
    return json.dumps(mongo(js), sort_keys=True)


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
              data={"description": "chessmen waiting test", "scopes[]": ["board:play"]})
    m = re.search(r"(lip_[A-Za-z0-9]+)", sess.get(f"{BASE}/account/oauth/token").text)
    return m.group(1) if m else None


def delete_tokens(sess):
    page = sess.get(f"{BASE}/account/oauth/token").text
    for tid in set(re.findall(r"/account/oauth/token/([^/\"]+)/delete", page)):
        sess.post(f"{BASE}/account/oauth/token/{tid}/delete")


def bearer(t):
    return {"Authorization": f"Bearer {t}", "User-Agent": UA}


def new_sri():
    return "".join(random.choice(string.ascii_letters + string.digits) for _ in range(12))


# The test reaches dev.chess.men through Cloudflare even when it runs on the dev server itself. Opening an
# https/wss connection on that path usually takes about 1 s, but sometimes up to 8 s (measured 2026-12-14:
# median 1.2 s, max 8.0 s over 40 handshakes). Short connect limits made whole runs crash at random, so
# every socket is opened here, with a generous limit and a few retries.
dropped = []  # sockets that closed while the test still needed them (network, not product)


def ws_connect(url, hdr, tries=3):
    for n in range(tries):
        try:
            return websocket.create_connection(url, header=hdr, timeout=20)
        except (TimeoutError, OSError, websocket.WebSocketException) as e:
            if n == tries - 1:
                raise
            print(f"   (connect retry {n + 1} after {type(e).__name__})")
            time.sleep(2)


class Lobby:
    """The home page's lobby socket: send messages, collect what the server sends."""

    def __init__(self, sess, sri=None):
        self.sess, self.sri = sess, sri or new_sri()
        self.q = queue.Queue()
        self.open()

    def open(self):
        hdr = [f"User-Agent: {UA}", f"Origin: {BASE}",
               "Cookie: " + "; ".join(f"{k}={v}" for k, v in self.sess.cookies.get_dict().items())]
        self.ws = ws_connect(f"{WS}/lobby/socket/v5?sri={self.sri}", hdr)
        self.ws.settimeout(1)
        self.alive = True
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        last_ping = 0
        while self.alive:
            try:
                if time.time() - last_ping > 2:
                    self.ws.send("null")
                    last_ping = time.time()
                m = self.ws.recv()
                if m and m != "0":
                    d = json.loads(m)
                    if isinstance(d, dict) and d.get("t") in ("redirect", "cmWaitAck"):
                        self.q.put(d)
            except websocket.WebSocketTimeoutException:
                continue
            except Exception as e:
                if self.alive:  # not closed by the test: report it instead of failing a check silently
                    dropped.append(f"lobby {self.sri}: {type(e).__name__}")
                break

    def send(self, t, d=None):
        self.ws.send(json.dumps({"t": t, "d": d} if d is not None else {"t": t}))

    def close(self):
        self.alive = False
        try:
            self.ws.close()
        except Exception:
            pass

    def wait(self, kind, seconds):
        end = time.time() + seconds
        while time.time() < end:
            try:
                d = self.q.get(timeout=max(0.1, end - time.time()))
                if d.get("t") == kind:
                    return d
                self.q.put(d)
                time.sleep(0.1)
            except queue.Empty:
                pass
        return None

    def drain(self):
        out = []
        while not self.q.empty():
            out.append(self.q.get())
        return out


def end_open_games():
    for t in (ta, tb):
        playing = requests.get(f"{BASE}/api/account/playing", headers=bearer(t)).json().get("nowPlaying", [])
        for p in playing:
            gid_ = p.get("gameId")
            r = requests.post(f"{BASE}/api/board/game/{gid_}/abort", headers=bearer(t))
            if not r.ok:
                requests.post(f"{BASE}/api/board/game/{gid_}/resign", headers=bearer(t))
    time.sleep(1)


def play(gid, ucis, resign_by_black=False):
    g = game(gid)
    white, black = g["us"][0], g["us"][1]
    for i, uci in enumerate(ucis):
        t = tok[white] if i % 2 == 0 else tok[black]
        r = requests.post(f"{BASE}/api/board/game/{gid}/move/{uci}", headers=bearer(t))
        if not r.ok:
            print("  move", uci, r.status_code, r.text[:120], flush=True)
        time.sleep(0.4)
    if resign_by_black:
        requests.post(f"{BASE}/api/board/game/{gid}/resign", headers=bearer(tok[black]))
    time.sleep(1.5)
    return game(gid)


def rematch(gid):
    g = game(gid)
    socks = []
    for i, u in enumerate(g["us"]):
        fid_ = gid + g["is"][i * 4:(i + 1) * 4]
        hdr = [f"User-Agent: {UA}", f"Origin: {BASE}",
               "Cookie: " + "; ".join(f"{k}={v}" for k, v in sess[u].cookies.get_dict().items())]
        socks.append(ws_connect(f"{WS}/play/{fid_}/v6?sri=wait{u[:6]}{i}", hdr))
    time.sleep(0.5)
    for s in socks:
        s.send(json.dumps({"t": "rematch-yes"}))
        time.sleep(0.5)
    nxt = None
    for _ in range(15):
        time.sleep(1)
        nxt = mongo("print(JSON.stringify(db.game5.findOne({_id:%s},{_id:1})))" % json.dumps(gid))
        r = mongo(("print(JSON.stringify(db.game5.find({us:{$all:%s}, _id:{$ne:%s}, ca:{$gte:new Date(%d)}},"
                   "{_id:1,ra:1}).sort({ca:-1}).limit(1).toArray()))")
                  % (json.dumps([A_ID, B_ID]), json.dumps(gid), int(time.time() * 1000) - 20000))
        if r:
            nxt = r[0]
            break
        nxt = None
    for s in socks:
        s.close()
    return nxt


def game_id_of(redirect):
    return redirect["d"]["id"][:8] if redirect else None


a, b = login(USER_A), login(USER_B)
ta, tb = token(a), token(b)
tok = {A_ID: ta, B_ID: tb}
sess = {A_ID: a, B_ID: b}
print("tokens:", bool(ta), bool(tb), flush=True)
end_open_games()

# ---------- 1. member cancel is confirmed ----------
la = Lobby(a)
time.sleep(1)
la.send("poolIn", {"id": "25+5"})
time.sleep(2)
la.send("poolOut", {"id": "25+5", "cm": "cancel"})
ack = la.wait("cmWaitAck", 5)
check("member cancel: server confirms, not paired", ack is not None and ack["d"]["paired"] is False, str(ack))
check("member cancel: no game in the next 15 s", la.wait("redirect", 15) is None)

# ---------- 2. two members paired by quick pairing ----------
lb = Lobby(b)
time.sleep(1)
la.send("poolIn", {"id": "10+5"})
lb.send("poolIn", {"id": "10+5"})
ra, rb = la.wait("redirect", 90), lb.wait("redirect", 90)
gid = game_id_of(ra)
check("quick pairing: both members sent to the same game", bool(ra and rb and gid == game_id_of(rb)), f"game {gid}")
if gid:
    check("quick pairing: game is rated", bool(game(gid).get("ra")))
    # ---------- 3a. short rated game (2 plies, resign), then rematch ----------
    g = play(gid, ["e2e4", "e7e5"], resign_by_black=True)
    check("short rated game: finished by resignation after 2 plies", g.get("s") == 31, f"status {g.get('s')}")
    before = perfs()
    nxt = rematch(gid)
    check("short rated game: rematch created", bool(nxt), f"game {nxt and nxt['_id']}")
    if nxt:
        check("short rated game: rematch is casual", not nxt.get("ra"))
        play(nxt["_id"], ["e2e4", "e7e5"], resign_by_black=True)
        check("short rated game: ratings unchanged by the rematch", perfs() == before)
    end_open_games()

time.sleep(16)  # a member just paired is not taken again by the next wave (upstream rule)
la.drain(), lb.drain()
la.send("poolIn", {"id": "10+5"})
lb.send("poolIn", {"id": "10+5"})
ra, rb = la.wait("redirect", 90), lb.wait("redirect", 90)
gid = game_id_of(ra)
if gid:
    # ---------- 3b. checkmate in 4 plies, then rematch ----------
    g = play(gid, ["f2f3", "e7e5", "g2g4", "d8h4"])
    check("4-ply checkmate: game ended by mate", g.get("s") == 30, f"status {g.get('s')}")
    nxt = rematch(gid)
    check("4-ply checkmate: rematch created and casual", bool(nxt) and not nxt.get("ra"),
          f"game {nxt and nxt['_id']}")
    end_open_games()
else:
    check("second quick pairing for the checkmate test", False)

# ---------- 4a. members: cancel at the same moment as the pairing ----------
time.sleep(16)
for i, delay in enumerate((0.0, 0.3, 1.0)):
    la.drain(), lb.drain()
    lb.send("poolIn", {"id": "10+5"})
    time.sleep(1)
    la.send("poolIn", {"id": "10+5"})
    # the pool pairs on its waves; cancel A around then
    time.sleep(delay + random.random() * 3)
    la.send("poolOut", {"id": "10+5", "cm": "cancel"})
    ack = la.wait("cmWaitAck", 6)
    red_a = la.wait("redirect", 10)
    red_b = lb.wait("redirect", 5)
    paired = bool(ack and ack["d"]["paired"])
    if paired:
        ok = bool(red_a and red_b and game_id_of(red_a) == game_id_of(red_b))
    else:
        ok = ack is not None and red_a is None and la.wait("redirect", 10) is None
    check(f"member race {i + 1}: answer matches reality", ok,
          f"paired={paired}, A redirect={bool(red_a)}, B redirect={bool(red_b)}")
    if not red_b:
        lb.send("poolOut", {"id": "10+5", "cm": "cancel"})
        lb.wait("cmWaitAck", 5)
    end_open_games()
    time.sleep(16 if paired else 2)

# ---------- 5. lost connection, then cancel ----------
la.drain()
la.send("poolIn", {"id": "25+5"})
time.sleep(2)
sri = la.sri
la.close()
time.sleep(10)  # the server sees the socket gone
la = Lobby(a, sri)
time.sleep(1)
la.send("poolOut", {"id": "25+5", "cm": "cancel"})
ack = la.wait("cmWaitAck", 6)
check("lost connection: cancel after reconnect is answered, not paired",
      ack is not None and ack["d"]["paired"] is False, str(ack))
check("lost connection: no game afterwards", la.wait("redirect", 10) is None)
la.close()
lb.close()

# ---------- 6. guests ----------
g1, g2 = guest(), guest()
l1, l2 = Lobby(g1), Lobby(g2)
time.sleep(1)


def guest_hook(gs, lobby, minutes, inc):
    r = gs.post(f"{BASE}/setup/hook/{lobby.sri}",
                data={"variant": 1, "timeMode": 1, "time": minutes, "increment": inc, "days": 1, "color": "random"},
                headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    return r.status_code


st = guest_hook(g1, l1, 25, 5)
time.sleep(2)
l1.send("cancel", {"cm": "practice"})
ack = l1.wait("cmWaitAck", 5)
check("guest cancel: server confirms, not paired", ack is not None and ack["d"]["paired"] is False,
      f"hook {st}, {ack}")
check("guest cancel: no game in the next 8 s", l1.wait("redirect", 8) is None)

for i in range(3):
    # fresh guests each time: a guest still in the previous game cannot start a new search
    l1.close(), l2.close()
    g1, g2 = guest(), guest()
    l1, l2 = Lobby(g1), Lobby(g2)
    time.sleep(1)
    guest_hook(g1, l1, 10, 5)
    time.sleep(1.5)
    t = threading.Thread(target=guest_hook, args=(g2, l2, 10, 5))
    t.start()
    time.sleep(random.random() * 0.2)
    l1.send("cancel", {"cm": "cancel"})
    t.join()
    ack = l1.wait("cmWaitAck", 6)
    red1 = l1.wait("redirect", 6)
    red2 = l2.wait("redirect", 8)
    paired = bool(ack and ack["d"]["paired"])
    if paired:
        url = ack["d"].get("url") or ""
        ok = bool(red2) and (bool(red1) or bool(url)) and (not url or url[1:9] == game_id_of(red2))
    else:
        ok = ack is not None and red1 is None and red2 is None
    check(f"guest race {i + 1}: answer matches reality", ok,
          f"paired={paired}, url={ack and ack['d'].get('url')}, G1 redirect={bool(red1)}, G2 redirect={bool(red2)}")
    if not red2:
        l2.send("cancel", {"cm": "cancel"})
        l2.wait("cmWaitAck", 5)
    time.sleep(1)
l1.close()
l2.close()

# ---------- 7. the waiting log ----------
time.sleep(3)
lines = [l for i, l in enumerate(open(LOG, encoding="utf-8", errors="replace")) if i >= log_start and "cmwait t=" in l]
ev = []
for l in lines:
    kv = dict(p.split("=", 1) for p in re.sub(r"\x1b\[[0-9;]*m", "", l).split("cmwait t=", 1)[1].split()[1:] if "=" in p)
    ev.append(kv)
by_sid = {}
for e in ev:
    by_sid.setdefault(e["sid"], []).append(e["ev"])
dups = sum(len(v) - len(set(v)) for v in by_sid.values())
bad = {s: v for s, v in by_sid.items() if v[0] != "start" or len(v) > 2}
check("log: lines written", len(ev) > 0, f"{len(ev)} lines, {len(by_sid)} searches")
check("log: no duplicate events", dups == 0, f"{dups}")
check("log: every search starts once and ends at most once", not bad, str(list(bad.items())[:3]))
pairs = {}
for e in ev:
    if e["ev"] == "paired":
        pairs.setdefault(e.get("pair"), []).append(e["sid"])
check("log: every game has two paired searches with the same pairing id",
      pairs and all(len(v) == 2 for v in pairs.values()), str(pairs))
reasons = {e.get("reason") for e in ev if e["ev"] == "cancel"}
check("log: cancel reasons recorded", {"cancel", "practice"} <= reasons, str(reasons))
check("log: a lost connection is logged as gone", any(e["ev"] == "gone" for e in ev))
text = "".join(lines).lower()
check("log: no user names or account numbers", A_ID not in text and B_ID not in text and not re.search(r"\b\d{10}\b", text))

check("test connections stayed open (a drop here is the network, not chess.men)", not dropped, str(dropped))

delete_tokens(a)
delete_tokens(b)
fails = [r for r in results if not r[1]]
print(f"\n{len(results) - len(fails)} passed, {len(fails)} failed")
sys.exit(1 if fails else 0)
