#!/usr/bin/env python3
"""chessmen: CM-P039 planted-chance calibration (lila-fork/docs/reports/CM-P039_PLANTED_CHANCE_DESIGN.md).
Replays recorded AI positions (one JSON object per line: fen, ply, profile, tc, clock, ms, nodes, cands[{u, cp|m}])
through the dev tbase exactly as lila does: the select request with selection.chance, then the searches tbase asks
for (Stockfish, the move's budget or tbase's node limit), at most 3 rounds. Uses calibration profiles (cal-expert,
cal-master: the live profiles with probeRate 1), so every eligible position is probed once.
Reports how often a chance is planted, why not, the puzzles (length, first move, difficulty) and the extra engine time.
Usage (on Bima):
  lila-db-seed/venv/bin/python chance_calibrate.py positions.jsonl http://108.224.130.161/ci.ashx tbase-dev.chess.stream
Writes chance-calibration.json next to the input.
"""
import collections
import json
import os
import statistics
import sys
import time

import chess
import chess.engine
import requests

src, url, host = sys.argv[1], sys.argv[2], sys.argv[3]
STOCKFISH = os.environ.get("STOCKFISH", "/usr/games/stockfish")
H = {"Host": host, "Content-Type": "application/json", "User-Agent": "chessmen-chance-calibrate"}


def post(query, body):
    for n in range(4):
        r = requests.post(f"{url}?{query}", data=json.dumps(body), headers=H, timeout=20)
        if r.status_code == 429:
            time.sleep(5 + 5 * n)
            continue
        return r.status_code, r.json()
    return 429, {}


def session():
    st, js = post("action=session", {})
    assert st == 200, f"session {st} {js}"
    return js["sessionId"], js["sessionToken"]


def score(c):
    return {"type": "mate", "value": c["m"]} if c.get("m") is not None else {"type": "cp", "value": c.get("cp") or 0}


def line_json(info):
    pv = info.get("pv") or []
    s = info["score"].relative
    sc = {"type": "mate", "value": s.mate()} if s.is_mate() else {"type": "cp", "value": s.score()}
    return {"move": pv[0].uci(), "score": sc, "pv": [m.uci() for m in pv[:8]]}


def run_search(engine, fen, ask, ms, nodes):
    board = chess.Board(fen)
    for m in ask["moves"]:
        board.push_uci(m)
    if board.is_game_over():
        return [], 0
    n = ask.get("nodes") or nodes
    limit = chess.engine.Limit(time=ms / 1000.0, nodes=n) if n else chess.engine.Limit(time=ms / 1000.0)
    t0 = time.time()
    infos = engine.analyse(board, limit, multipv=ask.get("multiPv", 2))
    took = int((time.time() - t0) * 1000)
    if isinstance(infos, dict):
        infos = [infos]
    return [line_json(i) for i in infos if i.get("pv")], took


def main():
    positions = [json.loads(l) for l in open(src) if l.strip()]
    engine = chess.engine.SimpleEngine.popen_uci(STOCKFISH)
    engine.configure({"Threads": 1, "Hash": 16})
    out = []
    sid, tok = session()
    for i, p in enumerate(positions):
        if i % 20 == 0:
            sid, tok = session()
        prof = "cal-" + p["profile"].split("-")[1]
        body = {
            "sessionId": sid, "sessionToken": tok, "requestId": f"cal-{i}", "gameId": f"cal{i:05d}",
            "fen": p["fen"], "ply": p["ply"], "difficulty": prof, "mode": "practice",
            "engine": {"name": "Stockfish", "depth": 12, "searchTimeMs": p.get("ms") or 100, "scorePerspective": "side-to-move"},
            "candidates": [{"move": c["u"], "score": score(c)} for c in p["cands"]],
            "timing": {"timeControl": p.get("tc") or "bullet", "personality": "normal",
                       "clock": {"remainingMs": max(p.get("clock") or 60000, 60000), "incrementMs": 1000, "initialMs": 120000}},
            "diagnostics": True,
        }
        results, rounds, searches, eng_ms, status, chance = [], 0, 0, 0, "", None
        while True:
            body["selection"] = {"defense": True, "recentLosses": [], "relief": False, "recentMoves": [], "bookCheck": True,
                                 "chance": {"search": True, "planted": 0, "lastPly": -1, **({"results": results} if results else {})}}
            st, ans = post("action=select", body)
            time.sleep(0.25)
            if st != 200:
                err = ans if isinstance(ans, dict) else {}
                status = f"http-{st}:{err.get('code') or (err.get('error') if isinstance(err.get('error'), str) else '')}"[:80]
                print(i, status, file=sys.stderr)
                break
            chance = (ans.get("diagnostics") or {}).get("chance") or {}
            status = chance.get("status", "none")
            if status != "search" or rounds >= 3:
                break
            for ask in chance.get("searches", []):
                lines, took = run_search(engine, p["fen"], ask, p.get("ms") or 100, p.get("nodes"))
                eng_ms += took
                searches += 1
                results.append({"id": ask["id"], "lines": lines})
            rounds += 1
        rec = {"i": i, "profile": p["profile"], "tc": p.get("tc"), "ply": p["ply"], "status": status,
               "skip": chance.get("skip") if chance else None, "rounds": rounds, "searches": searches, "engineMs": eng_ms,
               "planted": chance.get("planted") if chance else None,
               "whys": [x.get("why") for x in (chance or {}).get("probes", [])]}
        out.append(rec)
        print(f"{i:3d} {p['profile']:13s} ply {p['ply']:2d} {status:8s} rounds {rounds} searches {searches:2d} {eng_ms:5d} ms"
              + (f"  planted {rec['planted']['move']} sol {' '.join(rec['planted']['solution'])} len {rec['planted']['length']} "
                 f"{rec['planted']['firstKind']} d={rec['planted']['difficulty']}" if rec["planted"] else
                 f"  {rec['skip'] or ''} {','.join(w or 'ok' for w in rec['whys'])}"), flush=True)
    engine.quit()
    json.dump(out, open(os.path.join(os.path.dirname(os.path.abspath(src)), "chance-calibration.json"), "w"), indent=1)

    print()
    for prof in sorted({r["profile"] for r in out}):
        rs = [r for r in out if r["profile"] == prof]
        st = collections.Counter(r["status"] if r["status"] != "skip" else "skip:" + (r["skip"] or "") for r in rs)
        probed = [r for r in rs if r["rounds"] > 0]
        planted = [r for r in rs if r["planted"]]
        whys = collections.Counter(w or "ok" for r in rs for w in r["whys"])
        print(f"== {prof}: {len(rs)} positions; {len(planted)} planted ({100 * len(planted) / len(rs):.1f} %)")
        print("   statuses:", dict(st))
        print("   probe results:", dict(whys))
        if probed:
            print(f"   per probed moment: rounds {statistics.mean(r['rounds'] for r in probed):.2f}, searches "
                  f"{statistics.mean(r['searches'] for r in probed):.1f}, engine {statistics.mean(r['engineMs'] for r in probed):.0f} ms "
                  f"(max {max(r['engineMs'] for r in probed)} ms)")
        if planted:
            print("   planted: length", dict(collections.Counter(r["planted"]["length"] for r in planted)),
                  "first", dict(collections.Counter(r["planted"]["firstKind"] for r in planted)),
                  "difficulty", dict(collections.Counter(r["planted"]["difficulty"] for r in planted)))


main()
