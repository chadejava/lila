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
  CM_CI_STATUS  Chess Intelligence status address (current version, for ai_game_analysis)
  CM_STOCKFISH  the AI Player's Stockfish binary (its file name is shown, nothing else)
  CM_PORT       9670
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


def tool():
    """@mcp.tool(), with an audit line per call when OAuth is on."""

    def deco(fn):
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
_PGN_HEADERS = ("Event", "Site", "Date", "Result", "UTCDate", "UTCTime", "Variant", "TimeControl", "ECO", "Opening",
                "Termination")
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
