#!/usr/bin/env python3
"""chessmen: CM-P043 calibration games. The beginner persona plays itself (both sides, as in DEV10's CM-P026 data where
both players are beginners) through the real dev tbase (ci.ashx select), with Stockfish giving the lines as lila does
(MultiPV 10, a fixed node budget). The resign rule tbase answers is applied as lila does (eval at or below thresholdCp
for movesInRow own moves in a row, then one roll per lost streak). Writes one JSON line per game for beginner_measure.py.

Runs on Bima (dev), at low priority: nice -n 19 lila-db-seed/venv/bin/python beginner_selfplay.py --games 120 --out cal.jsonl
CM-P045: --opponent plays the profile against another profile (or "random": a uniformly random legal move), colours
alternating per game (even games: the profile has White); the output then measures the profile's side only and keeps its
tbase diagnostics per move ("diag": [ply, the beginner or rookie block]). Example (rookie against the beginner):
  beginner_selfplay.py --profile member-rookie --opponent member-beginner-real --games 60 --out rk_vs_beg.jsonl
No lila, no accounts, no ratings: nothing is stored anywhere but the output file.
"""
import argparse, json, random, sys, threading, time
from concurrent.futures import ThreadPoolExecutor

import chess
import chess.engine
import requests

ap = argparse.ArgumentParser()
ap.add_argument("--games", type=int, default=100)
ap.add_argument("--workers", type=int, default=2)
ap.add_argument("--nodes", type=int, default=150000)
ap.add_argument("--profile", default="member-beginner-real")
ap.add_argument("--engine", default="/home/isnusun/lila-fork/stockfish/stockfish-19")
ap.add_argument("--url", default="http://108.224.130.161/ci.ashx")
ap.add_argument("--host", default="tbase-dev.chess.stream")
ap.add_argument("--max-plies", type=int, default=300)
ap.add_argument("--out", required=True)
ap.add_argument("--seed", type=int, default=43)
ap.add_argument("--opponent", default="", help="CM-P045: another profile key, or random; empty = the profile plays itself")
ap.add_argument("--tag", default="cmp043", help="CM-P045: game id prefix")
ap.add_argument("--no-resign", default="", help="M-225: profile keys (comma list) whose resign rule is ignored, e.g. member-easy,member-casual")
args = ap.parse_args()

H = {"Host": args.host, "Content-Type": "application/json", "User-Agent": "chessmen-cm-p043-selfplay"}
lock = threading.Lock()


def post(action, body=None):
    for n in range(5):
        try:
            r = requests.post(f"{args.url}?action={action}", headers=H, data=json.dumps(body or {}), timeout=30)
            if r.status_code == 429:
                time.sleep(2 + n)
                continue
            r.raise_for_status()
            return r.json()
        except requests.RequestException as e:
            if n == 4:
                raise
            time.sleep(1 + n)


def candidates(engine, board):
    infos = engine.analyse(board, chess.engine.Limit(nodes=args.nodes), multipv=10)
    out = []
    for i in infos:
        if "pv" not in i or not i["pv"]:
            continue
        sc = i["score"].pov(board.turn)
        if sc.is_mate():
            out.append({"move": i["pv"][0].uci(), "score": {"type": "mate", "value": sc.mate()}})
        else:
            out.append({"move": i["pv"][0].uci(), "score": {"type": "cp", "value": sc.score()}})
    return out


def play(n):
    rnd = random.Random(args.seed * 100003 + n)
    engine = chess.engine.SimpleEngine.popen_uci(args.engine)
    engine.configure({"Threads": 1, "Hash": 16})
    try:
        s = post("session")
        sid, tok = s["sessionId"], s["sessionToken"]
        board = chess.Board()
        moves, steps, diag = [], [], []
        mine = chess.WHITE if n % 2 == 0 else chess.BLACK   # CM-P045: the profile's colour against an opponent
        own = {chess.WHITE: [], chess.BLACK: []}
        lost = {chess.WHITE: 0, chess.BLACK: 0}
        rolled = {chess.WHITE: None, chess.BLACK: None}
        result, termination = "*", "?"
        last, last_cap = "", False
        while True:
            if board.is_checkmate():
                result, termination = ("0-1" if board.turn == chess.WHITE else "1-0"), "mate"
                break
            if board.is_stalemate():
                result, termination = "1/2-1/2", "stalemate"
                break
            if board.is_insufficient_material() or board.can_claim_draw():
                result, termination = "1/2-1/2", "draw"
                break
            if len(moves) >= args.max_plies:
                result, termination = "1/2-1/2", "max-plies"
                break
            side = board.turn
            prof = args.profile if not args.opponent or side == mine else args.opponent
            if prof == "random":
                mv = rnd.choice(list(board.legal_moves))
                steps.append("random")
                last_cap = board.is_capture(mv)
                last = mv.uci()
                own[side].append(mv.uci())
                moves.append(mv.uci())
                board.push(mv)
                continue
            cands = candidates(engine, board)
            if not cands:
                result, termination = "1/2-1/2", "no-lines"
                break
            body = {
                "sessionId": sid, "sessionToken": tok, "requestId": f"g{n}-p{len(moves)}", "gameId": f"{args.tag}g{n}",
                "fen": board.fen(), "ply": len(moves), "difficulty": prof, "diagnostics": True,
                "candidates": cands,
                "timing": {"timeControl": "blitz", "lastMove": last, "lastMoveCapture": last_cap},
                "selection": {"recentMoves": list(reversed(own[board.turn][-6:]))},
            }
            a = post("select", body)
            mv = chess.Move.from_uci(a["move"])
            assert mv in board.legal_moves, a["move"]
            d = a.get("diagnostics", {})
            block = d.get("beginner") or d.get("rookie") or {}
            steps.append(block.get("step", "?"))
            if args.opponent and side == mine:
                diag.append([len(moves), block])
            # the resign rule, as lila applies it: the eval before the move, from the mover's side
            rule = a.get("resign")
            best = cands[0]["score"]
            ev = 100000 if best["type"] == "mate" and best["value"] > 0 else -100000 if best["type"] == "mate" else best["value"]
            if prof in args.no_resign.split(","):   # M-225: measure this level without its M-221 resignation
                rule = None
            if rule and rule.get("enabled", True) and len(moves) // 2 + 1 > rule.get("minMove", 0):   # M-221 minMove
                if ev <= rule["thresholdCp"]:
                    lost[side] += 1
                else:
                    lost[side], rolled[side] = 0, None
                if lost[side] >= rule["movesInRow"]:
                    if rolled[side] is None:
                        rolled[side] = rnd.random() < rule.get("probability", 1)
                    if rolled[side]:
                        result, termination = ("0-1" if side == chess.WHITE else "1-0"), "resign"
                        break
            last_cap = board.is_capture(mv)
            last = mv.uci()
            own[side].append(mv.uci())
            moves.append(mv.uci())
            board.push(mv)
        g = {"id": f"{args.tag}-{n}", "moves": moves, "steps": steps, "result": result, "termination": termination,
             "measure": "both", "profile": args.profile}
        if args.opponent:
            g.update({"measure": "white" if mine == chess.WHITE else "black", "opponent": args.opponent, "diag": diag})
        return g
    finally:
        engine.quit()


def main():
    done = 0
    t0 = time.time()
    with open(args.out, "a", encoding="utf-8") as f, ThreadPoolExecutor(max_workers=args.workers) as ex:
        for g in ex.map(play, range(args.games)):
            with lock:
                f.write(json.dumps(g) + "\n")
                f.flush()
                done += 1
                print(f"{done}/{args.games} {g['termination']} {len(g['moves'])} plies {time.time() - t0:.0f}s", flush=True)


if __name__ == "__main__":
    main()
