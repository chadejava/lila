#!/usr/bin/env python3
"""chessmen: Queen Odds research export (TASK #027 phase 1.1, development only).

Writes every finished Queen Odds game (persona strategy queenOdds@*) that is not yet exported, through the read-only
statistics MCP's own functions (lila/chessmen/mcp/chessmen_mcp.py), so the same privacy rules apply: players by role
only, no account numbers, user ids, ratings, sessions or e-mail addresses. IPv4 addresses (for example tbase's
internal endpoint) are removed from everything written.

Per game, in <out>/games/<gameId>/:
  game.pgn         the PGN with clocks
  game.json        metadata, start FEN, result, persona (strategy, versions, rematch links), engine, decision-log status
                   and missing plies (get_game)
  decisions.json   every recorded AI decision (get_ci_decisions, all pages): position, Stockfish candidates with
                   evaluations, features, weights, book candidates with evidence and rejection reasons, the plan
                   (source, transition, recovery, material), the selected move, rolls, thinking time and clock
  summary.json     the get_queen_odds_games row: sources, book status, transition, missing plies
And <out>/configs/<configVersion>.json: the CI settings of every version the games used (get_ci_configuration).

Usage (on Bima, with the MCP's environment):
  CM_ENV=dev CM_HOST=dev.chess.men CM_TOOLS=~/lila-fork/lila/chessmen/tools \\
    ~/lila-fork/mcp-venv/bin/python qo_research_export.py --out DIR [--known FILE] [--days 365]
--known: a file with one already exported game id per line (they are skipped).
Prints one line per exported game and a final count. Read-only: nothing in MongoDB changes.
"""
import argparse
import json
import os
import re
import sys

ap = argparse.ArgumentParser()
ap.add_argument("--out", required=True)
ap.add_argument("--known", default="")
ap.add_argument("--days", type=int, default=365)
args = ap.parse_args()

sys.path.insert(0, os.path.expanduser("~/lila-fork/mcp"))
import chessmen_mcp as m  # noqa: E402

IPV4 = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")


def clean(obj):
    """remove IPv4 addresses anywhere in the structure; drop the tbase endpoint field"""
    if isinstance(obj, dict):
        return {k: clean(v) for k, v in obj.items() if k != "endpoint"}
    if isinstance(obj, list):
        return [clean(v) for v in obj]
    if isinstance(obj, str):
        return IPV4.sub("[address removed]", obj)
    return obj


def write(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        if isinstance(obj, str):
            f.write(obj)
        else:
            json.dump(clean(obj), f, ensure_ascii=False, indent=1, default=str)
            f.write("\n")


known = set()
if args.known and os.path.exists(args.known):
    known = {line.strip() for line in open(args.known, encoding="utf-8") if line.strip()}

listing = json.loads(m.get_queen_odds_games(50, args.days))
rows = listing.get("games", [])
# get_queen_odds_games returns at most 50; older games are reached by the persona records directly
ids = [r["gameId"] for r in rows]
for rec in m.DB.chessmen_ci_persona.find({"strategy": {"$regex": "^queenOdds@"}, "at": {"$gte": m._since(args.days)}},
                                          {"_id": 1}).sort("at", -1):
    if rec["_id"] not in ids:
        ids.append(rec["_id"])
by_id = {r["gameId"]: r for r in rows}

versions = set()
done = 0
for gid in ids:
    if gid in known:
        continue
    game = json.loads(m.get_game(gid))
    if game.get("error"):
        continue  # still running (or gone): exported on a later run
    d = f"{args.out}/games/{gid}"
    decisions, frm = [], 0
    missing = []
    while True:
        page = json.loads(m.get_ci_decisions(gid, frm, 9999, 60))
        decisions += page.get("decisions", [])
        missing += page.get("missingPlies", [])
        if page.get("nextFromPly") is None:
            break
        frm = page["nextFromPly"]
    ci = game.get("ci") or {}
    persona = ci.get("persona") or {}
    start = (persona.get("start") or {}).get("fen")
    meta = {
        "export": {"tool": "qo_research_export.py", "task": "TASK #027 phase 1.1", "env": listing.get("env"),
                   "privacy": "players by role only; no account, rating, session, e-mail or IP address"},
        "startFen": start,
        "game": {k: v for k, v in game.items() if k != "pgn"},
        "decisionCount": len(decisions),
        "missingDecisionPlies": sorted(set(missing) | set((ci.get("decisionLogging") or {}).get("missingPlies") or [])),
        "versions": {
            "ci": ci.get("algorithmVersion"),
            "configVersions": ci.get("configVersions"),
            "strategy": persona.get("strategy"),
            "playing": persona.get("playing"),
            "algorithm": persona.get("algorithm"),
            "pinnedConfigVersion": persona.get("configVersion"),
            "engine": ci.get("engine"),
            "strategyReleases": sorted({((x.get("plan") or {}).get("strategy") or {}).get("release")
                                        for x in decisions} - {None}),
            "bookVersions": sorted({(((x.get("plan") or {}).get("strategy") or {}).get("book") or {}).get("version")
                                    for x in decisions} - {None, ""}),
        },
    }
    write(f"{d}/game.pgn", game.get("pgn") or "")
    write(f"{d}/game.json", meta)
    write(f"{d}/decisions.json", {"gameId": gid, "conventions": m.CI_CONVENTIONS, "decisions": decisions})
    summary = by_id.get(gid) or {"gameId": gid}
    summary = {**summary, "startFen": start, "decisionCount": len(decisions), "missingDecisionPlies": meta["missingDecisionPlies"]}
    write(f"{d}/summary.json", summary)
    for v in (ci.get("configVersions") or []) + [persona.get("configVersion")]:
        if v:
            versions.add(v)
    done += 1
    print(f"exported {gid} decisions={len(decisions)} missing={len(meta['missingDecisionPlies'])}", flush=True)

for v in sorted(versions):
    write(f"{args.out}/configs/{v}.json", json.loads(m.get_ci_configuration(v)))
print(f"done: {done} new games, {len(versions)} settings versions")
