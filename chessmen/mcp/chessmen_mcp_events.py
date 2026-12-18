"""chess.men event analytics (TASK #033 phase 1): read-only, game-level event data for community events such as
PULUNG. Used by chessmen_mcp.py (tools event_list, event_overview, event_participants, event_entries,
event_pending_games). Report: lila-fork/docs/reports/TASK_033_EVENT_ANALYTICS_INVESTIGATION.md.

Data: lila's game records (game5) and the AI decision log (chessmen_ci_game, chessmen_ci_persona) only; nothing is
copied or written. A registered participant is identified by the ChessmenNumber, which is lila's user id (lila creates
a chess.men account as UserName(number)). No names, e-mails, IP addresses, aliases or ratings.

An event is a JSON definition in the events folder (CM_EVENTS_DIR, default: events/ next to this file), or an
ad hoc window (start_utc, end_utc) with the default rules. Rules (all optional, defaults = the PULUNG rules):
  gameTypes            game types that earn a ticket (default: all of TYPES except "ai_other")
  terminations         lila statuses that count as completed (default: mate, resign, stalemate, draw, out of time,
                       insufficient material, variant end)
  minPlies             at least this many half-moves (default 0)
  notStartedMinutes    a game with fewer than 2 half-moves and no move for this long is "not started" (default 5)
  excludeAccounts      organiser accounts (ChessmenNumbers): rows kept, eligible = no
Eligibility is by game creation time (start inclusive, end exclusive); a substitution continuation takes its original
game's creation time; one ticket per completed eligible game per registered participant (guests and AI Players get no
row); aborted, not started and abandoned games do not count; /ai page games are not stored by lila and cannot count.
"""

from __future__ import annotations

import datetime as dt
import hashlib
import json
import os
import re

TYPES = ["ai_fallback", "ai_fallback_rematch", "ai_substitution", "queen_odds", "human_quick_pairing", "friend",
         "human_lobby", "human_other", "ai_other"]
STATUS = {10: "created", 20: "started", 25: "aborted", 30: "mate", 31: "resign", 32: "stalemate", 33: "abandoned",
          34: "draw", 35: "outoftime", 36: "cheat", 37: "nostart", 38: "unknown", 39: "insufficient", 60: "variantend"}
COMPLETED_DEFAULT = ["mate", "resign", "stalemate", "draw", "outoftime", "insufficient", "variantend"]
SOURCE = {1: "lobby", 2: "friend", 3: "ai", 4: "api", 5: "arena", 6: "position", 7: "import", 10: "simul",
          12: "quick_pairing", 13: "swiss"}
NUMBER = re.compile(r"^\d{10}$")
MAX_WINDOW_DAYS = 31
EVENTS_DIR = os.environ.get("CM_EVENTS_DIR", os.path.join(os.path.dirname(os.path.abspath(__file__)), "events"))
DEFAULT_RULES = {"gameTypes": [t for t in TYPES if t != "ai_other"], "terminations": COMPLETED_DEFAULT,
                 "minPlies": 0, "notStartedMinutes": 5, "excludeAccounts": []}


def _utc(s: str) -> dt.datetime | None:
    s = (s or "").strip()
    if not s:
        return None
    try:
        d = dt.datetime.fromisoformat(s.replace("Z", "+00:00"))
    except ValueError:
        return None
    return d if d.tzinfo else d.replace(tzinfo=dt.timezone.utc)


def _iso(d: dt.datetime | None) -> str:
    if not d:
        return ""
    if d.tzinfo is None:
        d = d.replace(tzinfo=dt.timezone.utc)
    return d.astimezone(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def list_events() -> list[dict]:
    out = []
    if os.path.isdir(EVENTS_DIR):
        for f in sorted(os.listdir(EVENTS_DIR)):
            if f.endswith(".json"):
                try:
                    d = json.load(open(os.path.join(EVENTS_DIR, f), encoding="utf-8"))
                    out.append({"id": d.get("id"), "name": d.get("name"), "start": d.get("start"), "end": d.get("end")})
                except (OSError, ValueError):
                    out.append({"file": f, "error": "unreadable"})
    return out


def definition(start_utc: str = "", end_utc: str = "", event_id: str = "") -> tuple[dict | None, str | None]:
    """(definition, error). An event id reads its JSON file; otherwise an ad hoc window with the default rules."""
    if event_id:
        if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,63}", event_id):
            return None, "event_id: lower-case letters, digits and dashes."
        path = os.path.join(EVENTS_DIR, f"{event_id}.json")
        if not os.path.isfile(path):
            return None, f"No event '{event_id}'. Known: {[e.get('id') for e in list_events()]}"
        d = json.load(open(path, encoding="utf-8"))
        start, end = _utc(d.get("start", "")), _utc(d.get("end", ""))
        rules = {**DEFAULT_RULES, **(d.get("rules") or {})}
        name = d.get("name", event_id)
    else:
        start, end = _utc(start_utc), _utc(end_utc)
        rules, name = dict(DEFAULT_RULES), "ad hoc window"
    if not start or not end or end <= start:
        return None, "Give start_utc and end_utc (ISO 8601, UTC, end after start), or an event_id."
    if end - start > dt.timedelta(days=MAX_WINDOW_DAYS):
        return None, f"The window may be at most {MAX_WINDOW_DAYS} days."
    unknown = [t for t in rules["gameTypes"] if t not in TYPES]
    if unknown:
        return None, f"Unknown game types in the rules: {unknown}"
    bad = [n for n in rules["excludeAccounts"] if not NUMBER.match(str(n))]
    if bad:
        return None, "excludeAccounts must be 10-digit ChessmenNumbers."
    out = {"id": event_id or None, "name": name, "start": _iso(start), "endExclusive": _iso(end), "rules": rules}
    canon = json.dumps(out, sort_keys=True, separators=(",", ":"))
    out["definitionSha256"] = hashlib.sha256(canon.encode()).hexdigest()
    out["_start"], out["_end"] = start, end
    return out, None


def _tc(g: dict) -> tuple[str, str]:
    c = g.get("c")
    if not c:
        return ("correspondence" if g.get("cd") else "untimed", "correspondence" if g.get("cd") else "untimed")
    b = bytes(c)
    limit = b[0] * 60 if b[0] <= 180 else (b[0] - 180) * 15
    inc = b[1]
    total = limit + 40 * inc
    speed = ("ultrabullet" if total < 30 else "bullet" if total < 180 else "blitz" if total < 480
             else "rapid" if total < 1500 else "classical")
    return (f"{limit // 60}+{inc}" if limit % 60 == 0 else f"{limit / 60:g}+{inc}", speed)


def _ai(p: dict | None) -> bool:
    return bool((p or {}).get("ai"))


def collect(db, d: dict) -> dict:
    """All games of the window, classified; rows = one per (game, registered participant), sorted."""
    start, end, rules = d["_start"], d["_end"], d["rules"]
    now = dt.datetime.now(dt.timezone.utc)
    fields = {"p0": 1, "p1": 1, "s": 1, "so": 1, "us": 1, "t": 1, "c": 1, "cd": 1, "ca": 1, "ua": 1, "w": 1}
    games = list(db.game5.find({"ca": {"$gte": start, "$lt": end}}, fields))
    ids = [g["_id"] for g in games]
    # substitution continuations whose original game is in the window (they may be created after the window)
    cont = list(db.chessmen_ci_game.find({"origin": "substitution", "originalGame": {"$in": ids}}, {"originalGame": 1}))
    extra = [c["_id"] for c in cont if c["_id"] not in set(ids)]
    if extra:
        games += list(db.game5.find({"_id": {"$in": extra}}, fields))
    all_ids = [g["_id"] for g in games]
    ci = {c["_id"]: c for c in db.chessmen_ci_game.find({"_id": {"$in": all_ids}}, {"origin": 1, "originalGame": 1})}
    persona = {p["_id"]: p for p in db.chessmen_ci_persona.find({"_id": {"$in": all_ids}}, {"strategy": 1, "origin": 1, "from": 1})}
    created = {g["_id"]: g["ca"] for g in games}
    excluded = set(str(n) for n in rules["excludeAccounts"])
    completed = set(rules["terminations"])
    eligible_types = set(rules["gameTypes"])

    out_games, rows = [], []
    for g in games:
        ca = g["ca"].replace(tzinfo=dt.timezone.utc) if g["ca"].tzinfo is None else g["ca"]
        ua = g.get("ua") or g["ca"]
        ua = ua.replace(tzinfo=dt.timezone.utc) if ua.tzinfo is None else ua
        ai = _ai(g.get("p0")) or _ai(g.get("p1"))
        c, p = ci.get(g["_id"]) or {}, persona.get(g["_id"]) or {}
        origin = c.get("origin") or p.get("origin") or ("new-game" if ai else "")
        original = (c.get("originalGame") or p.get("from") or "") if origin == "substitution" else ""
        so = g.get("so")
        if ai:
            if (p.get("strategy") or "").startswith("queenOdds"):
                kind = "queen_odds"
            elif origin == "substitution":
                kind = "ai_substitution"
            elif so in (12, 1):
                kind = "ai_fallback_rematch" if origin == "rematch" else "ai_fallback"
            else:
                kind = "ai_other"
        else:
            kind = {2: "friend", 12: "human_quick_pairing", 1: "human_lobby"}.get(so, "human_other")
        window_time = created.get(original) if original and original in created else g["ca"]
        window_time = window_time.replace(tzinfo=dt.timezone.utc) if window_time.tzinfo is None else window_time
        status = STATUS.get(g.get("s", 0), f"status{g.get('s')}")
        plies = g.get("t", 0) or 0
        open_ = g.get("s", 0) < 25
        not_started = open_ and plies < 2 and (now - ua) > dt.timedelta(minutes=rules["notStartedMinutes"])
        tc, speed = _tc(g)
        us = g.get("us") or []
        members = [u for u in us if u]
        guest_sides = sum(1 for i, pl in enumerate((g.get("p0"), g.get("p1"))) if not _ai(pl) and not (us[i] if i < len(us) else ""))
        info = {"game_id": g["_id"], "original_game_id": original, "created_utc": _iso(ca), "window_time_utc": _iso(window_time),
                "last_move_utc": _iso(ua), "finished_utc": "" if open_ else _iso(ua), "game_type": kind,
                "source": SOURCE.get(so, f"src{so}"), "time_control": tc, "speed": speed, "plies": plies,
                "moves": (plies + 1) // 2, "termination": "not_started" if not_started else status, "open": open_,
                "not_started": not_started, "members": len(members), "guests": guest_sides, "ai": ai}
        blocks = open_ and not not_started and bool(members)
        info["blocks_drawing"] = blocks
        out_games.append(info)
        for i, color in ((0, "white"), (1, "black")):
            pl = g.get("p0") if i == 0 else g.get("p1")
            uid = us[i] if i < len(us) else ""
            if _ai(pl) or not uid:
                continue
            opp_pl = g.get("p1") if i == 0 else g.get("p0")
            opp_uid = us[1 - i] if 1 - i < len(us) else ""
            opponent = "ai" if _ai(opp_pl) else ("member" if opp_uid else "guest")
            w = g.get("w")
            result = "" if open_ or g.get("s") in (25, 37) else ("draw" if w is None else ("win" if (w is True) == (color == "white") else "loss"))
            if window_time < start or window_time >= end:
                reason = "outside_window"
            elif uid in excluded:
                reason = "organiser_account"
            elif not_started:
                reason = "not_started"
            elif open_:
                reason = "not_finished"
            elif g.get("s") in (25, 37):
                reason = "aborted"
            elif g.get("s") == 33:
                reason = "abandoned"
            elif status not in completed:
                reason = f"termination_{status}"
            elif kind not in eligible_types:
                reason = f"game_type_{kind}"
            elif plies < rules["minPlies"]:
                reason = "too_short"
            else:
                reason = ""
            rows.append({"game_id": g["_id"], "original_game_id": original, "created_utc": _iso(ca),
                         "finished_utc": info["finished_utc"], "chessmen_number": uid, "color": color,
                         "opponent": opponent, "game_type": kind, "source": info["source"], "time_control": tc,
                         "speed": speed, "moves": info["moves"], "termination": info["termination"], "result": result,
                         "eligible": "no" if reason else "yes", "exclusion_reason": reason})
    rows.sort(key=lambda r: (r["created_utc"], r["game_id"], r["color"]))
    out_games.sort(key=lambda x: (x["created_utc"], x["game_id"]))
    return {"games": out_games, "rows": rows}


def public_definition(d: dict) -> dict:
    return {k: v for k, v in d.items() if not k.startswith("_")}


def _count(items, key) -> dict:
    out: dict = {}
    for x in items:
        out[x[key]] = out.get(x[key], 0) + 1
    return dict(sorted(out.items()))


def overview(db, d: dict) -> dict:
    data = collect(db, d)
    games, rows = data["games"], data["rows"]
    elig = [r for r in rows if r["eligible"] == "yes"]
    finished = [g for g in games if not g["open"]]
    by_tc: dict = {}
    for g in games:
        b = by_tc.setdefault(g["time_control"], {"games": 0, "completed": 0, "tickets": 0})
        b["games"] += 1
        b["completed"] += 1 if (not g["open"] and g["termination"] not in ("aborted", "nostart", "abandoned")) else 0
    for r in elig:
        by_tc.setdefault(r["time_control"], {"games": 0, "completed": 0, "tickets": 0})["tickets"] += 1
    return {
        "definition": public_definition(d),
        "games": {
            "started": len(games),
            "completed": sum(1 for g in finished if g["termination"] not in ("aborted", "nostart", "abandoned")),
            "aborted": sum(1 for g in finished if g["termination"] in ("aborted", "nostart")),
            "abandoned": sum(1 for g in finished if g["termination"] == "abandoned"),
            "notStarted": sum(1 for g in games if g["not_started"]),
            "unfinished": sum(1 for g in games if g["open"] and not g["not_started"]),
            "activeNow": sum(1 for g in games if g["blocks_drawing"]),
            "byType": _count(games, "game_type"),
            "humanVsHuman": sum(1 for g in games if not g["ai"] and g["members"] + g["guests"] == 2),
            "withGuests": sum(1 for g in games if g["guests"] > 0),
            "directAiPage": None,
        },
        "accounts": {
            "registeredParticipants": len({r["chessmen_number"] for r in rows}),
            "eligibleParticipants": len({r["chessmen_number"] for r in elig}),
        },
        "tickets": {"total": len(elig), "byGameType": _count(elig, "game_type"), "bySpeed": _count(elig, "speed")},
        "exclusions": _count([r for r in rows if r["eligible"] == "no"], "exclusion_reason"),
        "byTimeControl": dict(sorted(by_tc.items())),
        "canDrawNow": not any(g["blocks_drawing"] for g in games) and dt.datetime.now(dt.timezone.utc) >= d["_end"],
        "notes": {
            "units": "games = lila games created in the window; accounts = distinct ChessmenNumbers; tickets = eligible "
                     "(game, registered participant) rows; searches are not counted here (waiting tool).",
            "directAiPage": "Games on the /ai page are played in the browser and not stored by lila: not countable.",
            "guests": "Guests play without an account: counted as games, never as participants or tickets.",
        },
    }


def participants(db, d: dict) -> list[dict]:
    data = collect(db, d)
    by: dict = {}
    for r in data["rows"]:
        p = by.setdefault(r["chessmen_number"], {
            "chessmen_number": r["chessmen_number"], "first_game_utc": r["created_utc"], "last_game_utc": r["created_utc"],
            "games_started": 0, "games_completed": 0, "games_abandoned": 0, "eligible_games": 0, "vs_human": 0,
            "vs_ai": 0, "wins": 0, "draws": 0, "losses": 0, "tickets": 0, "reasons": {}})
        p["first_game_utc"] = min(p["first_game_utc"], r["created_utc"])
        p["last_game_utc"] = max(p["last_game_utc"], r["created_utc"])
        p["games_started"] += 1
        p["games_completed"] += 1 if r["result"] and r["termination"] != "abandoned" else 0
        p["games_abandoned"] += 1 if r["termination"] == "abandoned" else 0
        p["vs_ai" if r["opponent"] == "ai" else "vs_human"] += 1
        if r["result"]:
            p[{"win": "wins", "draw": "draws", "loss": "losses"}[r["result"]]] += 1
        if r["eligible"] == "yes":
            p["eligible_games"] += 1
            p["tickets"] += 1
        else:
            p["reasons"][r["exclusion_reason"]] = p["reasons"].get(r["exclusion_reason"], 0) + 1
    out = []
    for p in sorted(by.values(), key=lambda x: x["chessmen_number"]):
        organiser = p["reasons"].get("organiser_account")
        p["eligibility"] = "eligible" if p["tickets"] > 0 else "not eligible"
        p["exclusion_reason"] = ("organiser_account" if organiser else
                                 ",".join(sorted(p["reasons"])) if p["tickets"] == 0 else "")
        out.append(p)
    return out


def csv_text(rows: list[dict]) -> str:
    cols = ["game_id", "original_game_id", "created_utc", "finished_utc", "chessmen_number", "color", "opponent",
            "game_type", "source", "time_control", "speed", "moves", "termination", "eligible", "exclusion_reason"]
    lines = [",".join(cols)] + [",".join(str(r[c]) for c in cols) for r in rows]
    return "\n".join(lines) + "\n"
