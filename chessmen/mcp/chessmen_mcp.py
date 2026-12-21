"""chess.men statistics MCP: read-only questions about one playground (dev.chess.men or play.chess.men).

For Chacha, Claude and ChatGPT (decided 2026-12-15). It answers a fixed set of questions; it never writes and
never gives out what players must not see:
  - no account numbers, user ids, usernames, ratings, IP addresses, sessions or e-mail addresses;
  - players are described only as "person", "guest" or "AI Player · <strength>".
  - one exception (CM-P013): get_internal_rating shows the hidden ratings of ONE authorized account (the
    get_recent_games allow-list) on request; it never lists other members (chessmen_mcp_ratings.py).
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
  CM_CI_STATUS  Chess Intelligence status address (current version, for ai_game_analysis)
  CM_STOCKFISH  the AI Player's Stockfish binary (its file name is shown, nothing else)
  CM_PORT       9670
  CM_LILA_CONF  lila's settings file, for bands, ladder, relief and internal-rating (default: this environment's)
OAuth (TASK #016 phase 1, chessmen_mcp_auth.py): on when CM_PUBLIC_URL is set; then also CM_SIGNIN_URL, CM_PASS_AUD,
  CM_SITE_KEY_ID, CM_SITE_KEY_FILE, CM_MCP_ADMINS, CM_STATE_DIR, CM_AUDIT. Without it the MCP has no sign-in (only for
  a copy that isn't published).
"""

from __future__ import annotations

import datetime as dt
import glob
import gzip
import statistics
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

from pymongo import MongoClient
from mcp.server.mcpserver import MCPServer
from mcp.server.transport_security import TransportSecuritySettings

HOME = os.path.expanduser("~")
ENV = os.environ.get("CM_ENV", "dev")
ENV_NAME = "production" if ENV == "prod" else "development"  # TASK #031: shown in every answer
# TASK #031 emergency switch: while this file exists every tool answers "switched off" (no restart needed)
OFF_FILE = os.environ.get("CM_OFF_FILE", "")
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
CI_STATUS = os.environ.get("CM_CI_STATUS", "https://tbase.chess.stream/ci.ashx?action=status")
STOCKFISH = os.environ.get("CM_STOCKFISH", "")

STATUS = {
    10: "created", 20: "started", 25: "aborted", 30: "checkmate", 31: "resignation", 32: "stalemate",
    33: "left the game", 34: "draw", 35: "out of time", 36: "cheat", 37: "no start", 38: "unknown finish",
    39: "insufficient material", 60: "variant end",
}
SOURCE = {1: "lobby", 2: "friend challenge", 3: "AI (upstream)", 4: "API", 5: "tournament", 6: "from position",
          7: "import", 9: "import", 10: "simul", 12: "quick pairing", 13: "swiss"}
PROFILES = {1: "Beginner", 2: "Casual", 3: "Intermediate", 4: "Advanced", 5: "Expert"}
# CM-P024: the levels as lila names them (persona difficulty, "member-" removed): easy = the relief level between
# beginner and casual (CM-P011b), master = band 6 above expert (CM-P021; it plays aiLevel 5, so only the persona
# record tells it apart). Order for sorting.
LEVELS = ["beginner", "easy", "casual", "intermediate", "advanced", "expert", "master"]


def _difficulty(gid: str) -> str | None:
    """the AI level lila recorded for the game (persona difficulty), None before persona records"""
    rec = DB.chessmen_ci_persona.find_one({"_id": gid}, {"difficulty": 1, "strategy": 1})
    if not rec:
        return None
    if str(rec.get("strategy", "")).startswith("queenOdds@"):
        return "queen-odds"
    return rec.get("difficulty")


def _level_label(difficulty: str | None, level: int = 0) -> str:
    """level name: the persona difficulty without "member-" (easy, master, member-L3 -> L3), else from aiLevel"""
    if difficulty:
        return difficulty[len("member-"):] if difficulty.startswith("member-") else difficulty
    return PROFILES.get(level % 10, "?").lower() if level >= 100 else "?"
SPEED_ORDER = ["bullet", "blitz", "rapid", "classical", "correspondence", "untimed"]


def _header() -> str:
    return f"[chess.men {ENV_NAME} ({HOST}), {dt.datetime.now(dt.timezone.utc):%Y-%m-%d %H:%M} UTC]\n"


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


def _side(p: dict | None, difficulty: str | None = None) -> str:
    """person (a member), guest or AI Player. A member's side carries a rating field: only its presence is
    tested, the value is never read or shown."""
    p = p or {}
    level = p.get("ai")
    if level:
        if level >= 100:  # Chess Intelligence: 100 + 10 x personality + profile (lila.core.chessmenAi)
            return f"AI Player · {_level_label(difficulty, level).capitalize()}"  # CM-P024: easy, master
        return f"AI Player · level {level}"
    return "person" if "e" in p else "guest"


def _sides(g: dict) -> tuple[str, str]:
    ai = max((g.get("p0") or {}).get("ai") or 0, (g.get("p1") or {}).get("ai") or 0) >= 100
    d = _difficulty(g["_id"]) if ai and g.get("_id") else None  # CM-P024
    return _side(g.get("p0"), d), _side(g.get("p1"), d)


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


PUBLIC_URL = os.environ.get("CM_PUBLIC_URL", "").rstrip("/")
_auth: dict = {}
if PUBLIC_URL:
    from mcp.server.auth.settings import AuthSettings, ClientRegistrationOptions, RevocationOptions

    import chessmen_mcp_auth as cm_auth

    _provider = cm_auth.Provider()
    _auth = dict(
        auth_server_provider=_provider,
        auth=AuthSettings(
            issuer_url=PUBLIC_URL,
            resource_server_url=f"{PUBLIC_URL}/mcp",
            client_registration_options=ClientRegistrationOptions(enabled=True),
            revocation_options=RevocationOptions(enabled=True),
            validate_token_resource=False,  # tokens are issued only by this server, for this server
        ),
    )

mcp = MCPServer(
    f"chess.men statistics ({ENV})",
    instructions=(
        "Read-only statistics and diagnostics of the chess.men playground "
        f"({ENV}). No player identities or ratings are available by design."
    ),
    **_auth,
)


def _labelled(fn):
    """TASK #031: the emergency switch (CM_OFF_FILE) and the environment on every answer."""
    import functools
    import json

    @functools.wraps(fn)
    def wrapper(*args, **kwargs):
        if OFF_FILE and os.path.exists(OFF_FILE):
            return _header() + "This MCP is switched off for now (emergency switch). Ask Chacha."
        out = fn(*args, **kwargs)
        if isinstance(out, str) and not out.startswith("[chess.men ") and not out.startswith("{"):
            out = _header() + out
        elif isinstance(out, dict):
            out = {"environment": ENV_NAME, "site": HOST, **out}
        elif isinstance(out, list):
            out = json.dumps({"environment": ENV_NAME, "site": HOST, "items": out}, default=str, ensure_ascii=False)
        return out

    return wrapper


def tool():
    """@mcp.tool(), with the environment label, the off switch and (when OAuth is on) an audit line per call."""

    def deco(fn):
        fn = _labelled(fn)
        return mcp.tool()(cm_auth.audited(fn) if PUBLIC_URL else fn)

    return deco


if PUBLIC_URL:
    from starlette.requests import Request
    from starlette.responses import HTMLResponse, RedirectResponse

    @mcp.custom_route("/callback", methods=["GET"])
    async def signin_callback(request: Request):
        """Back from the chess.men site's sign-in with its one-minute pass."""
        target, message = _provider.finish_signin(request.query_params.get("pass", ""))
        if target:
            return RedirectResponse(target, status_code=302, headers={"Referrer-Policy": "no-referrer",
                                                                      "Cache-Control": "no-store"})
        return HTMLResponse(f"<!doctype html><meta charset=utf-8><title>chess.men</title><p>{message}</p>",
                            status_code=403, headers={"Cache-Control": "no-store"})


@tool()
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


@tool()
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


@tool()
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


@tool()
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


@tool()
def ai_report(hours: int = 24) -> str:
    """AI Player summary for the last `hours` hours (max 720): games, how they ended, thinking-time statistics per
    time control, retries and technical failures (chessmen/tools/ai_report.py)."""
    return _run_tool("ai_report.py", ["--hours", str(max(1, min(hours, 720))), *_log_files()])


@tool()
def ai_game(game_id: str) -> str:
    """Move-by-move AI Player diagnostics of one game: requested and actual thinking time, engine and queue time,
    retries (chessmen/tools/ai_report.py --game)."""
    gid = game_id.strip().split("/")[-1][:8]
    if not re.fullmatch(r"[A-Za-z0-9]{8}", gid):
        return "Give the 8-character game id."
    return _run_tool("ai_report.py", ["--game", gid, *_log_files()])


@tool()
def waiting(days: int = 1) -> str:
    """Quick Pairing waiting statistics per UTC day for the last `days` days (max 30): searches, pairings with a
    person, AI fallbacks, cancellations, waiting times (chessmen/tools/wait_report.py)."""
    return _run_tool("wait_report.py", [*_log_files(), "--days", str(max(1, min(days, 30)))])


# ---------------------------------------------------------------- game investigation (TASK #016 phase 2)
# Everything below reads recorded data only: lila's game record, lila's own PGN export (with clocks) and the
# cmai / cmwait lines lila writes to its log. What isn't recorded is said to be unavailable, never guessed.
# docs/MCP_PRODUCT_INTELLIGENCE.md in the fork folder lists each field and where it comes from.

_KV = re.compile(r"(\w+)=(\S+)")
# FEN and SetUp (TASK #027 phase 1.2): a game from a position (queen odds, practice, "Surprise me") cannot be replayed
# in other chess software without its start; lila's export has them, we kept them out by mistake
_PGN_HEADERS = ("Event", "Site", "Date", "Result", "UTCDate", "UTCTime", "Variant", "TimeControl", "ECO", "Opening",
                "Termination", "FEN", "SetUp")
_SAN_CLK = re.compile(r"([A-Za-z][^\s{}()]*) \{ \[%clk (\d+):(\d\d):(\d\d)\] \}")
MISTAKE_CP, BLUNDER_CP = 100, 300  # our own thresholds for the summary (documented), applied to recorded lossCp


def _gid(game_id: str) -> str | None:
    gid = game_id.strip().rstrip("/").split("/")[-1][:8]
    return gid if re.fullmatch(r"[A-Za-z0-9]{8}", gid) else None


def _open(f: str):
    return gzip.open(f, "rt", encoding="utf-8", errors="replace") if f.endswith(".gz") else open(
        f, encoding="utf-8", errors="replace")


def _log_events(kind: str, needle: str) -> list[dict]:
    """key=value events of one log kind (cmai or cmwait) whose line contains `needle`, oldest first."""
    out = []
    for f in _log_files():
        try:
            with _open(f) as fh:
                for line in fh:
                    if kind in line and needle in line:
                        i = line.find(kind + " t=")
                        if i >= 0:
                            out.append(dict(_KV.findall(line[i + len(kind):])))
        except OSError:
            continue
    out.sort(key=lambda e: e.get("t", ""))
    return out


def _pgn(gid: str, g: dict) -> tuple[str, list[tuple[str, int]]]:
    """lila's own PGN export with clocks, with only safe headers kept and the players named by role.
    Returns (pgn, [(san, clock seconds after the move)])."""
    req = urllib.request.Request(f"{LILA_URL}/game/export/{gid}?clocks=true&evals=false&opening=true&literate=false",
                                 headers={"Host": HOST})
    with urllib.request.urlopen(req, timeout=15) as r:
        text = r.read().decode("utf-8", errors="replace")
    white, black = _sides(g)
    heads, body = [], []
    for line in text.splitlines():
        m = re.match(r'\[(\w+) "(.*)"\]$', line)
        if m:
            if m.group(1) in _PGN_HEADERS:
                heads.append(line)
        elif line.strip():
            body.append(line.strip())
    movetext = " ".join(body)
    moves = [(m.group(1), int(m.group(2)) * 3600 + int(m.group(3)) * 60 + int(m.group(4)))
             for m in _SAN_CLK.finditer(movetext)]
    pgn = "\n".join(heads[:1] + [f'[White "{white}"]', f'[Black "{black}"]'] + heads[1:]) + "\n\n" + movetext
    return pgn, moves


def _mmss(sec: float) -> str:
    sec = int(round(sec))
    return f"{sec // 60}:{sec % 60:02d}"


def _pct(values: list[float], p: float) -> float:
    v = sorted(values)
    if not v:
        return float("nan")
    k = (len(v) - 1) * p
    lo = int(k)
    return v[lo] + (v[min(lo + 1, len(v) - 1)] - v[lo]) * (k - lo)


def _wait_for(g: dict, tc: str) -> str:
    """Quick Pairing wait of this game. The waiting log doesn't name the game yet: the search is matched by
    its time control and its pairing time (within 3 s before the game was created)."""
    if g.get("so") not in (1, 12):
        return "not a Quick Pairing game"
    created = g["ca"].replace(tzinfo=dt.timezone.utc) if g["ca"].tzinfo is None else g["ca"]
    best = None
    for e in _log_events("cmwait", f"tc={tc}"):
        if e.get("ev") not in ("ai", "paired"):
            continue
        try:
            t = dt.datetime.fromisoformat(e["t"][:26].rstrip("Z") + "+00:00")
        except (KeyError, ValueError):
            continue
        d = (created - t).total_seconds()
        if -0.5 <= d <= 3 and (best is None or abs(d) < best[0]):
            best = (abs(d), e)
    if not best:
        return "not available (no matching search in the waiting log)"
    e = best[1]
    how = "AI Player fallback" if e.get("ev") == "ai" else "paired with a person"
    return (f"{float(e.get('wait', 'nan')):.1f} s, {how} (reconstructed: matched by time control and pairing time, "
            f"{best[0]:.2f} s before the game was created)")


@tool()
def game_details(game_id: str) -> str:
    """Everything recorded about one game, by its 8-character public id: date and time, time control, duration,
    moves, result and how it ended, person / guest / AI Player, PGN with clocks (players named only by role),
    clock history, and the Quick Pairing waiting time. No identities, aliases or ratings."""
    gid = _gid(game_id)
    if not gid:
        return "Give the 8-character game id, for example Gxd4zMV7."
    g = DB.game5.find_one({"_id": gid}, {"s": 1, "t": 1, "c": 1, "cd": 1, "so": 1, "ca": 1, "ua": 1, "w": 1,
                                          "p0": 1, "p1": 1, "ra": 1, "v": 1, "if": 1})
    if not g:
        return f"No game {gid} on {ENV}."
    white, black = _sides(g)
    tc, speed = _clock(g)
    plies = g.get("t", 0)
    out = [_header() + f"Game {gid}: https://{HOST}/{gid}",
           "Source of each line: [recorded] = lila's game record, PGN export or log; [reconstructed] = derived.",
           f"[recorded] Kind: {_kind(g)}" + (" (from a set position)" if g.get("if") else ""),
           f"[recorded] Human vs AI: {'yes' if 'AI' in white + black else 'no'} (White: {white}; Black: {black})",
           f"[recorded] Time control: {tc} ({speed}), {'rated' if g.get('ra') else 'casual'}",
           f"[recorded] Started: {g['ca']:%Y-%m-%d %H:%M:%S} UTC; last move: {g.get('ua', g['ca']):%Y-%m-%d %H:%M:%S} UTC",
           f"[recorded] Duration (start to last move): {_mmss((g.get('ua', g['ca']) - g['ca']).total_seconds())}",
           f"[recorded] Moves: {(plies + 1) // 2} ({plies} half-moves)",
           f"[recorded] Result: {_result(g)}",
           f"Quick Pairing wait: {_wait_for(g, tc)}"]
    try:
        pgn, moves = _pgn(gid, g)
        if moves:
            out.append("\n[recorded] Clock after each move (m:ss), White | Black:")
            for i in range(0, len(moves), 2):
                w = moves[i]
                b = moves[i + 1] if i + 1 < len(moves) else None
                out.append(f"{i // 2 + 1:>3}. {w[0]:<8} {_mmss(w[1]):>5}" + (f" | {b[0]:<8} {_mmss(b[1]):>5}" if b else ""))
        else:
            out.append("\nClock history: not available for this game")
        out.append("\n[recorded] PGN:\n" + pgn)
    except Exception as e:  # noqa: BLE001
        out.append(f"\nPGN and clocks: not available ({type(e).__name__})")
    return "\n".join(out)


def _ai_settings() -> list[str]:
    out = []
    try:
        # Cloudflare refuses Python's default User-Agent
        req = urllib.request.Request(CI_STATUS, headers={"User-Agent": "chessmen-mcp/1"})
        with urllib.request.urlopen(req, timeout=5) as r:
            m = re.search(r'"algorithmVersion"\s*:\s*"([^"]+)"', r.read().decode("utf-8", "replace"))
        out.append(f"Chess Intelligence version now: {m.group(1) if m else 'unknown'}")
    except Exception as e:  # noqa: BLE001
        out.append(f"Chess Intelligence version now: not reachable ({type(e).__name__})")
    if STOCKFISH:
        out.append(f"Stockfish binary now: {os.path.basename(STOCKFISH)}")
    return out


@tool()
def ai_game_analysis(game_id: str) -> str:
    """AI Player analysis of one game, from what lila recorded for every AI move: candidate rank chosen,
    centipawn loss, kind of decision, timing flags, requested and actual thinking time, clock, adaptive defence;
    then a summary (choice distribution, average loss, mistakes and blunders, thinking-time percentiles, forced
    moves). Fields that were not recorded are reported as unavailable, never reconstructed."""
    gid = _gid(game_id)
    if not gid:
        return "Give the 8-character game id, for example Gxd4zMV7."
    g = DB.game5.find_one({"_id": gid}, {"p0": 1, "p1": 1, "c": 1, "cd": 1, "ca": 1, "s": 1, "w": 1, "t": 1, "so": 1})
    if not g:
        return f"No game {gid} on {ENV}."
    ai_white = ((g.get("p0") or {}).get("ai") or 0) >= 100
    if not ai_white and ((g.get("p1") or {}).get("ai") or 0) < 100:
        return _header() + f"Game {gid} was not played against the AI Player."
    events = _log_events("cmai", f"game={gid}")
    start = next((e for e in events if e.get("ev") == "start"), {})
    end = next((e for e in events if e.get("ev") == "end"), {})
    moves = [e for e in events if e.get("ev") == "move"]
    sans: list[str] = []
    try:
        sans = [m[0] for m in _pgn(gid, g)[1]]
    except Exception:  # noqa: BLE001
        pass
    tc = _clock(g)[0]
    out = [_header() + f"AI Player analysis of game {gid} (AI plays {'White' if ai_white else 'Black'}, {tc})",
           "[recorded] = written by lila for this game; [now] = current settings, NOT recorded for this game."]
    out.append("\nConfiguration")
    out.append(f"[recorded] Difficulty profile: {start.get('profile', 'not recorded')}")
    out.append(f"[recorded] Thinking-time personality: {start.get('personality', 'not recorded')}")
    out.append(f"[recorded] Opponent: {start.get('who', 'not recorded')}")
    out += ["[now] " + line for line in _ai_settings()]
    out.append("Not recorded for this game: Chess Intelligence version, Stockfish version, search settings "
               "(time per search, number of candidates), adaptive defence settings.")
    if not moves:
        out.append("\nNo move diagnostics were recorded for this game (diagnostics off, or the log was rotated away).")
        return "\n".join(out)
    defense_on = any("defense" in m or "evalCp" in m for m in moves)
    out.append("\nMoves [recorded]. rank = the engine candidate chosen (1 = best); loss = centipawns below the best "
               "candidate; think = requested thinking time; actual = time from the human's move to the AI's move.")
    head = "  ply  no  SAN       move    rank  loss  kind          tempo   flags              think  actual  clock"
    if defense_on:
        head += "  eval  defence"
    out.append(head)
    for m in moves:
        ply = int(m.get("ply", "0"))
        san = sans[ply] if ply < len(sans) else "?"
        row = (f"  {ply:>3} {ply // 2 + 1:>3}{'.' if ply % 2 == 0 else '…'} {san:<8} {m.get('move', '?'):<7}"
               f"{m.get('rank', '-'):>5} {m.get('lossCp', '-'):>5}  {m.get('category', '-'):<12} {m.get('tempo', '-'):<7}"
               f" {m.get('flags', '-'):<18} {int(m.get('thinkMs', 0)) / 1000:>5.1f}s {int(m.get('elapsedMs', 0)) / 1000:>6.1f}s"
               f" {_mmss(int(m.get('clockBeforeMs', 0)) / 1000):>6}")
        if defense_on:
            row += f"  {m.get('evalCp', '-'):>5}  {m.get('defense', '-')}"
        out.append(row)
    out.append("Not recorded per move: the list of candidates with their evaluations, the best and the chosen "
               "evaluation, and the selection reason (Chess Intelligence chooses by weighted random among candidates).")

    ranks = [int(m["rank"]) for m in moves if m.get("rank", "").isdigit()]
    losses = [int(m["lossCp"]) for m in moves if re.fullmatch(r"-?\d+", m.get("lossCp", ""))]
    thinks = [int(m["thinkMs"]) / 1000 for m in moves if m.get("thinkMs", "").isdigit()]
    actual = [int(m["elapsedMs"]) / 1000 for m in moves if m.get("elapsedMs", "").isdigit()]
    n = len(moves)
    pc = lambda k: f"{k} ({100 * k / max(1, len(ranks)):.0f}%)"  # noqa: E731
    run = longest = 0
    for x in losses:
        run = run + 1 if x >= BLUNDER_CP else 0
        longest = max(longest, run)
    forced = sum(1 for m in moves if m.get("category") == "forced")
    out.append(f"\nSummary [derived from the recorded moves; mistake = loss {MISTAKE_CP}-{BLUNDER_CP - 1} cp, blunder = {BLUNDER_CP}+ cp]")
    out.append(f"AI moves: {n}; first choice {pc(ranks.count(1))}; second or third {pc(sum(1 for r in ranks if r in (2, 3)))}; "
               f"fourth or lower {pc(sum(1 for r in ranks if r >= 4))}")
    if losses:
        out.append(f"Centipawn loss: average {statistics.mean(losses):.0f}, median {statistics.median(losses):.0f}; "
                   f"mistakes {sum(1 for x in losses if MISTAKE_CP <= x < BLUNDER_CP)}, blunders {sum(1 for x in losses if x >= BLUNDER_CP)}, "
                   f"longest run of blunders {longest}")
    if thinks:
        out.append(f"Requested thinking time: median {statistics.median(thinks):.1f}s, p75 {_pct(thinks, .75):.1f}s, "
                   f"p90 {_pct(thinks, .9):.1f}s, min {min(thinks):.1f}s, max {max(thinks):.1f}s")
    if actual:
        out.append(f"Actual time per AI move: median {statistics.median(actual):.1f}s, p90 {_pct(actual, .9):.1f}s")
    out.append(f"Forced moves: {forced} ({100 * forced / n:.0f}%); retries: {sum(int(m.get('retries', 0)) for m in moves)}")
    kinds: dict[str, int] = {}
    for m in moves:
        kinds[m.get("category", "-")] = kinds.get(m.get("category", "-"), 0) + 1
    out.append("Kinds of decision: " + ", ".join(f"{k} {v}" for k, v in sorted(kinds.items(), key=lambda kv: -kv[1])))
    ch = _chances(gid)  # CM-P039
    if ch:
        out.append(f"\nPlanted chances [recorded, CM-P039]: {ch['planted']}; probe moments with engine searches "
                   f"{ch['searchMoments']}, extra engine time {ch['extraEngineMs'] / 1000:.1f}s")
        for c in ch["chances"]:
            sol = " ".join(c.get("solution") or [])
            out.append(f"  ply {c['ply']} AI {c.get('san') or c.get('move')}: solution {sol}; length {c.get('length')}, "
                       f"first move {c.get('firstKind')}, shallow search {'finds' if c.get('shallowFound') else 'misses'} it, "
                       f"difficulty {c.get('difficulty')} (band {c.get('band')}){' relief' if c.get('relief') else ''}; "
                       f"player gain {c.get('playerGainCp')} cp, gap {c.get('gapCp')} cp -> {c['result']}"
                       + (f", plies to find {c['pliesToFind']}" if c.get("pliesToFind") else ""))
        out.append("  Statuses per AI move: " + ", ".join(f"{k} {v}" for k, v in sorted(ch["decisionStatuses"].items())))
    if end:
        out.append(f"[recorded] End: {end.get('result', '?')} by {end.get('reason', '?')} after {end.get('plies', '?')} half-moves; "
                   f"clocks left: AI {_mmss(int(end.get('aiClockMs', 0)) / 1000)}, human {_mmss(int(end.get('humanClockMs', 0)) / 1000)}")
    return "\n".join(out)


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


@tool()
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


def _lila_started() -> tuple[str | None, str]:
    """CM-P024: when lila was last (re)started: systemd's lila unit (INDRA), else the process in CM_LILA_PID (Bima)."""
    try:
        r = subprocess.run(["systemctl", "show", "lila", "--property=ActiveEnterTimestamp", "--value"],
                           capture_output=True, text=True, timeout=5)
        if r.returncode == 0 and r.stdout.strip() and r.stdout.strip() != "n/a":
            return r.stdout.strip(), "systemd lila.service"
    except (OSError, subprocess.SubprocessError):
        pass
    try:
        pid = open(os.environ.get("CM_LILA_PID", f"{HOME}/lila-fork/logs/lila.pid"), encoding="utf-8").read().strip()
        if pid.isdigit():
            r = subprocess.run(["ps", "-o", "lstart=", "-p", pid], capture_output=True, text=True, timeout=5)
            if r.stdout.strip():
                return f"{r.stdout.strip()} {time.strftime('%Z')}", "lila process start"
    except (OSError, subprocess.SubprocessError):
        pass
    return None, ""


@tool()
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
    started, how = _lila_started()
    out.append(f"lila last restart: {started} ({how})" if started else "lila last restart: unknown")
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


# ---------------------------------------------------------------------------------------------------------------
# Chess Intelligence observability (TASK #022 phase 0, lila-fork/docs/CI_OBSERVABILITY.md): JSON answers for
# independent analysis. Data: lila's decision log (chessmen_ci_move, chessmen_ci_game, chessmen_ci_config,
# chessmen_ci_meta), the game record (game5) and lila's PGN export. Only finished games; never identities.
# ---------------------------------------------------------------------------------------------------------------

CI_CONVENTIONS = {
    "queenOdds": "TASK #027: games with persona strategy queenOdds@1 (CI-QO). decision.plan (per move) holds tbase's plan: "
                 "mode opening/full, source Book / OpeningHeuristic / Stockfish, strategy.book (status unavailable = "
                 "played without the opening book, miss = no entry, hit, rejected; the book's moves with their evidence n, "
                 "opponents, share, accepted and reason), strategy.transition (reason move-limit or recovered, at which AI "
                 "move and ply), strategy.recovery, strategy.material {ai, opponent, balance} in pawns from the AI's side, "
                 "evalCp and improvementCp from the AI's side. Candidate features: develop, castle, king, center, check, "
                 "threat, trade, loose, kingPawn; strategyFactor = the weight multiplier they gave.",
    "evaluation": "centipawns (cp) from the AI's side, the side to move when it decided: + = good for the AI. "
                  "mate n: n > 0 the AI mates in n moves, n < 0 the AI is mated in n moves (Stockfish UCI scores).",
    "lossCp": "how much worse than Stockfish's best candidate, in cp, from the AI's side; capped at the settings' lossCapCp. "
              "Mates count as mateValue - mateStepCp x n (see the settings).",
    "weight": "the candidate's chance in the draw that chose the move, 0..1 (0 = could not be chosen).",
    "rolls": "the random numbers actually drawn for this decision, 0..1; -1 = not drawn. mate < mateFindRate plays a "
             "forced mate; mistake < decision.defense mistakeRate (or the profile's) makes a deliberate mistake if one "
             "is available; pick = where the weighted draw landed; limit = rounds a fractional defence limit up.",
    "excludedBy": "the first rule that removed the candidate: walks-into-mate, not-a-mate, mate-missed, keep-winning, "
                  "defense-limit, not-in-mistake-range, over-loss-limit, rank-beyond-groups. Absent = it stayed possible.",
    "times": "milliseconds. intendedMs = CI's thinking time; elapsedMs = from the start of the AI's turn handling to the "
             "move (includes engine, CI and waiting); waitMs = the part spent waiting; ciMs = the CI call incl. network; "
             "engine.searchMs/queueMs = Stockfish search and queue time; clockBeforeMs = the AI's clock when it began.",
    "ply": "half-move number of the position the AI decided in, from 0 (White's first move = ply 0).",
    "phase": "lila's rule: endgame when <= 6 queens/rooks/bishops/knights remain in all; opening before ply 20; else middlegame.",
    "persona": "TASK #024 phase 2: the AI's identity for the whole game, chosen once when the game was created: strength "
               "(profile) and thinking personality (from aiLevel), playing personality, strategy and decision algorithm "
               "(key@version), tbase's settings version pinned at creation, origin (new-game, rematch, substitution) with "
               "the game it came from. status recorded = from chessmen_ci_persona; derived = no record (a game created "
               "before phase 2): the CI-1.3 baseline, nothing stored. Internal: never shown to players.",
    "persona.sent": "true = the request to Chess Intelligence carried the ci block (persona and game context); false = a "
                    "CI-1.3 request, and fallbacks says why. applied = what tbase actually used; channel = the environment "
                    "tbase gives lila's server (dev / prod, from its address, never from the request).",
    "persona.fallbacks": "persona-off / send-ci-off (lila switches), capabilities-unknown (tbase's capabilities not read "
                         "yet), ci-switched-off-at-tbase, persona-unsupported:<id> (tbase cannot play it, or not on this "
                         "channel), ci-refused:<code> (tbase refused the block: the move was asked again without it), "
                         "ci-disabled (tbase's emergency switch), config-not-pinned / config-changed (tbase's settings "
                         "version is not the one pinned for the game: the current one played), channel-mismatch:<channel>.",
    "persona.context": "the game context lila kept: recovery fresh (in memory since the first AI move), restored (rebuilt "
                       "from the decision log after a lila restart, nothing missing), partial (rebuilt, missingPlies had no "
                       "record), unavailable (earlier AI moves, none recorded). evalHistory = evaluations sent; recentLosses "
                       "= losses the mistake cooldown counted; opponentBand = the opponent's strength band 1-5 (from the "
                       "hidden rating) or unknown (guests); opponentRating (CM-P003, where logged) = the human's hidden "
                       "rating for this speed when the game started: internal only, never shown to players, no identity.",
    "persona.eval": "the AI's evaluation when it decided: Stockfish's best line, from the AI's side (cp or mate n).",
    "resign": "CM-P031b: a character with a resign rule (decision.resign, every AI move of such a game): thresholdCp, "
              "movesInRow, minOpponentClockS (the rule, from the tbase profile); streak = the AI's own moves in a row "
              "with its evaluation at or below thresholdCp (this move included), evalCp = this move's evaluation "
              "(AI's side, a mate = +/-100000), opponentClockMs, moveNumber, decision: play, clock (lost long enough "
              "but the opponent is under minOpponentClockS: plays on), roll (CM-P031b note: the rule fired but the "
              "probability roll said play on) or resign (the AI resigned instead of playing this move; move.uci is the "
              "move it would have played). probability = the chance to resign once the rule fires (per speed), roll = "
              "the draw (resign when roll < probability), drawn ONCE per lost streak (CM-P031c: every move of the streak "
              "has the same roll; streakStartPly = the streak's first ply; a new streak starts after the eval climbs "
              "above thresholdCp). The game then ends Resign, reason ai-resigned.",
    "linkErrors": "CM-P030 (tbase thinking.linkErrors, DEV only for now): errors where humans make them. Per decision in "
                  "timing: critical = {score 0-1 (gap to the 2nd move, moves within 50 cp, tactics, hanging pieces, eval "
                  "swing), critical (only one move within criticalGapCp, 100 cp), gapCp (2nd move's distance), close (moves "
                  "within 50 cp), missRate (critical: the miss chance used), quietMistakeRate (quiet: the deliberate-mistake "
                  "rate used), missDrawn (the miss roll hit), missSkipped (no other move within mistakeMaxLossCp)}; "
                  "criticalMiss = in a critical position the played move was not the critical one; clockPressure = the AI's "
                  "own clock under 15 s bullet, 30 s blitz, 60 s rapid (misses x1.5, more snaps); thinkMode = snap, normal "
                  "or long. A drawn miss has decision.reason mistake (it counts for the per-game mistake cap). Absent = the "
                  "step did not run (switch off, a mate, relief generosity, or a profile without a linkErrors block).",
    "character": "CM-P028: a CHARACTER is a clone of a real player's style and strength (the first one: e4cool, "
                 "Chacha's Lichess games); a PERSONA (A-F, O) is a defined AI. persona.character = e4cool, the level "
                 "character-e4cool-<speed> (strength Lichess - 300: bullet 1200, blitz 1420, rapid 1600, classical "
                 "1700), its own book (book.name e4cool, 13 plies). decision.style = the style rules: checks (checking "
                 "moves within 30 cp of the best get x1.3 weight; checkMoves), queenMate (in a won endgame with 10 or "
                 "fewer pieces queen moves get x2; queenActive, queenMoves), endgameTempo (0.7x thinking time with 10 "
                 "or fewer pieces; tempoApplied); fired = the rules the played move had. Testers only, never in "
                 "matchmaking or relief; the character has its own AI rating per speed.",
    "book": "CM-P022: persona.book = the game's opening persona A-F, drawn by lila per standard game (a rematch keeps "
            "it). decision.bookMove = true when the move came from an opening book. decision.book = tbase's book step: "
            "kind persona (CM-P017 books A-F, or O for the lower levels) or master (mainline-1), name = the book played, "
            "persona = the game's letter, depth = the profile's book plies, status hit / rejected (every book move more "
            "than personaBooks.maxLossCp behind Stockfish's best) / miss (position not in the book) / past-depth / "
            "no-persona / loading (books still loading after a tbase start: normal play) / unavailable / off; moves = "
            "book moves there, usable = those within the limit, played. CM-P022b: status check = the book's move was "
            "not among Stockfish's lines; lila then searched it alone with the same budget (decision.bookCheck: move, "
            "cp or mate, searchMs, result played / rejected / failed) and asked again (book.checked). CM-P022c: "
            "result rejected with bookPlayed = the checked move was too far behind and another book move was played "
            "instead (records before CM-P022c said played there). Master plays the game's persona book first (depth "
            "13); book.fallbackFrom (e.g. F:miss) = the persona book had no entry and master's mainline-1 was used. "
            "CM-P035 (memory books, e.g. e4cool's CM-P034 book): book.confidence low / normal and book.count = times "
            "the position was reached in the player's games; in a low-confidence position tbase rolls once: "
            "book.lowRoll < book.lowChance (the book's suggested chance, e4cool 0.64) plays the book as usual (still "
            "within 50 cp), else status low-skip and the normal steps decide. game.memoryBook sums this per game.",
}


def _json(obj: dict) -> str:
    import json
    head = {"environment": ENV_NAME, "env": ENV, "site": HOST, "generatedAt": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds")}
    return json.dumps({**head, **obj}, default=str, ensure_ascii=False)


def _ci_color(g: dict) -> str | None:
    if ((g.get("p0") or {}).get("ai") or 0) >= 100:
        return "white"
    if ((g.get("p1") or {}).get("ai") or 0) >= 100:
        return "black"
    return None


def _ci_level(g: dict) -> int:
    return max((g.get("p0") or {}).get("ai") or 0, (g.get("p1") or {}).get("ai") or 0)


def _level_names(level: int, difficulty: str | None = None) -> dict:
    personalities = ["impulsive", "fast", "normal", "thoughtful", "deliberate"]
    out = {"profile": _level_label(difficulty, level),  # CM-P024: easy and master by name
           "personality": personalities[min(4, max(0, (level - 100) // 10))]} if level >= 100 else {}
    if out and difficulty:
        out["difficulty"] = difficulty
        out["aiLevelProfile"] = PROFILES.get(level % 10, "?").lower()  # what aiLevel says (master plays aiLevel 5)
    return out


def _status(g: dict) -> str:
    return STATUS.get(g.get("s", 0), str(g.get("s")))


def _finished_game(game_id: str) -> tuple[str | None, dict | None, str | None]:
    """(gid, game, error): only finished or aborted games; running games are never described."""
    gid = _gid(game_id)
    if not gid:
        return None, None, "Give the 8-character game id or the game's URL, for example Gxd4zMV7."
    g = DB.game5.find_one({"_id": gid}, {"p0": 1, "p1": 1, "c": 1, "cd": 1, "ca": 1, "ua": 1, "s": 1, "w": 1, "t": 1,
                                         "so": 1, "ra": 1, "if": 1})
    if not g:
        return gid, None, f"No game {gid} on {ENV}."
    if g.get("s", 0) < 25:
        return gid, None, f"Game {gid} is still in progress; it is available once it has ended."
    return gid, g, None


def _plies_of(color: str, start: int, plies: int) -> list[int]:
    first = start if (start % 2 == 0) == (color == "white") else start + 1
    return list(range(first, plies, 2))


def _ai_plies(g: dict, ci_game: dict | None) -> list[int]:
    """the plies at which the AI was to move (from its first logged or known ply), up to the last ply played"""
    color = _ci_color(g)
    if not color:
        return []
    start = (ci_game.get("startPly", ci_game.get("firstLoggedPly", 0)) or 0) if ci_game else 0
    return _plies_of(color, start, g.get("t", 0))


def _logged_plies(gid: str) -> list[int]:
    return sorted(d["ply"] for d in DB.chessmen_ci_move.find({"_id": {"$regex": f"^{gid}:"}}, {"ply": 1}))


def _resigned(gid: str):
    """CM-P031b: the AI's resignation by its character's resign rule (None: it did not resign that way)"""
    d = DB.chessmen_ci_move.find_one({"_id": {"$gte": f"{gid}:", "$lt": f"{gid};"}, "decision.resign.decision": "resign"},
                                     {"ply": 1, "decision.resign": 1})
    if not d:
        return None
    rs = (d.get("decision") or {}).get("resign") or {}
    return {"ply": d.get("ply"), "moveNumber": rs.get("moveNumber"), "evalCp": rs.get("evalCp"), "streak": rs.get("streak"),
            "thresholdCp": rs.get("thresholdCp"), "movesInRow": rs.get("movesInRow"),
            "opponentClockMs": rs.get("opponentClockMs"), "minOpponentClockS": rs.get("minOpponentClockS"),
            "probability": rs.get("probability"), "roll": rs.get("roll"),
            "streakStartPly": rs.get("streakStartPly"),
            # CM-P031c: earlier lost streaks where the rule fired but the streak's roll said play on
            "streaksRolledOn": len([x for x in DB.chessmen_ci_move.distinct(
                "decision.resign.streakStartPly", {"_id": {"$gte": f"{gid}:", "$lt": f"{gid};"},
                                                   "decision.resign.decision": "roll"}) if x != rs.get("streakStartPly")])}


def _memory_book(gid: str):
    """CM-P035: the memory book's positions in this game (None: no decision had book confidence)"""
    out = {"bookDecisions": 0, "hits": 0, "normal": 0, "low": 0, "lowPlayed": 0, "lowSkipped": 0, "lowRejected": 0}
    for d in DB.chessmen_ci_move.find({"_id": {"$gte": f"{gid}:", "$lt": f"{gid};"}, "decision.book.confidence": {"$exists": True}},
                                      {"decision.book": 1}):
        b = (d.get("decision") or {}).get("book") or {}
        out["bookDecisions"] += 1
        hit = b.get("status") == "hit"
        out["hits"] += 1 if hit else 0
        if b.get("confidence") == "low":
            out["low"] += 1
            if hit:
                out["lowPlayed"] += 1
            elif b.get("status") == "low-skip":
                out["lowSkipped"] += 1
            elif b.get("lowRoll") is not None:
                out["lowRejected"] += 1  # the roll said play, but no book move was within 50 cp
        else:
            out["normal"] += 1
    return out if out["bookDecisions"] else None


CLOSED_CHANCE = ("solved", "found", "missed", "partial")


def _chances(gid: str):
    """CM-P039: the planted chances of a game and what the player did with each (None: no chance step ran). Per chance:
    the ply, the AI's move, the position before it, the solution (player, AI, player, ...), difficulty (length, first
    move kind, shallow search found it, difficulty 0-4, band 0-4), the player's gain and the gap to the 2nd reply, and
    the result: found (the player played the solution's first move; solved = the whole line), partial (first move found,
    left later), missed, open (the game ended first). pliesToFind = 1 when found at once. Also the probe moments and
    the extra engine time of the chance searches."""
    docs = list(DB.chessmen_ci_move.find({"_id": {"$gte": f"{gid}:", "$lt": f"{gid};"}, "decision.chance": {"$exists": True}},
                                         {"ply": 1, "fen": 1, "move": 1, "decision.chance": 1, "decision.chanceSearch": 1}).sort("_id", 1))
    if not docs:
        return None
    chances, cur = [], None
    moments = engine = rounds = 0
    statuses: dict = {}
    for d in docs:
        c = (d.get("decision") or {}).get("chance") or {}
        cs = (d.get("decision") or {}).get("chanceSearch") or {}
        st = c.get("status", "?")
        key = st if st != "skip" else "skip:" + str(c.get("skip"))
        statuses[key] = statuses.get(key, 0) + 1
        if cs:
            moments += 1
            engine += cs.get("engineMs", 0)
            rounds += cs.get("rounds", 0)
        if st == "planted":
            pl = c.get("planted") or {}
            cur = {"ply": d.get("ply"), "move": (d.get("move") or {}).get("uci"), "san": (d.get("move") or {}).get("san"),
                   "fenBefore": d.get("fen"), "solution": pl.get("solution"), "length": pl.get("length"),
                   "firstKind": pl.get("firstKind"), "shallowFound": pl.get("shallowFound"), "difficulty": pl.get("difficulty"),
                   "band": c.get("band"), "relief": c.get("relief"), "playerGainCp": pl.get("bestCp"), "gapCp": pl.get("gapCp"),
                   "mate": pl.get("mate"), "result": "open", "pliesToFind": None, "foundMoves": 0}
            chances.append(cur)
        elif cur and st in ("defend",) + CLOSED_CHANCE:
            cur["foundMoves"] = c.get("index", 0)
            if c.get("found") and cur["pliesToFind"] is None:
                cur["pliesToFind"] = 1
            if st in CLOSED_CHANCE:
                cur["result"] = {"solved": "solved", "found": "found", "missed": "missed", "partial": "partial"}[st]
                cur = None
            else:
                cur["result"] = "found (defending)"
    return {"planted": len(chances), "chances": chances, "decisionStatuses": statuses,
            "searchMoments": moments, "searchRounds": rounds, "extraEngineMs": engine}


def _link_errors(gid: str):
    """CM-P030: critical positions and misses of the game (None: the step never ran)"""
    out = {"decisions": 0, "critical": 0, "criticalMissed": 0, "missDrawn": 0, "clockPressure": 0,
           "thinkMode": {}, "missedThinkMode": {}, "foundThinkMode": {}}
    for d in DB.chessmen_ci_move.find({"_id": {"$gte": f"{gid}:", "$lt": f"{gid};"}, "timing.critical": {"$exists": True}},
                                      {"timing.critical": 1, "timing.criticalMiss": 1, "timing.thinkMode": 1, "timing.clockPressure": 1}):
        t = d.get("timing") or {}
        c = t.get("critical") or {}
        mode = t.get("thinkMode") or "none"
        out["decisions"] += 1
        out["thinkMode"][mode] = out["thinkMode"].get(mode, 0) + 1
        if t.get("clockPressure"):
            out["clockPressure"] += 1
        if c.get("missDrawn"):
            out["missDrawn"] += 1
        if c.get("critical"):
            out["critical"] += 1
            key = "missedThinkMode" if t.get("criticalMiss") else "foundThinkMode"
            if t.get("criticalMiss"):
                out["criticalMissed"] += 1
            out[key][mode] = out[key].get(mode, 0) + 1
    return out if out["decisions"] else None


def _move_doc(d: dict) -> dict:
    d = dict(d)
    d.pop("_id", None)
    d.pop("g", None)
    return d


PERSONA_FIELDS = ("strength", "thinking", "level", "aiColor", "playing", "strategy", "algorithm", "configVersion",
                  "artifacts", "origin", "from", "firstAiPly", "opponentBand", "start", "timeControl", "speed",
                  "rematchDepth", "v", "at", "event", "opponentRating", "ladder", "ladderBasis", "difficulty",
                  "relief",  # CM-P011: {losses, normal, played} in relief games
                  "book",    # CM-P022: the game's opening-book persona letter A-F (standard games; a rematch keeps it)
                  "character")  # CM-P028: the CHARACTER the AI plays (e4cool), testers' games from /ai?character=


def _persona(gid: str) -> dict:
    """TASK #024 phase 2: the game's persona record, its relationships, never an identity"""
    rec = DB.chessmen_ci_persona.find_one({"_id": gid})
    if not rec:
        return {"status": "none", "note": "No persona record: the game was created before TASK #024 phase 2 or with "
                                          "persona records off; it played the CI-1.3 baseline (balanced@1, standard@1, "
                                          "weighted@1)."}
    out = {"status": "recorded", **{k: rec.get(k) for k in PERSONA_FIELDS if k in rec}}
    origin, frm = rec.get("origin"), rec.get("from")
    if origin == "rematch":
        out["rematchOf"] = frm
    elif origin == "substitution":
        out["substitutionOf"] = frm
    out.pop("from", None)
    out["rematches"] = [d["_id"] for d in DB.chessmen_ci_persona.find({"from": gid, "origin": "rematch"}, {"_id": 1}).limit(20)]
    return out


def _fallback_counts(gid: str) -> dict:
    out: dict = {}
    for d in DB.chessmen_ci_move.find({"_id": {"$gte": f"{gid}:", "$lt": f"{gid};"}}, {"persona.fallbacks": 1, "persona.sent": 1}):
        p = d.get("persona") or {}
        key = "ciBlockSent" if p.get("sent") else ("ciBlockNotSent" if "sent" in p else "beforePhase2")
        out[key] = out.get(key, 0) + 1
        for f in p.get("fallbacks") or []:
            out[f] = out.get(f, 0) + 1
    return out


def _internal_rating(gid: str) -> dict:
    """CM-P004 (dev): the hidden rating change this game made (chessmen_internal_rating), per side: member or AI
    profile, rating and deviation before and after. Internal only, never shown to players; no identities."""
    d = DB.chessmen_internal_rating.find_one({"_id": gid})
    if not d:
        return {"recorded": False, "note": "No internal-rating record: switch off, game before CM-P004, or rated "
                                           "(lila's own rating)."}
    if not d.get("counted"):
        return {"recorded": True, "counted": False, "reason": d.get("reason")}
    return {"recorded": True, "counted": True, "speed": d.get("speed"), "white": d.get("white"), "black": d.get("black"),
            "relief": bool(d.get("relief")), "reliefLosses": d.get("reliefLosses")}  # CM-P011


@tool()  # CM-P024: the decorator had slipped onto _internal_rating (CM-P004), so get_game was not offered
def get_game(game_id: str) -> str:
    """JSON: one finished game by id or URL: PGN with clocks (players named only by role), clock after each move,
    metadata (time control, speed, rated, times), result and termination, whether the AI Player (Chess Intelligence)
    took part, from which ply and how (new game or substitution), its profile, personality, CI and settings
    versions, engine; and whether decision logs exist (available / partial / unavailable). Since TASK #024 phase 2
    also the AI's persona (playing personality, thinking personality, strategy, algorithm, pinned settings version,
    origin, rematch and substitution links), context recoveries after restarts and the fallback counts of its
    requests. Never identities."""
    gid, g, err = _finished_game(game_id)
    if err:
        return _json({"error": err})
    white, black = _sides(g)
    tc, speed = _clock(g)
    w = g.get("w")
    out: dict = {
        "gameId": gid, "url": f"https://{HOST}/{gid}", "kind": _kind(g), "fromPosition": bool(g.get("if")),
        "players": {"white": white, "black": black},
        "timeControl": tc, "speed": speed, "rated": bool(g.get("ra")),
        "createdAt": g["ca"], "lastMoveAt": g.get("ua", g["ca"]), "plies": g.get("t", 0),
        "result": "aborted" if g.get("s") == 25 else ("draw" if w is None else ("white" if w else "black")),
        "termination": _status(g),
    }
    try:
        pgn, moves = _pgn(gid, g)
        out["pgn"] = pgn
        out["clockAfterMoveSeconds"] = [{"ply": i, "san": s, "clock": c} for i, (s, c) in enumerate(moves)]
    except Exception as e:  # noqa: BLE001
        out["pgn"] = None
        out["pgnError"] = type(e).__name__
    out["internalRating"] = _internal_rating(gid)  # CM-P004
    color = _ci_color(g)
    if not color:
        out["ci"] = {"participated": False}
        cont = DB.chessmen_ci_persona.find_one({"from": gid, "origin": "substitution"}, {"_id": 1, "firstAiPly": 1})
        if cont:  # TASK #024 phase 2: the AI Player continued this game for the remaining player
            out["ci"]["continuedAs"] = {"gameId": cont["_id"], "firstAiPly": cont.get("firstAiPly")}
        return _json(out)
    level = _ci_level(g)
    cg = DB.chessmen_ci_game.find_one({"_id": gid}) or {}
    expected = _ai_plies(g, cg or None)
    logged = _logged_plies(gid)
    ci = {"participated": True, "aiColor": color, "level": level, **_level_names(level, _difficulty(gid))}
    if cg:
        ci.update({k: cg.get(k) for k in ("origin", "originalGame", "startPly", "firstLoggedPly", "timeControl", "engine", "end")
                   if cg.get(k) is not None})
        ci["fromPly"] = cg.get("startPly", cg.get("firstLoggedPly"))
        ci["algorithmVersion"] = (cg.get("ci") or {}).get("algorithmVersion")
        ci["configVersions"] = (cg.get("ci") or {}).get("configVersions", [])
        ci["defenseAsked"] = (cg.get("ci") or {}).get("defenseAsked")
    else:
        ci["fromPly"] = expected[0] if expected else None
        ci["notRecorded"] = ["origin", "algorithmVersion", "configVersions", "engine"]
    # TASK #024 phase 2: persona, relationships, context recovery, fallbacks
    ci["persona"] = _persona(gid)
    cont = DB.chessmen_ci_persona.find_one({"from": gid, "origin": "substitution"}, {"_id": 1, "firstAiPly": 1})
    if cont:
        ci["persona"]["continuedAs"] = {"gameId": cont["_id"], "firstAiPly": cont.get("firstAiPly")}
    # CM-P024: relief (CM-P011) as get_ci_decisions shows it: on/off, the member's losses, normal vs played level
    rel = (DB.chessmen_ci_persona.find_one({"_id": gid}, {"relief": 1}) or {}).get("relief")
    ci["relief"] = ({"active": True, "losses": rel.get("losses"), "normal": rel.get("normal"), "played": rel.get("played"),
                     "chance": bool(rel.get("chance"))}  # CM-P039: a strong player's relief: level kept, chances
                    if isinstance(rel, dict) else {"active": False})
    ci["aiResigned"] = _resigned(gid)  # CM-P031b: by the character's resign rule (eval, move number), else None
    ci["linkErrors"] = _link_errors(gid)  # CM-P030: critical positions, misses, think modes (None: step off)
    ci["memoryBook"] = _memory_book(gid)  # CM-P035: memory book positions, low-confidence rolls (None: no such book)
    ci["chances"] = _chances(gid)  # CM-P039: planted chances, found / missed (None: the step never ran)
    ci["contextRecoveries"] = cg.get("contextRecoveries", []) if cg else []
    ci["ciRequests"] = _fallback_counts(gid)
    missing = [p for p in expected if p not in set(logged)]
    ci["decisionLogging"] = {
        "status": "available" if logged and not missing else ("partial" if logged else "unavailable"),
        "aiMoves": len(expected), "logged": len(logged), "missingPlies": missing[:200],
        "note": None if logged else "No decision records: the game was played before decision logging was on, "
                                    "logging was off, or the records passed the retention period.",
    }
    out["ci"] = ci
    return _json(out)


@tool()
def get_ci_decisions(game_id: str, from_ply: int = 0, to_ply: int = 9999, limit: int = 20) -> str:
    """JSON: the AI Player's recorded decisions in a finished game, ply from_ply to to_ply, at most `limit` (max 60)
    per page; `nextFromPly` continues. Each decision: position (FEN), move (UCI and SAN), all engine candidates with
    evaluations, ranks, selection weights and the rule that excluded them, the reason, the random numbers actually
    drawn, the defence settings applied, thinking and elapsed times, engine and API times, retries. AI plies in the
    range without a record are listed in missingPlies. Conventions in `conventions`."""
    gid, g, err = _finished_game(game_id)
    if err:
        return _json({"error": err})
    if not _ci_color(g):
        return _json({"gameId": gid, "error": "The AI Player did not play in this game."})
    limit = max(1, min(limit, 60))
    from_ply, to_ply = max(0, from_ply), max(0, to_ply)
    docs = list(DB.chessmen_ci_move.find(
        {"_id": {"$gte": f"{gid}:{from_ply:04d}", "$lte": f"{gid}:{min(to_ply, 9999):04d}"}}).sort("_id", 1).limit(limit + 1))
    more = len(docs) > limit
    docs = docs[:limit]
    last = docs[-1]["ply"] if docs else None
    cg = DB.chessmen_ci_game.find_one({"_id": gid})
    upto = last if more and last is not None else to_ply
    have = {d["ply"] for d in docs}
    missing = [p for p in _ai_plies(g, cg) if from_ply <= p <= upto and p not in have]
    return _json({
        "gameId": gid, "fromPly": from_ply, "toPly": to_ply, "count": len(docs),
        "nextFromPly": (last + 1) if more and last is not None else None,
        "decisionLogging": "available" if docs else "unavailable",
        "missingPlies": missing,
        # CM-P011: whether the game was a relief game (after the member's losing streak), and its streak and levels
        "relief": (DB.chessmen_ci_persona.find_one({"_id": gid}, {"relief": 1}) or {}).get("relief"),
        "aiResigned": _resigned(gid),  # CM-P031b
        "linkErrors": _link_errors(gid),  # CM-P030
        "memoryBook": _memory_book(gid),  # CM-P035
        "chances": _chances(gid),  # CM-P039
        "decisions": [_move_doc(d) for d in docs],
        "conventions": CI_CONVENTIONS,
    })


@tool()
def get_ci_move(game_id: str, ply: int) -> str:
    """JSON: one AI decision in a finished game, by ply (half-move number from 0; the AI's move at that ply), with
    everything recorded: candidates, weights, rolls, exclusions, defence, timing, engine, settings version. Says so
    when it was not recorded; never reconstructs it."""
    gid, g, err = _finished_game(game_id)
    if err:
        return _json({"error": err})
    color = _ci_color(g)
    if not color:
        return _json({"gameId": gid, "error": "The AI Player did not play in this game."})
    d = DB.chessmen_ci_move.find_one({"_id": f"{gid}:{max(0, ply):04d}"})
    if not d:
        ai_turn = (ply % 2 == 0) == (color == "white")
        return _json({"gameId": gid, "ply": ply, "recorded": False,
                      "reason": "not the AI's move at this ply" if not ai_turn or ply >= g.get("t", 0)
                      else "no decision record for this move (logging off, before logging started, or expired)"})
    return _json({"gameId": gid, "recorded": True, "decision": _move_doc(d), "conventions": CI_CONVENTIONS})


def _qo_summary(gid: str) -> dict:
    """TASK #027: one queen-odds game's book use and transition, from its decision records (never reconstructed)"""
    sources: dict = {}
    book: dict = {}
    transition = None
    logged = 0
    for d in DB.chessmen_ci_move.find({"_id": {"$gte": f"{gid}:", "$lt": f"{gid};"}},
                                      {"ply": 1, "plan": 1}).sort("_id", 1):
        logged += 1
        plan = d.get("plan") or {}
        src = plan.get("source") or "none-recorded"
        sources[src] = sources.get(src, 0) + 1
        st = (plan.get("strategy") or {})
        b = (st.get("book") or {}).get("status")
        if b:
            book[b] = book.get(b, 0) + 1
        t = st.get("transition")
        if transition is None and isinstance(t, dict) and t.get("reason"):
            transition = {"reason": t.get("reason"), "atAiMove": t.get("atAiMove"), "atPly": t.get("atPly"),
                          "firstFullPly": d.get("ply")}
    return {"loggedDecisions": logged, "sources": sources, "bookStatus": book,
            # "not-used" = full-strength moves, where the book is not consulted
            "playedWithoutBook": bool(set(book) - {"not-used"}) and set(book) - {"not-used"} == {"unavailable"},
            "transition": transition}


@tool()
def get_queen_odds_games(limit: int = 20, days: int = 30) -> str:
    """JSON: recent finished Queen Odds games (TASK #027, the computer starts without its queen; persona strategy
    queenOdds@1), newest first, at most `limit` (max 50) from the last `days`. Each: game id and URL, AI colour,
    time control, result, termination, plies, rematch link, how many AI decisions were recorded and missing, the
    decision sources (Book / OpeningHeuristic / Stockfish), book hits and misses (status unavailable = played without
    the opening book), and when and why it switched to full strength. Use get_game for the PGN with clocks and
    get_ci_decisions for every move. Never identities."""
    limit = max(1, min(limit, 50))
    since = _since(max(1, min(days, 365)))
    out = []
    for rec in DB.chessmen_ci_persona.find({"strategy": {"$regex": "^queenOdds@"}, "at": {"$gte": since}}).sort("at", -1).limit(limit * 3):
        gid = rec["_id"]
        g = DB.game5.find_one({"_id": gid}, {"p0": 1, "p1": 1, "c": 1, "s": 1, "w": 1, "t": 1, "ca": 1, "ua": 1})
        if not g or g.get("s", 0) < 25:
            continue  # running games are never described
        tc, speed = _clock(g)
        w = g.get("w")
        cg = DB.chessmen_ci_game.find_one({"_id": gid})
        expected = _ai_plies(g, cg)
        summary = _qo_summary(gid)
        logged = set(_logged_plies(gid))
        out.append({
            "gameId": gid, "url": f"https://{HOST}/{gid}", "createdAt": g["ca"],
            "aiColor": rec.get("aiColor"), "strategy": rec.get("strategy"), "strength": _level_names(rec.get("level", 0), rec.get("difficulty")),
            "timeControl": tc, "speed": speed, "plies": g.get("t", 0),
            "result": "aborted" if g.get("s") == 25 else ("draw" if w is None else ("white" if w else "black")),
            "humanResult": None if g.get("s") == 25 or w is None else
            ("computer won" if (w and rec.get("aiColor") == "white") or (w is False and rec.get("aiColor") == "black") else "human won"),
            "termination": _status(g), "origin": rec.get("origin"),
            "rematchOf": rec.get("from") if rec.get("origin") == "rematch" else None,
            "aiMoves": len(expected), "missingPlies": [p for p in expected if p not in logged][:100],
            **summary,
        })
        if len(out) >= limit:
            break
    return _json({"count": len(out), "games": out, "conventions": {"queenOdds": CI_CONVENTIONS["queenOdds"]}})


def _allowed_numbers() -> set[str]:
    """Accounts whose games may be listed: CM_MCP_PLAYER_NUMBERS ("n1,n2,a-b" ranges), plus the administrators."""
    out: set[str] = set()
    for part in os.environ.get("CM_MCP_PLAYER_NUMBERS", "").split(","):
        part = part.strip()
        if re.fullmatch(r"\d{10}-\d{10}", part):
            a, b = (int(x) for x in part.split("-"))
            if 0 <= b - a <= 100000:
                out.update(str(n) for n in range(a, b + 1))
        elif re.fullmatch(r"\d{10}", part):
            out.add(part)
    if PUBLIC_URL:
        out |= cm_auth.admins()
    else:
        out |= set(n.strip() for n in os.environ.get("CM_MCP_ADMINS", "").split(",") if n.strip())
    return out


def _account_access(player_number: str, tool_name: str, any_account: bool) -> tuple[str | None, str | None]:
    """CM-P024: (number, error) for the account tools. With any_account, the admin MCP (OAuth on: only administrators
    can sign in) may look up ANY account, for debugging; without the sign-in, or for allow-list tools, only the
    administrators and the configured test accounts. One account per call, never a list or a search. Every lookup is
    logged in the audit log: who (the signed-in administrator), which account, which tool, when."""
    number = player_number.strip()
    if not re.fullmatch(r"\d{10}", number):
        return None, "Give one 10-digit chess.men account number."
    allowed = (any_account and bool(PUBLIC_URL)) or number in _allowed_numbers()
    if PUBLIC_URL:
        cm_auth.audit(ev="account-lookup", who=cm_auth.current_user(), tool=tool_name, account=number, allowed=allowed,
                      basis="admin-any-account" if allowed and any_account else "allow-list")
    if not allowed:
        return None, "This account is not authorized for this tool."
    return number, None


@tool()
def get_recent_games(player_number: str, limit: int = 20, ci_only: bool = False, speed: str = "",
                     since_days: int = 30) -> str:
    """JSON: the latest finished games of one chess.men account, newest first. Admin MCP (sign-in on): any account,
    one per call, every lookup logged (CM-P024); without the sign-in only the administrators and the configured test
    accounts. Filters: ci_only (games against the AI Player), speed (bullet,
    blitz, rapid, classical), since_days (max 365). The account number is never repeated in the answer; the player
    is "you", the opponent is person / guest / AI Player · strength."""
    number, err = _account_access(player_number, "get_recent_games", any_account=True)
    if err:
        return _json({"error": err})
    limit = max(1, min(limit, 100))
    since_days = max(1, min(since_days, 365))
    q: dict = {"us": number, "s": {"$gte": 25}, "ca": {"$gte": _since(since_days)}}
    if ci_only:
        q["$or"] = [{"p0.ai": {"$gte": 100}}, {"p1.ai": {"$gte": 100}}]
    games = []
    for g in DB.game5.find(q, {"us": 1, "p0": 1, "p1": 1, "c": 1, "cd": 1, "ca": 1, "s": 1, "w": 1, "t": 1, "so": 1,
                               "ra": 1}).sort("ca", -1).limit(limit * 4 if speed else limit):
        tc, sp = _clock(g)
        if speed and sp != speed:
            continue
        users = g.get("us") or []  # [White's account or "", Black's account]
        mine = "white" if users and users[0] == number else "black"
        white, black = _sides(g)
        w = g.get("w")
        res = "aborted" if g.get("s") == 25 else ("draw" if w is None else ("win" if (w and mine == "white") or (w is False and mine == "black") else "loss"))
        color = _ci_color(g)
        games.append({
            "gameId": g["_id"], "url": f"https://{HOST}/{g['_id']}", "createdAt": g["ca"], "timeControl": tc, "speed": sp,
            "rated": bool(g.get("ra")), "you": mine, "opponent": black if mine == "white" else white, "result": res,
            "termination": _status(g), "plies": g.get("t", 0), "aiPlayer": bool(color),
            "decisionLogs": (DB.chessmen_ci_move.count_documents({"_id": {"$regex": f"^{g['_id']}:"}}) > 0) if color else None,
            "aiLevel": _level_label(_difficulty(g["_id"]), _ci_level(g)) if color else None,  # CM-P024
            "aiOrigin": ((DB.chessmen_ci_persona.find_one({"_id": g["_id"]}, {"origin": 1}) or {}).get("origin", "no-record")
                         if color else None),
        })
        if len(games) >= limit:
            break
    return _json({"count": len(games), "filters": {"ciOnly": ci_only, "speed": speed or None, "sinceDays": since_days},
                  "games": games})


@tool()
def get_ai_scores(player_number: str, since_days: int = 90, speed: str = "") -> str:
    """JSON (CM-P024): one account's results against the AI Player, by AI level (beginner, easy, casual,
    intermediate, advanced, expert, master; ladder levels L1..L7; queen-odds) and speed: games, wins, draws, losses,
    score % (win = 1, draw = 0.5), average game length in moves, and how many were relief games. Admin MCP (sign-in
    on): any account, one per call, every lookup logged; without the sign-in only the administrators and the
    configured test accounts. since_days max 365.
    Aborted games are left out. Internal only."""
    number, err = _account_access(player_number, "get_ai_scores", any_account=True)
    if err:
        return _json({"error": err})
    since_days = max(1, min(since_days, 365))
    q = {"us": number, "s": {"$gte": 30}, "ca": {"$gte": _since(since_days)},
         "$or": [{"p0.ai": {"$gte": 100}}, {"p1.ai": {"$gte": 100}}]}
    games = list(DB.game5.find(q, {"us": 1, "p0": 1, "p1": 1, "c": 1, "cd": 1, "w": 1, "t": 1, "ca": 1}).limit(5000))
    personas = {d["_id"]: d for d in DB.chessmen_ci_persona.find({"_id": {"$in": [g["_id"] for g in games]}},
                                                                {"difficulty": 1, "strategy": 1, "relief": 1})}
    table: dict = {}
    for g in games:
        _, sp = _clock(g)
        if speed and sp != speed.strip().lower():
            continue
        rec = personas.get(g["_id"]) or {}
        diff = "queen-odds" if str(rec.get("strategy", "")).startswith("queenOdds@") else rec.get("difficulty")
        lvl = _level_label(diff, _ci_level(g))
        mine_white = (g.get("us") or [""])[0] == number
        w = g.get("w")
        b = table.setdefault(lvl, {}).setdefault(sp, {"games": 0, "wins": 0, "draws": 0, "losses": 0, "plies": [],
                                                      "reliefGames": 0})
        b["games"] += 1
        b["draws" if w is None else ("wins" if bool(w) == mine_white else "losses")] += 1
        b["plies"].append(g.get("t", 0))
        if rec.get("relief"):
            b["reliefGames"] += 1
    order = {n: i for i, n in enumerate(LEVELS)}
    out = {}
    for lvl in sorted(table, key=lambda n: (order.get(n, 50), n)):
        out[lvl] = {}
        for sp in sorted(table[lvl], key=lambda x: SPEED_ORDER.index(x) if x in SPEED_ORDER else 99):
            b = table[lvl][sp]
            plies = b.pop("plies")
            b["scorePct"] = round(100 * (b["wins"] + 0.5 * b["draws"]) / b["games"], 1)
            b["averageLengthMoves"] = round(statistics.mean(plies) / 2, 1) if plies else None
            out[lvl][sp] = b
    return _json({"sinceDays": since_days, "speed": speed or None, "games": sum(
        b["games"] for v in out.values() for b in v.values()), "byLevelAndSpeed": out,
        "conventions": {"level": "the AI level lila recorded for the game (persona difficulty); games before persona "
                                 "records use the aiLevel profile (beginner .. expert); master plays aiLevel 5 but is "
                                 "its own level",
                        "result": "from the account's side", "length": "moves = plies / 2, whole game"}})


@tool()
def get_ci_configuration(version: str = "") -> str:
    """JSON: Chess Intelligence playing settings by settings version ("cfg-..."; empty = the latest recorded):
    candidate selection rules, randomization, strength profiles, adaptive defence, thinking time; plus lila's engine
    settings from the latest logged game, and the list of all recorded versions. No secrets or credentials."""
    versions = [{"version": d["_id"], "fetchedAt": d.get("fetchedAt"), "algorithmVersion": d.get("algorithmVersion")}
                for d in DB.chessmen_ci_config.find({}, {"fetchedAt": 1, "algorithmVersion": 1}).sort("fetchedAt", -1)]
    if not versions:
        return _json({"error": "No settings version recorded yet (decision logging off, or no AI move since it was on).",
                      "versions": []})
    v = version.strip() or versions[0]["version"]
    d = DB.chessmen_ci_config.find_one({"_id": v})
    if not d:
        return _json({"error": f"Unknown settings version {v}.", "versions": versions})
    latest = DB.chessmen_ci_game.find_one({"engine": {"$exists": True}}, {"engine": 1, "ci.defenseAsked": 1},
                                          sort=[("at", -1)]) or {}
    return _json({
        "version": v, "algorithmVersion": d.get("algorithmVersion"), "selector": d.get("selector"),
        "fetchedAt": d.get("fetchedAt"), "settings": d.get("settings"),
        "lilaEngine": {"fromLatestLoggedGame": latest.get("engine"), "defenseAsked": (latest.get("ci") or {}).get("defenseAsked")},
        # TASK #024 phase 2: what tbase said it can play for this server (ids, channel, active ids, limits), as lila last
        # read it; and the persona mix actually recorded in the last 30 days
        "ciCapabilities": {k: v for k, v in (DB.chessmen_ci_meta.find_one({"_id": "capabilities"}) or {}).items() if k != "_id"} or None,
        "personaRecordedLast30Days": _dist([f"{d.get('playing')}/{d.get('strategy')}/{d.get('algorithm')}"
                                            for d in DB.chessmen_ci_persona.find({"at": {"$gte": _since(30)}},
                                                                                 {"playing": 1, "strategy": 1, "algorithm": 1})]),
        "versions": versions, "conventions": CI_CONVENTIONS,
    })


def _day(s: str, default: dt.datetime) -> dt.datetime:
    try:
        return dt.datetime.strptime(s.strip(), "%Y-%m-%d").replace(tzinfo=dt.timezone.utc)
    except ValueError:
        return default


def _dist(values: list) -> dict:
    out: dict = {}
    for v in values:
        out[str(v)] = out.get(str(v), 0) + 1
    return dict(sorted(out.items(), key=lambda kv: -kv[1]))


def _pcts(values: list[float]) -> dict | None:
    if not values:
        return None
    return {"n": len(values), "min": min(values), "p25": round(_pct(values, .25)), "median": round(_pct(values, .5)),
            "p75": round(_pct(values, .75)), "p90": round(_pct(values, .9)), "max": max(values)}


def _chance_stats(ids) -> dict:
    """CM-P039: planted chances in these games, found rates by level and band"""
    by: dict = {}
    games_with = 0
    for gid in ids:
        ch = _chances(gid)
        if not ch or not ch["planted"]:
            continue
        games_with += 1
        lvl = _level_label(((DB.chessmen_ci_persona.find_one({"_id": gid}, {"difficulty": 1}) or {}).get("difficulty")))
        for c in ch["chances"]:
            for key in (f"level:{lvl}", f"band:{c.get('band')}"):
                b = by.setdefault(key, {"planted": 0, "found": 0, "solved": 0, "partial": 0, "missed": 0, "open": 0})
                b["planted"] += 1
                r = c["result"]
                if r in ("found", "found (defending)", "solved", "partial"):
                    b["found"] += 1  # the first move was found
                if r in ("solved", "partial", "missed"):
                    b[r] += 1
                elif r == "open":
                    b["open"] += 1  # the game ended before the player's reply
    for b in by.values():
        b["foundRate"] = round(b["found"] / b["planted"], 3) if b["planted"] else None
    return {"gamesWithChances": games_with, "byLevelAndBand": by,
            "note": "found = the solution's first move played at once (solved = the whole line, partial = left later)"}


@tool()
def get_ci_statistics(from_date: str = "", to_date: str = "", profile: str = "", speed: str = "") -> str:
    """JSON: AI Player statistics over logged games started between from_date and to_date (UTC, YYYY-MM-DD,
    inclusive; default the last 7 days; at most 92 days), optionally one profile (beginner, easy, casual,
    intermediate, advanced, expert, master, L1..L7, queen-odds; CM-P024: lila's recorded level) and one speed:
    games, human wins / draws / losses, by profile and speed, average length, candidate rank and selection reason
    distributions, thinking and elapsed time distributions, engine failures, retries and fallback to the public
    address, dropped or failed log writes, storage used; byRatingRange = results by the human's hidden rating at
    game start in 200-point ranges (where logged; counts only, no identity). Only logged games (see notLoggedAiGames)."""
    end = _day(to_date, dt.datetime.now(dt.timezone.utc)) + dt.timedelta(days=1)
    start = _day(from_date, end - dt.timedelta(days=8))
    start = max(start, end - dt.timedelta(days=92))
    q: dict = {"at": {"$gte": start, "$lt": end}}
    if speed:
        q["speed"] = speed.strip().lower()
    games = list(DB.chessmen_ci_game.find(q))
    # CM-P024: the profile is lila's recorded level (persona difficulty), so member-easy and master count as their own
    # profiles instead of casual / expert (their aiLevel); games without a persona record keep the logged profile
    levels = {d["_id"]: d for d in DB.chessmen_ci_persona.find({"_id": {"$in": [g["_id"] for g in games]}},
                                                               {"difficulty": 1, "strategy": 1})} if games else {}
    for g in games:
        rec = levels.get(g["_id"])
        if rec and rec.get("difficulty"):
            g["aiProfile"] = ("queen-odds" if str(rec.get("strategy", "")).startswith("queenOdds@")
                              else _level_label(rec["difficulty"]))
            g["profile"] = g["aiProfile"]
    if profile:
        games = [g for g in games if g.get("profile") == profile.strip().lower()]
    ids = {g["_id"] for g in games}
    by: dict = {}
    for g in games:
        key = f"{g.get('profile', '?')}/{g.get('speed', '?')}"
        b = by.setdefault(key, {"games": 0, "humanWins": 0, "draws": 0, "humanLosses": 0, "unfinished": 0})
        b["games"] += 1
        r = (g.get("end") or {}).get("result")
        b[{"ai-lost": "humanWins", "draw": "draws", "ai-won": "humanLosses"}.get(r, "unfinished")] += 1
    total = {k: sum(b[k] for b in by.values()) for k in ("games", "humanWins", "draws", "humanLosses", "unfinished")}
    lengths = [((g.get("end") or {}).get("plies", 0) - (g.get("startPly") or 0)) / 2 for g in games if g.get("end")]
    reasons_end = _dist([(g.get("end") or {}).get("reason") for g in games if g.get("end")])
    moves = list(DB.chessmen_ci_move.find(
        {"at": {"$gte": start, "$lt": end + dt.timedelta(hours=6)}, "g": {"$in": list(ids)}},
        {"decision.rank": 1, "decision.reason": 1, "timing.intendedMs": 1, "timing.elapsedMs": 1, "timing.category": 1,
         "attempts": 1, "g": 1, "ply": 1, "persona.sent": 1, "persona.fallbacks": 1, "persona.context.recovery": 1})) if ids else []
    personas = list(DB.chessmen_ci_persona.find({"_id": {"$in": list(ids)}},
                                                {"playing": 1, "strategy": 1, "algorithm": 1, "origin": 1,
                                                 "event": 1, "opponentRating": 1, "opponentBand": 1, "relief": 1})) if ids else []
    # CM-P003: results by the human's hidden rating at game start, in 200-point ranges (counts only, no identity)
    rating_of = {p["_id"]: p.get("opponentRating") for p in personas}
    by_rating: dict = {}
    for g in games:
        r = rating_of.get(g["_id"])
        key = f"{(r // 200) * 200}-{(r // 200) * 200 + 199}" if isinstance(r, int) else "not logged"
        b = by_rating.setdefault(key, {"games": 0, "humanWins": 0, "draws": 0, "humanLosses": 0, "unfinished": 0, "profiles": {}})
        b["games"] += 1
        res = (g.get("end") or {}).get("result")
        b[{"ai-lost": "humanWins", "draw": "draws", "ai-won": "humanLosses"}.get(res, "unfinished")] += 1
        b["profiles"][g.get("profile", "?")] = b["profiles"].get(g.get("profile", "?"), 0) + 1
    by_rating = dict(sorted(by_rating.items(), key=lambda kv: (kv[0] == "not logged", int(kv[0].split("-")[0]) if kv[0][0].isdigit() else 0)))
    # CM-P011: relief games (after a member's losing streak) versus normal member games
    relief_of = {p["_id"]: p.get("relief") for p in personas if p.get("opponentBand") is not None or p.get("relief")}
    by_relief: dict = {}
    for g in games:
        if g["_id"] not in relief_of:
            continue
        rel = relief_of[g["_id"]]
        b = by_relief.setdefault("relief" if rel else "normal",
                                 {"games": 0, "humanWins": 0, "draws": 0, "humanLosses": 0, "unfinished": 0,
                                  "lengthsMoves": [], "streak": {}, "played": {}})
        b["games"] += 1
        res = (g.get("end") or {}).get("result")
        b[{"ai-lost": "humanWins", "draw": "draws", "ai-won": "humanLosses"}.get(res, "unfinished")] += 1
        if g.get("end"):
            b["lengthsMoves"].append(((g.get("end") or {}).get("plies", 0) - (g.get("startPly") or 0)) / 2)
        if rel:
            b["streak"][str(rel.get("losses"))] = b["streak"].get(str(rel.get("losses")), 0) + 1
            b["played"][rel.get("played", "?")] = b["played"].get(rel.get("played", "?"), 0) + 1
    for b in by_relief.values():
        done = b["humanWins"] + b["draws"] + b["humanLosses"]
        b["humanWinRate"] = round(b["humanWins"] / done, 3) if done else None
        b["averageLengthMoves"] = round(statistics.mean(b["lengthsMoves"]), 1) if b["lengthsMoves"] else None
        del b["lengthsMoves"]
        if not b["streak"]:
            del b["streak"], b["played"]
    fallbacks: dict = {}
    for m in moves:
        for f in ((m.get("persona") or {}).get("fallbacks") or []):
            fallbacks[f] = fallbacks.get(f, 0) + 1
    speed_of = {g["_id"]: g.get("speed") for g in games}
    timing: dict = {}
    for m in moves:
        t = timing.setdefault(speed_of.get(m["g"], "?"), {"intended": [], "elapsed": []})
        tm = m.get("timing") or {}
        if isinstance(tm.get("intendedMs"), (int, float)):
            t["intended"].append(tm["intendedMs"])
        if isinstance(tm.get("elapsedMs"), (int, float)):
            t["elapsed"].append(tm["elapsedMs"])
    ended = {g["_id"] for g in games if g.get("end")}
    expected = sum(len(_plies_of(g.get("aiColor", "white"), g.get("startPly", g.get("firstLoggedPly", 0)) or 0,
                                 (g.get("end") or {}).get("plies", 0))) for g in games if g["_id"] in ended)
    logged_ended = sum(1 for m in moves if m["g"] in ended)
    ai_games_all = DB.game5.count_documents({"ca": {"$gte": start, "$lt": end},
                                             "$or": [{"p0.ai": {"$gte": 100}}, {"p1.ai": {"$gte": 100}}]})
    counters = DB.chessmen_ci_meta.find_one({"_id": "counters"}) or {}
    storage = {}
    for c in ("chessmen_ci_move", "chessmen_ci_game", "chessmen_ci_config"):
        try:
            s = DB.command("collStats", c)
            storage[c] = {"documents": s.get("count", 0), "dataBytes": s.get("size", 0),
                          "storageBytes": s.get("storageSize", 0), "indexBytes": s.get("totalIndexSize", 0),
                          "avgDocBytes": s.get("avgObjSize", 0)}
        except Exception as e:  # noqa: BLE001
            storage[c] = {"error": type(e).__name__}
    return _json({
        "range": {"from": start.date(), "toInclusive": (end - dt.timedelta(days=1)).date()},
        "filters": {"profile": profile or None, "speed": speed or None},
        "games": total, "byProfileAndSpeed": by,
        "byRatingRange": by_rating,  # CM-P003
        "reliefVersusNormal": by_relief,  # CM-P011
        "chances": _chance_stats(ids),  # CM-P039
        "averageLengthMoves": round(statistics.mean(lengths), 1) if lengths else None,
        "endReasons": reasons_end,
        "aiMoves": {"logged": len(moves), "expectedInEndedGames": expected, "loggedInEndedGames": logged_ended},
        "candidateRank": _dist([(m.get("decision") or {}).get("rank") for m in moves]),
        "selectionReason": _dist([(m.get("decision") or {}).get("reason") for m in moves]),
        "thinkingCategory": _dist([(m.get("timing") or {}).get("category") for m in moves]),
        "timingMsBySpeed": {k: {"intended": _pcts(v["intended"]), "elapsed": _pcts(v["elapsed"])} for k, v in timing.items()},
        "engineAndApi": {
            "technicalEndings": sum(v for k, v in reasons_end.items() if k.startswith("technical")),
            "retries": sum(((m.get("attempts") or {}).get("retries") or 0) for m in moves),
            "movesViaPublicAddress": sum(1 for m in moves if (m.get("attempts") or {}).get("endpoint") == "public"),
        },
        "notLoggedAiGames": max(0, ai_games_all - len(games)) if not (profile or speed) else None,
        "persona": {  # TASK #024 phase 2
            "gamesWithRecord": len(personas), "gamesWithoutRecord": len(games) - len(personas),
            "playing": _dist([p.get("playing") for p in personas]), "strategy": _dist([p.get("strategy") for p in personas]),
            "algorithm": _dist([p.get("algorithm") for p in personas]), "origin": _dist([p.get("origin") for p in personas]),
            "event": _dist([p.get("event") for p in personas]),  # TASK #035
            "movesWithCiBlock": sum(1 for m in moves if (m.get("persona") or {}).get("sent")),
            "movesWithoutCiBlock": sum(1 for m in moves if (m.get("persona") or {}).get("sent") is False),
            "movesBeforePhase2": sum(1 for m in moves if "persona" not in m),
            "fallbacks": dict(sorted(fallbacks.items(), key=lambda kv: -kv[1])),
            "contextRecovery": _dist([((m.get("persona") or {}).get("context") or {}).get("recovery") for m in moves if m.get("persona")]),
        },
        "logWriter": {"written": counters.get("written"), "dropped": counters.get("dropped"), "failed": counters.get("failed"),
                      "since": counters.get("since"), "updatedAt": counters.get("updatedAt"),
                      "retentionDays": counters.get("retentionDays")},
        "storage": storage,
        "conventions": {"humanResult": "humanWins = the AI lost; humanLosses = the AI won",
                        "profile": "lila's recorded level for the game (persona difficulty without member-): easy = the "
                                   "relief level (CM-P011b), master = band 6 (CM-P021); older games: the logged aiLevel "
                                   "profile (CM-P024)",
                        "length": "moves (half-moves / 2) from the AI's first ply to the end",
                        "byRatingRange": "the human's hidden rating for the game's speed at game start, 200-point "
                                         "ranges (CM-P003, dev); 'not logged' = guests or games before logging; counts "
                                         "only, internal, never shown to players",
                        "reliefVersusNormal": "member games only (guests excluded): relief = the AI played lower after "
                                              "the member's losing streak (CM-P011, dev); streak = losses since the "
                                              "last win at game start; counts only, no identity"},
    })


# ---------------------------------------------------------------------------------------------------------------
# Event analytics (TASK #033 phase 1, lila-fork/docs/reports/TASK_033_EVENT_ANALYTICS_INVESTIGATION.md): community
# events such as PULUNG. Administrative: these tools name participants by ChessmenNumber, so they answer only when
# the MCP has its sign-in (OAuth: administrators only), or on a local copy started with CM_EVENT_TOOLS_LOCAL=1.
# Read-only; the rules are in chessmen_mcp_events.py; event definitions in CM_EVENTS_DIR (events/*.json).
# ---------------------------------------------------------------------------------------------------------------

import chessmen_mcp_events as cm_events  # noqa: E402
import chessmen_mcp_ratings as cm_ratings  # noqa: E402

# CM-P013: get_internal_rating (authorized accounts only) and get_ai_ratings (AI levels only), chessmen_mcp_ratings.py
cm_ratings.register(globals())


def _event_guard() -> str | None:
    if PUBLIC_URL or os.environ.get("CM_EVENT_TOOLS_LOCAL") == "1":
        return None
    return _json({"error": "Event tools need the MCP sign-in (administrators only); this copy has none."})


def _event_def(start_utc: str, end_utc: str, event_id: str):
    d, err = cm_events.definition(start_utc, end_utc, event_id.strip().lower())
    return d, (_json({"error": err}) if err else None)


def _page(items: list, cursor: int, limit: int, cap: int) -> dict:
    cursor = max(0, cursor)
    limit = max(1, min(limit, cap))
    page = items[cursor:cursor + limit]
    nxt = cursor + len(page)
    return {"total": len(items), "cursor": cursor, "returned": len(page),
            "nextCursor": nxt if nxt < len(items) else None, "items": page}


@tool()
def event_list() -> str:
    """JSON: the saved event definitions (id, name, window). Administrative (event tools)."""
    return _event_guard() or _json({"events": cm_events.list_events(), "folder": os.path.basename(cm_events.EVENTS_DIR)})


@tool()
def event_overview(start_utc: str = "", end_utc: str = "", event_id: str = "") -> str:
    """JSON: event summary for a saved event (event_id) or an ad hoc UTC window (start inclusive, end exclusive, ISO
    8601): games started / completed / aborted / abandoned / not started / unfinished / active now, by game type,
    human vs human, guest games; registered and eligible participants; tickets by game type and speed; exclusions;
    by time control; canDrawNow (window over and no registered game still being played). Games, accounts and tickets
    are separate units. Administrative."""
    guard = _event_guard()
    if guard:
        return guard
    d, err = _event_def(start_utc, end_utc, event_id)
    return err or _json(cm_events.overview(DB, d))


@tool()
def event_participants(start_utc: str = "", end_utc: str = "", event_id: str = "", cursor: int = 0,
                       limit: int = 200) -> str:
    """JSON: one record per registered participant (ChessmenNumber, the number in the ChessmenNumber SQL table):
    first and last game, games started / completed / abandoned, eligible games, games vs human and vs AI Player,
    wins / draws / losses, tickets, eligibility and exclusion reason. Sorted by number; paged (cursor, limit <= 500,
    nextCursor null = complete). Administrative: never shown to players."""
    guard = _event_guard()
    if guard:
        return guard
    d, err = _event_def(start_utc, end_utc, event_id)
    if err:
        return err
    return _json({"definition": cm_events.public_definition(d), **_page(cm_events.participants(DB, d), cursor, limit, 500)})


@tool()
def event_entries(start_utc: str = "", end_utc: str = "", event_id: str = "", cursor: int = 0, limit: int = 500,
                  format: str = "json") -> str:
    """The game-level ticket dataset: one row per (game, registered participant); eligible = yes is one ticket.
    Columns: game_id, original_game_id, created_utc, finished_utc, chessmen_number, color, opponent (ai / member /
    guest), game_type, source, time_control, speed, moves, termination, result, eligible, exclusion_reason. Sorted by
    creation time, game id, colour: deterministic. format=json: paged (cursor, limit <= 1000, nextCursor null =
    complete). format=csv: the whole file at once (up to 20000 rows) with its SHA-256 and row counts, for an
    independent drawing. No winners are selected here. Administrative."""
    guard = _event_guard()
    if guard:
        return guard
    d, err = _event_def(start_utc, end_utc, event_id)
    if err:
        return err
    data = cm_events.collect(DB, d)
    rows = data["rows"]
    pending = sum(1 for g in data["games"] if g["blocks_drawing"])
    if format.strip().lower() == "csv":
        if len(rows) > 20000:
            return _json({"error": f"{len(rows)} rows: use format=json with paging."})
        text = cm_events.csv_text(rows)
        import hashlib
        return _json({"definition": cm_events.public_definition(d), "format": "csv", "rows": len(rows),
                      "eligibleRows": sum(1 for r in rows if r["eligible"] == "yes"),
                      "gamesStillBeingPlayed": pending,
                      "final": pending == 0 and dt.datetime.now(dt.timezone.utc) >= d["_end"],
                      "sha256": hashlib.sha256(text.encode("utf-8")).hexdigest(), "csv": text})
    return _json({"definition": cm_events.public_definition(d), "gamesStillBeingPlayed": pending,
                  "final": pending == 0 and dt.datetime.now(dt.timezone.utc) >= d["_end"],
                  **_page(rows, cursor, limit, 1000)})


@tool()
def event_pending_games(start_utc: str = "", end_utc: str = "", event_id: str = "") -> str:
    """JSON: games created in the window that have not ended: game id, start, last move, status, minutes since the
    last move, game type, registered players, still potentially eligible, blocks_drawing (a registered player's game
    really being played: the drawing waits for it). A game where the person never moved (fewer than 2 half-moves, no
    move for notStartedMinutes) is not_started: no ticket, does not block. Administrative."""
    guard = _event_guard()
    if guard:
        return guard
    d, err = _event_def(start_utc, end_utc, event_id)
    if err:
        return err
    now = dt.datetime.now(dt.timezone.utc)
    games = [g for g in cm_events.collect(DB, d)["games"] if g["open"]]
    items = [{"game_id": g["game_id"], "created_utc": g["created_utc"], "last_move_utc": g["last_move_utc"],
              "status": g["termination"], "game_type": g["game_type"], "time_control": g["time_control"],
              "registered_players": g["members"],
              "minutes_since_last_move": round((now - dt.datetime.fromisoformat(g["last_move_utc"].replace("Z", "+00:00"))).total_seconds() / 60),
              "potentially_eligible": g["members"] > 0 and not g["not_started"],
              "blocks_drawing": g["blocks_drawing"]} for g in games]
    return _json({"definition": cm_events.public_definition(d), "pending": len(items),
                  "blockingDrawing": sum(1 for i in items if i["blocks_drawing"]),
                  "windowOver": now >= d["_end"], "games": items})


if __name__ == "__main__":
    import logging

    # no client IP addresses in the logs (the audit log instead); a filter survives uvicorn's own log setup
    logging.getLogger("uvicorn.access").addFilter(lambda record: False)
    if PUBLIC_URL:
        cm_auth.prune_audit()
    mcp.run(
        "streamable-http",
        host="127.0.0.1",
        port=PORT,
        streamable_http_path="/mcp",
        stateless_http=True,
        # requests arrive through nginx with the public host name; OAuth (CM_PUBLIC_URL) is the protection
        transport_security=TransportSecuritySettings(enable_dns_rebinding_protection=False),
    )
