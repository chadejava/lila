"""chess.men statistics MCP, CM-P013: rating tools (dev and prod).

  get_internal_rating(player_number)  one authorized account's hidden ratings per speed, its last 10 rating changes per
                                      speed, and the AI level it would get now (band or ladder level, relief).
                                      ONLY for the accounts get_recent_games allows (administrators, test accounts).
  get_ai_ratings(speed)               the AI levels' hidden ratings (no member data); empty while internal-rating is off.

Every answer names its source: lila's own per-speed Glicko-2 (rated games only), or the internal rating
(chessmen.internal-rating on: every counted game updates the same per-speed Glicko-2, CM-P004).

lila's settings (bands, ladder, relief, event prefix, internal-rating) are read from its config file (CM_LILA_CONF;
default: the deploy file of this environment). Only those keys are kept; nothing else of the file is read or shown.
Read-only, like the rest of the MCP. Loaded by chessmen_mcp.py: register(globals()).
"""
from __future__ import annotations
import datetime as dt
import os
import re

SPEEDS = ["bullet", "blitz", "rapid", "classical"]
PROFILE_KEYS = ["beginner", "casual", "intermediate", "advanced", "expert"]
DEFAULT_BANDS = [900, 1300, 1700, 2100]                     # lila chessmenAi.Settings.bands
DEFAULT_TARGETS = [300, 600, 900, 1200, 1500, 1800, 2100]   # lila chessmenAi.Ladder.defaultTargets
DEFAULT_RATING = 1500                                        # lila's Glicko-2 start, for a speed never played
KEEP = re.compile(r"^chessmen\.(internal-rating\.|ai-fallback\.(bands|ladder\.|relief\.|event\.|enabled$))")


# ---------------------------------------------------------------------------------------------------------------
# a small HOCON reader: blocks, a = b, inline { a = 1, b = 2 }, arrays of numbers, strings; later values win
# ---------------------------------------------------------------------------------------------------------------

_TOKEN = re.compile(r'"(?:[^"\\]|\\.)*"|\[[^\]]*\]|[{}=:,\n]|[^\s{}=:,\[\]"]+')


def _strip_comments(text: str) -> str:
    out = []
    for line in text.splitlines():
        cut, quoted = len(line), False
        for i, ch in enumerate(line):
            if ch == '"':
                quoted = not quoted
            elif not quoted and (ch == "#" or line.startswith("//", i)):
                cut = i
                break
        out.append(line[:cut])
    return "\n".join(out)


def _value(tok: str):
    if tok.startswith('"'):
        return tok[1:-1]
    if tok.startswith("["):
        return [float(x) for x in re.findall(r"-?\d+(?:\.\d+)?", tok)]
    if tok in ("true", "false"):
        return tok == "true"
    try:
        return float(tok)
    except ValueError:
        return tok


def parse_conf(text: str) -> dict:
    toks = [t for t in _TOKEN.findall(_strip_comments(text))]
    flat: dict = {}
    stack: list[str] = []
    key: list[str] = []
    i = 0
    while i < len(toks):
        t = toks[i]
        if t in ("\n", ","):
            i += 1
            continue
        if t == "}":
            if stack:
                stack.pop()
            i += 1
            continue
        if t in ("=", ":", "{"):
            i += 1
            continue
        # a key: followed by "{" (a block) or "=" / ":" and a value (or "{")
        name = t.strip('"')
        j = i + 1
        while j < len(toks) and toks[j] == "\n":
            j += 1
        if j < len(toks) and toks[j] in ("=", ":"):
            j += 1
        if j < len(toks) and toks[j] == "{":
            stack.append(name)
            i = j + 1
            continue
        if j < len(toks):
            flat[".".join(stack + [name])] = _value(toks[j])
            i = j + 1
            continue
        i += 1
    return {k: v for k, v in flat.items() if KEEP.match(k)}


def lila_settings(path: str) -> dict:
    s: dict = {"file": os.path.basename(path), "read": False}
    try:
        with open(path, encoding="utf-8") as f:
            flat = parse_conf(f.read())
        s["read"] = True
    except OSError as e:
        s["error"] = type(e).__name__
        flat = {}
    g = lambda k, d: flat.get(k, d)  # noqa: E731
    s["internalRating"] = bool(g("chessmen.internal-rating.enabled", False))
    s["bands"] = [int(x) for x in g("chessmen.ai-fallback.bands", DEFAULT_BANDS)]
    s["ladder"] = {"enabled": bool(g("chessmen.ai-fallback.ladder.enabled", False)),
                   "offset": int(g("chessmen.ai-fallback.ladder.offset", 150)),
                   "targets": [int(x) for x in g("chessmen.ai-fallback.ladder.targets", DEFAULT_TARGETS)],
                   "settledDeviation": float(g("chessmen.ai-fallback.ladder.settled-deviation", 100))}
    s["relief"] = {"enabled": bool(g("chessmen.ai-fallback.relief.enabled", False)),
                   "losses": int(g("chessmen.ai-fallback.relief.losses", 2)),
                   "windowHours": int(g("chessmen.ai-fallback.relief.window-hours", 24)),
                   "steps": int(g("chessmen.ai-fallback.relief.steps", 1)),
                   "minPlies": int(g("chessmen.ai-fallback.relief.min-plies", 4))}
    ev = {k.split(".")[-1]: v for k, v in flat.items() if k.startswith("chessmen.ai-fallback.event.")}
    s["event"] = {"prefix": ev.get("prefix", ""), "from": ev.get("from"), "to": ev.get("to")} if ev.get("prefix") else None
    return s


def _event_active(ev: dict | None, now: dt.datetime) -> bool:
    if not ev:
        return False
    try:
        a = dt.datetime.fromisoformat(str(ev["from"]).replace("Z", "+00:00"))
        b = dt.datetime.fromisoformat(str(ev["to"]).replace("Z", "+00:00"))
        return a <= now < b
    except (KeyError, ValueError, TypeError):
        return False


# ---------------------------------------------------------------------------------------------------------------
# lila's choice of the AI level (chessmenAi: profileForRating, ladderPick, reliefLosses, reliefBand), ported
# ---------------------------------------------------------------------------------------------------------------

def band_for(rating: int, bands: list[int]) -> int:
    return 1 + sum(1 for b in bands if rating >= b)


def ladder_pick(rating: int, lad: dict, measured: dict) -> dict:
    goal = rating - lad["offset"]
    levels = []
    for i, target in enumerate(lad["targets"]):
        n = i + 1
        m = measured.get(f"member-L{n}")
        if m and m[1] < lad["settledDeviation"]:
            levels.append((n, round(m[0]), "measured"))
        else:
            levels.append((n, target, "target"))
    n, lr, src = min(levels, key=lambda x: (abs(x[1] - goal), x[0]))  # a tie: the lower level
    return {"level": n, "key": f"member-L{n}", "goal": goal, "levelRating": lr, "levelRatingSource": src}


def relief_losses(newest_first: list[int], losses: int) -> int | None:
    since_win = []
    for o in newest_first:
        if o == 1:
            break
        since_win.append(o)
    run, triggered = 0, False
    for o in reversed(since_win):
        if triggered:
            break
        if o == -1:
            run += 1
            triggered = run >= losses
        else:
            run = 0
    return sum(1 for o in since_win if o == -1) if triggered else None


def relief_band(band: int) -> str:
    return {1: "member-beginner", 2: "member-easy"}.get(band, f"member-{PROFILE_KEYS[max(0, band - 2)]}")


def register(ns: dict) -> None:
    DB, tool, _json, _clock, _sides = ns["DB"], ns["tool"], ns["_json"], ns["_clock"], ns["_sides"]
    _allowed_numbers, ENV, HOME = ns["_allowed_numbers"], ns["ENV"], ns["HOME"]
    conf_path = os.environ.get("CM_LILA_CONF", "/srv/chessmen/config/lila-prod.conf" if ENV == "prod"
                               else f"{HOME}/lila-fork/deploy/lila-dev.conf")

    def source(s: dict) -> dict:
        if s["internalRating"]:
            return {"name": "internal rating",
                    "explanation": "chessmen.internal-rating is on (CM-P004): every counted game (AI games, Quick Pairing, "
                                   "friend games, rematches, substitutions) updates the hidden per-speed Glicko-2 rating, "
                                   "rated or casual. Ratings stay hidden from players."}
        return {"name": "lila per-speed Glicko-2",
                "explanation": "chessmen.internal-rating is off: lila's own per-speed Glicko-2 rating, which only rated games "
                               "change. AI Player games and friend games are casual on chess.men, so they do not change it."}

    def measured_levels() -> dict:
        return {d["key"]: (d.get("r", 0), d.get("d", 999))
                for d in DB.chessmen_ai_rating.find({"key": {"$regex": "^member-L"}}, {"key": 1, "r": 1, "d": 1})}

    @tool()
    def get_internal_rating(player_number: str) -> str:
        """JSON (CM-P013): one chess.men account's hidden playing strength. ONLY for authorized accounts (the same
        allow-list as get_recent_games: the administrators and the configured test accounts); any other account is
        refused, and ratings of other members are never listed. Per speed (bullet, blitz, rapid, classical): the
        hidden rating, its deviation, the number of games that changed it, and the last 10 rating changes (game id, opponent
        type, change). Also the AI Player level this account would get now in Quick Pairing (strength band or ladder
        level, and the losing-streak relief state). The answer names its source: lila's own per-speed Glicko-2 or the
        internal rating. Internal only: these numbers are never shown to players."""
        number = player_number.strip()
        if not re.fullmatch(r"\d{10}", number) or number not in _allowed_numbers():
            return _json({"error": "This account is not authorized for this tool."})
        s = lila_settings(conf_path)
        now = dt.datetime.now(dt.timezone.utc)
        perf = DB.user_perf.find_one({"_id": number}) or {}
        measured = measured_levels() if s["ladder"]["enabled"] else {}

        # finished games, newest first, with the player's colour, for the changes and the relief state
        recent = list(DB.game5.find({"us": number, "s": {"$gte": 30}},
                                    {"us": 1, "p0": 1, "p1": 1, "c": 1, "cd": 1, "ca": 1, "s": 1, "w": 1, "t": 1, "ra": 1})
                      .sort("ca", -1).limit(400))
        records = {d["_id"]: d for d in DB.chessmen_internal_rating.find(
            {"_id": {"$in": [g["_id"] for g in recent]}}, {"counted": 1, "white": 1, "black": 1, "relief": 1})}

        changes: dict = {sp: [] for sp in SPEEDS}
        for g in recent:
            _, sp = _clock(g)
            if sp not in changes or len(changes[sp]) >= 10:
                continue
            mine = "white" if (g.get("us") or [""])[0] == number else "black"
            me = g.get("p0" if mine == "white" else "p1") or {}
            white, black = _sides(g)
            row = {"gameId": g["_id"], "at": g.get("ca"), "opponent": black if mine == "white" else white,
                   "rated": bool(g.get("ra"))}
            rec = records.get(g["_id"])
            if rec and rec.get("counted") and isinstance(rec.get(mine), dict) and rec[mine].get("kind") == "member":
                side = rec[mine]
                row.update({"change": side["after"] - side["before"], "ratingAfter": side["after"], "by": "internal rating"})
                if rec.get("relief"):
                    row["relief"] = True
            elif isinstance(me.get("d"), (int, float)):
                row.update({"change": int(me["d"]), "ratingAfter": int(me.get("e", 0)) + int(me["d"]), "by": "lila (rated)"})
            else:
                continue
            changes[sp].append(row)

        # relief: the counted results of the window, newest first (lila chessmenAi.reliefOutcome)
        rl = s["relief"]
        since = now - dt.timedelta(hours=rl["windowHours"])
        outcomes = []
        for g in recent:
            ca = g.get("ca")
            if ca is None or (ca.replace(tzinfo=dt.timezone.utc) if ca.tzinfo is None else ca) < since:
                break
            if len(outcomes) >= 30:
                break
            if g.get("s") in (37, 38) or g.get("t", 0) < rl["minPlies"]:
                continue
            mine_white = (g.get("us") or [""])[0] == number
            w = g.get("w")
            outcomes.append(0 if w is None else (1 if bool(w) == mine_white else -1))
        relief_count = relief_losses(outcomes, rl["losses"]) if rl["enabled"] else None

        event = s["event"] if _event_active(s["event"], now) else None
        speeds = {}
        for sp in SPEEDS:
            p = perf.get(sp) or {}
            gl = p.get("gl") or {}
            has = bool(gl)
            rating = round(gl.get("r", DEFAULT_RATING)) if has else DEFAULT_RATING
            band = band_for(rating, s["bands"])
            normal = {"band": band, "profile": PROFILE_KEYS[band - 1],
                      "key": (event["prefix"] if event else "") + PROFILE_KEYS[band - 1]}
            if s["ladder"]["enabled"]:
                normal = {**ladder_pick(rating, s["ladder"], measured), "band": band}
            if not rl["enabled"]:
                relief = {"enabled": False}
            elif relief_count is None:
                relief = {"enabled": True, "active": False}
            else:
                played = (f"member-L{max(1, normal['level'] - rl['steps'])}" if s["ladder"]["enabled"]
                          else relief_band(band))
                relief = {"enabled": True, "active": True, "lossesSinceLastWin": relief_count, "plays": played}
            speeds[sp] = {
                "rating": rating, "deviation": round(gl.get("d", 0)) if has else None, "games": p.get("nb", 0),
                "provisional": (not has) or gl.get("d", 500) > 110,
                "note": None if has else f"never played at this speed: lila starts from {DEFAULT_RATING}",
                "lastChanges": changes[sp],
                "aiLevelNow": {"normal": normal, "relief": relief,
                               "playsNow": relief.get("plays") if relief.get("active") else normal["key"]},
            }
        return _json({
            "source": source(s),
            "speeds": speeds,
            "lilaSettings": {k: s[k] for k in ("file", "read", "bands", "ladder", "relief")} |
                            {"eventPrefixActive": event["prefix"] if event else None},
            "conventions": {
                "aiLevelNow": "the AI Player level of a new Quick Pairing game (or an AI substitution) for this account now; "
                              "not used for guests, Queen Odds, the /ai page or games from a position",
                "band": "1-5 = beginner .. expert from the rating and lilaSettings.bands",
                "ladder": "member-L1..L7: the level whose rating is closest to rating - offset (only when the ladder is on)",
                "relief": f"after {rl['losses']} losses in a row in {rl['windowHours']} h, the next AI game plays one level "
                          "lower until the account wins (CM-P011)",
                "lastChanges": "the account's own games only, newest first; change = rating points",
            },
        })

    @tool()
    def get_ai_ratings(speed: str = "") -> str:
        """JSON (CM-P004 / CM-P013): the hidden Glicko-2 rating of each AI Player difficulty level per speed
        (chessmen_ai_rating): rating, deviation, games counted, seed and last update; plus counts of counted and
        not-counted games by reason. AI levels only, no member data. Empty while chessmen.internal-rating is off.
        Internal only, never shown to players."""
        s = lila_settings(conf_path)
        q = {"speed": {"$in": [speed, "all"]}} if speed else {}
        rows = [{"profile": d.get("key"), "speed": d.get("speed"), "rating": round(d.get("r", 0)),
                 "deviation": round(d.get("d", 0)), "games": d.get("nb", 0), "seed": d.get("seed"), "updatedAt": d.get("at"),
                 # CM-P006: ladder levels (member-L1..L7, shared across speeds): the target is the seed; settled = the
                 # level is now chosen by its measured rating (deviation below the ladder's settled deviation)
                 **({"target": d.get("seed"), "settled": d.get("d", 999) < s["ladder"]["settledDeviation"],
                     "settledAt": d.get("settledAt")} if str(d.get("key", "")).startswith("member-L") else {})}
                for d in DB.chessmen_ai_rating.find(q).sort([("key", 1), ("speed", 1)])]
        reasons: dict = {}
        for d in DB.chessmen_internal_rating.aggregate([{"$group": {"_id": {"c": "$counted", "r": "$reason"}, "n": {"$sum": 1}}}]):
            k = "counted" if d["_id"].get("c") else f"not counted: {d['_id'].get('r')}"
            reasons[k] = reasons.get(k, 0) + d["n"]
        out = {"source": source(s), "aiRatings": rows, "games": reasons,
               "conventions": {"seed": "starting rating: CI-REVIEW estimates, ladder levels their target",
                               "speed": "'all' = one rating shared across speeds (ladder levels, CM-P006)",
                               "profilesWithoutGames": "not listed until their first counted game"}}
        if not s["internalRating"]:
            out["note"] = "chessmen.internal-rating is off here, so AI levels have no ratings (empty)."
        return _json(out)

    # like the other tools, reachable as names of the main module
    ns["get_internal_rating"] = get_internal_rating
    ns["get_ai_ratings"] = get_ai_ratings
