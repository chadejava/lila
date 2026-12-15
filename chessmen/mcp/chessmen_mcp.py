"""chess.men statistics MCP: read-only questions about one playground (dev.chess.men or play.chess.men).

For Chacha, Claude and ChatGPT (decided 2026-12-15). It answers a fixed set of questions; it never writes and
never gives out what players must not see:
  - no account numbers, user ids, usernames, ratings, IP addresses, sessions or e-mail addresses;
  - players are described only as "person", "guest" or "AI Player · <strength>".
MongoDB has no users on our servers (localhost only), so "read-only" is guaranteed by this code: it only runs
find / count / aggregate on the game collection and counts on the user collection, and reads log files.

Runs next to lila, on 127.0.0.1 only; nginx publishes it under a secret path (chessmen/mcp/README.md).
Settings (environment variables, defaults for Bima dev):
  CM_ENV        dev | prod                         (shown in every answer)
  CM_MONGO      mongodb://127.0.0.1:27017
  CM_DB         lichess
  CM_LILA_URL   http://127.0.0.1:9663              (health check)
  CM_HOST       dev.chess.men                      (the site name, for the health check and game links)
  CM_LOGS       lila log files, ':'-separated; globs allowed
  CM_TOOLS      folder of ai_report.py and wait_report.py
  CM_VERSION    lila conf/version.conf
  CM_PORT       9670
"""

from __future__ import annotations

import datetime as dt
import glob
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request

from pymongo import MongoClient
from mcp.server.mcpserver import MCPServer
from mcp.server.transport_security import TransportSecuritySettings

HOME = os.path.expanduser("~")
ENV = os.environ.get("CM_ENV", "dev")
DB = MongoClient(os.environ.get("CM_MONGO", "mongodb://127.0.0.1:27017"), serverSelectionTimeoutMS=5000)[
    os.environ.get("CM_DB", "lichess")
]
LILA_URL = os.environ.get("CM_LILA_URL", "http://127.0.0.1:9663")
HOST = os.environ.get("CM_HOST", "dev.chess.men")  # the site name lila answers to
LOGS = os.environ.get(
    "CM_LOGS", f"{HOME}/lila-fork/logs/archive/lila.out.*:{HOME}/lila-fork/logs/lila.out"
).split(":")
TOOLS = os.environ.get("CM_TOOLS", os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "tools"))
VERSION = os.environ.get("CM_VERSION", f"{HOME}/lila-fork/lila/conf/version.conf")
PORT = int(os.environ.get("CM_PORT", "9670"))

STATUS = {
    10: "created", 20: "started", 25: "aborted", 30: "checkmate", 31: "resignation", 32: "stalemate",
    33: "left the game", 34: "draw", 35: "out of time", 36: "cheat", 37: "no start", 38: "unknown finish",
    39: "insufficient material", 60: "variant end",
}
SOURCE = {1: "lobby", 2: "friend challenge", 3: "AI (upstream)", 4: "API", 5: "tournament", 6: "from position",
          7: "import", 9: "import", 10: "simul", 12: "quick pairing", 13: "swiss"}
PROFILES = {1: "Beginner", 2: "Casual", 3: "Intermediate", 4: "Advanced", 5: "Expert"}
SPEED_ORDER = ["bullet", "blitz", "rapid", "classical", "correspondence", "untimed"]


def _header() -> str:
    return f"[chess.men {ENV}, {dt.datetime.now(dt.timezone.utc):%Y-%m-%d %H:%M} UTC]\n"


def _clock(game: dict) -> tuple[str, str]:
    """(time control like '5+3', speed) from lila's binary clock (BinaryFormat.clock: limit byte, increment)."""
    c = game.get("c")
    if not c:
        return ("-", "correspondence" if game.get("cd") else "untimed")
    b = bytes(c)
    limit = b[0] * 60 if b[0] <= 180 else (b[0] - 180) * 15
    inc = b[1]
    total = limit + 40 * inc
    speed = ("ultrabullet" if total < 30 else "bullet" if total < 180 else "blitz" if total < 480
             else "rapid" if total < 1500 else "classical")
    shown = f"{limit // 60}+{inc}" if limit % 60 == 0 else f"{limit / 60:g}+{inc}"
    return (shown, speed)


def _side(p: dict | None) -> str:
    """person (a member), guest or AI Player. A member's side carries a rating field: only its presence is
    tested, the value is never read or shown."""
    p = p or {}
    level = p.get("ai")
    if level:
        if level >= 100:  # Chess Intelligence: 100 + 10 x personality + profile (lila.core.chessmenAi)
            return f"AI Player · {PROFILES.get(level % 10, '?')}"
        return f"AI Player · level {level}"
    return "person" if "e" in p else "guest"


def _sides(g: dict) -> tuple[str, str]:
    return _side(g.get("p0")), _side(g.get("p1"))


def _kind(g: dict) -> str:
    p0, p1 = g.get("p0") or {}, g.get("p1") or {}
    if (p0.get("ai") or 0) >= 100 or (p1.get("ai") or 0) >= 100:
        return "AI Player (quick pairing fallback)" if g.get("so") in (1, 12) else "AI Player"
    if p0.get("ai") or p1.get("ai"):
        return "AI (upstream)"
    return {2: "friend challenge", 12: "quick pairing", 1: "quick pairing (guest)"}.get(g.get("so"), SOURCE.get(g.get("so"), "other"))


def _result(g: dict) -> str:
    s = g.get("s", 0)
    if s < 25:
        return "in progress" if s == 20 else "not started"
    if s == 25:
        return "aborted"
    w = g.get("w")
    who = "draw" if w is None else ("White won" if w else "Black won")
    return f"{who} ({STATUS.get(s, s)})"


def _since(days: float) -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc) - dt.timedelta(days=days)


mcp = MCPServer(
    f"chess.men statistics ({ENV})",
    instructions=(
        "Read-only statistics and diagnostics of the chess.men playground "
        f"({ENV}). No player identities or ratings are available by design."
    ),
)


@mcp.tool()
def overview(days: int = 7) -> str:
    """Games per UTC day for the last `days` days (max 90): total, by kind (quick pairing, AI Player,
    friend challenge ...), by speed, finished vs aborted, and new member accounts. Counts only."""
    days = max(1, min(days, 90))
    rows: dict[str, dict] = {}
    for g in DB.game5.find({"ca": {"$gte": _since(days)}}, {"ca": 1, "s": 1, "c": 1, "cd": 1, "so": 1, "p0.ai": 1, "p1.ai": 1}):
        day = g["ca"].strftime("%Y-%m-%d")
        r = rows.setdefault(day, {"total": 0, "kind": {}, "speed": {}, "finished": 0, "aborted": 0, "playing": 0})
        r["total"] += 1
        k = _kind(g)
        r["kind"][k] = r["kind"].get(k, 0) + 1
        sp = _clock(g)[1]
        r["speed"][sp] = r["speed"].get(sp, 0) + 1
        s = g.get("s", 0)
        r["finished" if s >= 30 else "aborted" if s == 25 else "playing"] += 1
    members = {}
    for u in DB.user4.aggregate([
        {"$match": {"createdAt": {"$gte": _since(days)}}},
        {"$group": {"_id": {"$dateToString": {"format": "%Y-%m-%d", "date": "$createdAt"}}, "n": {"$sum": 1}}},
    ]):
        members[u["_id"]] = u["n"]
    out = [_header() + f"Games per day, last {days} days (UTC):"]
    for day in sorted(set(rows) | set(members), reverse=True):
        r = rows.get(day, {"total": 0, "kind": {}, "speed": {}, "finished": 0, "aborted": 0, "playing": 0})
        kinds = ", ".join(f"{k} {n}" for k, n in sorted(r["kind"].items(), key=lambda x: -x[1]))
        speeds = ", ".join(f"{s} {r['speed'][s]}" for s in SPEED_ORDER + ["ultrabullet"] if s in r["speed"])
        out.append(
            f"{day}: {r['total']} game{'' if r['total'] == 1 else 's'} ({r['finished']} finished, {r['aborted']} aborted, {r['playing']} unfinished)"
            f" | {kinds or '-'} | {speeds or '-'} | new members {members.get(day, 0)}"
        )
    return "\n".join(out)


@mcp.tool()
def live() -> str:
    """What is happening now: games in progress (moved in the last 10 minutes) by kind and speed."""
    recent = dt.datetime.now(dt.timezone.utc) - dt.timedelta(minutes=10)
    counts: dict[str, int] = {}
    n = 0
    for g in DB.game5.find({"s": 20, "ua": {"$gte": recent}}, {"c": 1, "cd": 1, "so": 1, "p0.ai": 1, "p1.ai": 1}):
        n += 1
        key = f"{_kind(g)}, {_clock(g)[1]}"
        counts[key] = counts.get(key, 0) + 1
    lines = [f"  {k}: {v}" for k, v in sorted(counts.items(), key=lambda x: -x[1])]
    return _header() + f"Games in progress (a move in the last 10 minutes): {n}\n" + "\n".join(lines)


@mcp.tool()
def game(game_id: str) -> str:
    """One game by its 8-character id (from a game link): kind, time control, sides (person / guest / AI Player),
    result, how it ended, number of moves, start and end time, link. No player identities or ratings."""
    gid = game_id.strip().split("/")[-1][:8]
    if not re.fullmatch(r"[A-Za-z0-9]{8}", gid):
        return "Give the 8-character game id, for example zzEsAcpz."
    g = DB.game5.find_one({"_id": gid}, {"s": 1, "t": 1, "c": 1, "cd": 1, "so": 1, "ca": 1, "ua": 1, "w": 1,
                                          "p0": 1, "p1": 1, "ra": 1, "v": 1, "if": 1})
    if not g:
        return f"No game {gid} on {ENV}."
    white, black = _sides(g)
    tc, speed = _clock(g)
    site = f"https://{HOST}"
    return _header() + "\n".join([
        f"Game {gid}: {site}/{gid}",
        f"Kind: {_kind(g)}" + (" (from a set position)" if g.get("if") else ""),
        f"Time control: {tc} ({speed}), {'rated' if g.get('ra') else 'casual'}",
        f"White: {white}",
        f"Black: {black}",
        f"Result: {_result(g)}",
        f"Moves: {(g.get('t', 0) + 1) // 2} ({g.get('t', 0)} half-moves)",
        f"Started: {g['ca']:%Y-%m-%d %H:%M:%S} UTC, last move: {g.get('ua', g['ca']):%Y-%m-%d %H:%M:%S} UTC",
    ])


@mcp.tool()
def recent_games(limit: int = 20, kind: str = "") -> str:
    """The latest games, newest first (max 100). Optional `kind` filter: 'ai', 'quick', 'friend'."""
    limit = max(1, min(limit, 100))
    q: dict = {}
    if kind == "ai":
        q = {"$or": [{"p0.ai": {"$gte": 100}}, {"p1.ai": {"$gte": 100}}]}
    elif kind == "quick":
        q = {"so": 12}
    elif kind == "friend":
        q = {"so": 2}
    out = [_header() + "Latest games (UTC):"]
    for g in DB.game5.find(q, {"s": 1, "t": 1, "c": 1, "cd": 1, "so": 1, "ca": 1, "w": 1, "p0": 1, "p1": 1}).sort("ca", -1).limit(limit):
        white, black = _sides(g)
        out.append(f"{g['_id']}  {g['ca']:%m-%d %H:%M}  {_clock(g)[0]:>6}  {white} vs {black}  {_result(g)}  {(g.get('t', 0) + 1) // 2} moves")
    return "\n".join(out)


def _log_files() -> list[str]:
    files: list[str] = []
    for pattern in LOGS:
        files += sorted(glob.glob(pattern))
    return [f for f in files if os.path.isfile(f)]


def _run_tool(script: str, args: list[str]) -> str:
    path = os.path.join(TOOLS, script)
    try:
        r = subprocess.run([sys.executable, "-I", path, *args], capture_output=True, text=True, timeout=120)
    except subprocess.TimeoutExpired:
        return "The report took too long."
    return _header() + (r.stdout or r.stderr or "(no output)")[-60000:]


@mcp.tool()
def ai_report(hours: int = 24) -> str:
    """AI Player summary for the last `hours` hours (max 720): games, how they ended, thinking-time statistics per
    time control, retries and technical failures (chessmen/tools/ai_report.py)."""
    return _run_tool("ai_report.py", ["--hours", str(max(1, min(hours, 720))), *_log_files()])


@mcp.tool()
def ai_game(game_id: str) -> str:
    """Move-by-move AI Player diagnostics of one game: requested and actual thinking time, engine and queue time,
    retries (chessmen/tools/ai_report.py --game)."""
    gid = game_id.strip().split("/")[-1][:8]
    if not re.fullmatch(r"[A-Za-z0-9]{8}", gid):
        return "Give the 8-character game id."
    return _run_tool("ai_report.py", ["--game", gid, *_log_files()])


@mcp.tool()
def waiting(days: int = 1) -> str:
    """Quick Pairing waiting statistics per UTC day for the last `days` days (max 30): searches, pairings with a
    person, AI fallbacks, cancellations, waiting times (chessmen/tools/wait_report.py)."""
    return _run_tool("wait_report.py", [*_log_files(), "--days", str(max(1, min(days, 30)))])


_PRIVATE = [
    (re.compile(r"\b\d{1,3}(?:\.\d{1,3}){3}\b"), "<ip>"),
    # IPv6: 8 groups, or a shortened form with "::" (a time of day like 11:56:37 has neither)
    (re.compile(r"\b(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}\b|(?:[0-9a-f]{1,4})?(?::[0-9a-f]{1,4})*::(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?", re.I), "<ip>"),
    (re.compile(r"\b\d{10}\b"), "<number>"),
    (re.compile(r"[\w.+-]+@[\w-]+\.[\w.]+"), "<email>"),
    (re.compile(r"(sid|session|token|secret|password|key)=\S+", re.I), r"\1=<hidden>"),
]


def _scrub(line: str) -> str:
    for rx, rep in _PRIVATE:
        line = rx.sub(rep, line)
    return line


_ANSI = re.compile(r"\x1b\[[0-9;]*m")
_LEVEL = re.compile(r"^\S+ \[(error|warn)\]", re.I)


@mcp.tool()
def errors(hours: int = 24, limit: int = 50) -> str:
    """The latest error and warning lines of lila's log, from log files written in the last `hours` hours
    (max 168), newest last, with IP addresses, account numbers, e-mail addresses and secrets removed.
    lila's log lines carry only the time of day; each line is labelled with its log file's date."""
    hours = max(1, min(hours, 168))
    limit = max(1, min(limit, 200))
    cutoff = dt.datetime.now(dt.timezone.utc).timestamp() - hours * 3600
    found: list[str] = []
    counts = {"error": 0, "warn": 0}
    for f in _log_files():
        if os.path.getmtime(f) < cutoff:
            continue
        day = dt.datetime.fromtimestamp(os.path.getmtime(f), dt.timezone.utc).strftime("%m-%d")
        with open(f, encoding="utf-8", errors="replace") as fh:
            for raw in fh:
                line = _ANSI.sub("", raw).rstrip()
                m = _LEVEL.match(line)
                if not m:
                    continue
                counts[m.group(1).lower()] += 1
                found.append(f"{day} {_scrub(line)[:400]}")
    return _header() + (
        f"Log files of the last {hours} h: {counts['error']} error, {counts['warn']} warning lines. "
        f"Latest {min(limit, len(found))}:\n" + "\n".join(found[-limit:])
    )


@mcp.tool()
def health() -> str:
    """Is the playground up? lila's answer time, the running commit, server load, memory and disk."""
    out = [_header().strip()]
    try:
        t0 = dt.datetime.now()
        req = urllib.request.Request(LILA_URL + "/about", headers={"Host": HOST})
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                code = r.status
        except urllib.error.HTTPError as e:
            code = e.code
        ms = (dt.datetime.now() - t0).total_seconds() * 1000
        out.append(f"lila: HTTP {code} in {ms:.0f} ms" + ("" if code == 200 else "  <-- not OK"))
    except Exception as e:  # noqa: BLE001
        out.append(f"lila: NOT ANSWERING ({type(e).__name__})")
    try:
        DB.command("ping")
        out.append(f"MongoDB: up, {DB.game5.estimated_document_count()} games")
    except Exception as e:  # noqa: BLE001
        out.append(f"MongoDB: NOT ANSWERING ({type(e).__name__})")
    try:
        version = open(VERSION, encoding="utf-8").read()
        m = re.search(r'commit = "([0-9a-f]+)"', version)
        d = re.search(r'date = "([^"]+)"', version)
        out.append(f"Running commit: {m.group(1)[:10] if m else '?'} ({d.group(1) if d else '?'})")
    except OSError:
        out.append("Running commit: unknown")
    load = os.getloadavg()
    out.append(f"Load (1/5/15 min): {load[0]:.2f} {load[1]:.2f} {load[2]:.2f} on {os.cpu_count()} cores")
    try:
        mem = dict(re.findall(r"^(\w+):\s+(\d+) kB", open("/proc/meminfo").read(), re.M))
        out.append(f"Memory: {int(mem['MemAvailable']) // 1024} MB free of {int(mem['MemTotal']) // 1024} MB")
    except (OSError, KeyError):
        pass
    st = os.statvfs("/")
    out.append(f"Disk /: {st.f_bavail * st.f_frsize // 2**30} GB free of {st.f_blocks * st.f_frsize // 2**30} GB")
    return "\n".join(out)


if __name__ == "__main__":
    mcp.run(
        "streamable-http",
        host="127.0.0.1",
        port=PORT,
        streamable_http_path="/mcp",
        stateless_http=True,
        # requests arrive through nginx with the public host name; the secret path is the protection
        transport_security=TransportSecuritySettings(enable_dns_rebinding_protection=False),
    )
