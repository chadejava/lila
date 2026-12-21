#!/usr/bin/env python3
"""chessmen: CM-P045 rookie rates from recorded games (JSON lines as beginner_selfplay.py --opponent writes them:
{id, moves, measure: white|black, result, termination, diag: [[ply, rookie block], ...]}; real games without "diag" work
too, the tbase-only rates are then left out).

From the moves alone (python-chess), on the rookie's side:
  capture %       positions with a legal capture: a capture was played
  check %         positions with a legal check: a check was played (also without a legal capture: greed comes first)
  mates given     games the rookie won by mate, split by an open endgame (at most 6 men besides the kings) or a busy board
  stalemates      games that ended in stalemate by the rookie's move
  flank openings  an a- or h-pawn move in the first 6 own moves, and a rook lift (Ra3/Rh3, Black Ra6/Rh6) in the first 12
  scholar mates   the rookie mated by a queen or bishop on its own f-pawn square (f2/f7) within the first 30 plies
  score           the rookie's points against the opponent
From the tbase diagnostics: Scholar's-mate threats seen and not defended, attacked pieces noticed (when that step was
reached), the steps played.

Usage: rookie_measure.py games.jsonl [more.jsonl ...] [--json]
"""
import collections, json, sys

import chess

files = [a for a in sys.argv[1:] if not a.startswith("--")]
as_json = "--json" in sys.argv


def men(board):
    return sum(1 for p in board.piece_map().values() if p.piece_type != chess.KING)


def pct(a, b):
    return round(100.0 * a / b, 1) if b else None


def measure(paths):
    t = collections.Counter()
    by_opp = collections.defaultdict(lambda: collections.Counter())
    steps = collections.Counter()
    endings = collections.Counter()
    for path in paths:
        for line in open(path, encoding="utf-8"):
            if not line.strip():
                continue
            g = json.loads(line)
            me = chess.WHITE if g.get("measure") == "white" else chess.BLACK
            opp = g.get("opponent", "?")
            board = chess.Board(g.get("fen") or chess.STARTING_FEN)
            own_moves = 0
            pawn_early = lift_early = False
            last_mover, last_move, last_piece, mate_open = None, None, None, False
            for uci in g["moves"]:
                mv = chess.Move.from_uci(uci)
                if board.turn == me:
                    own_moves += 1
                    legal = list(board.legal_moves)
                    if any(board.is_capture(m) for m in legal):
                        t["captureChances"] += 1
                        t["captured"] += board.is_capture(mv)
                    if any(board.gives_check(m) for m in legal):
                        t["checkChances"] += 1
                        t["checked"] += board.gives_check(mv)
                        if not any(board.is_capture(m) for m in legal):   # the check rule alone (greed comes first)
                            t["checkOnlyChances"] += 1
                            t["checkOnly"] += board.gives_check(mv)
                    piece = board.piece_at(mv.from_square)
                    fr, to = chess.square_name(mv.from_square), chess.square_name(mv.to_square)
                    if own_moves <= 6 and piece.piece_type == chess.PAWN and fr[0] in "ah":
                        pawn_early = True
                    lifts = {"a1a3", "h1h3"} if me == chess.WHITE else {"a8a6", "h8h6"}
                    if own_moves <= 12 and piece.piece_type == chess.ROOK and fr + to in lifts:
                        lift_early = True
                    mate_open = men(board) <= 6
                last_mover, last_piece = board.turn, board.piece_at(mv.from_square)
                last_move = mv
                board.push(mv)
            t["games"] += 1
            res = g.get("result", "*")
            pts = 1 if res == ("1-0" if me == chess.WHITE else "0-1") else 0.5 if res == "1/2-1/2" else 0
            by_opp[opp]["games"] += 1
            by_opp[opp]["points"] += pts
            by_opp[opp]["won"] += pts == 1
            by_opp[opp]["lost"] += pts == 0
            endings[(opp, g.get("termination", "?"))] += 1
            t["pawnEarly"] += pawn_early
            t["flank"] += pawn_early and lift_early
            if board.is_checkmate():
                if last_mover == me:
                    t["matesGiven"] += 1
                    t["matesGivenOpen" if mate_open else "matesGivenBusy"] += 1
                elif (board.ply() <= 30 and last_piece and last_piece.piece_type in (chess.QUEEN, chess.BISHOP)
                      and last_move.to_square == (chess.F2 if me == chess.WHITE else chess.F7)):
                    t["scholarMated"] += 1
            if board.is_stalemate() and last_mover == me:
                t["stalematesGiven"] += 1
            for ply, d in g.get("diag", []):
                if not d:
                    continue
                t["diagMoves"] += 1
                steps[d.get("step", "?")] += 1
                ch, sk = d.get("chances") or [], d.get("skipped") or []
                if "scholar" in ch:
                    t["scholarThreats"] += 1
                    t["scholarMissed"] += "scholar" in sk
                if "threat" in ch:
                    t["threatReached"] += 1
                    t["threatNoticed"] += d.get("step") == "threat"
                if "stalemate" in ch:
                    t["stalemateChances"] += 1
                if "mate" in ch:
                    t["mateChances"] += 1
                if d.get("flank"):
                    t["flankPlanMoves"] += 1
    out = {
        "games": t["games"],
        "capturePct": pct(t["captured"], t["captureChances"]), "captureChances": t["captureChances"],
        "checkPct": pct(t["checked"], t["checkChances"]), "checkChances": t["checkChances"],
        "checkPctNoCapture": pct(t["checkOnly"], t["checkOnlyChances"]), "checkNoCaptureChances": t["checkOnlyChances"],
        "matesGiven": t["matesGiven"], "matesGivenBusy": t["matesGivenBusy"], "matesGivenOpen": t["matesGivenOpen"],
        "mateInOneChances": t["mateChances"] or None,
        "stalematesGiven": t["stalematesGiven"], "stalemateChances": t["stalemateChances"] or None,
        "flankGamesPct": pct(t["flank"], t["games"]), "earlyAHPawnPct": pct(t["pawnEarly"], t["games"]),
        "scholarMated": t["scholarMated"], "scholarThreats": t["scholarThreats"] or None,
        "scholarNotDefendedPct": pct(t["scholarMissed"], t["scholarThreats"]),
        "threatNoticedPct": pct(t["threatNoticed"], t["threatReached"]), "threatReached": t["threatReached"] or None,
        "steps": dict(steps.most_common()),
        "byOpponent": {k: {"games": v["games"], "won": v["won"], "lost": v["lost"], "drawn": v["games"] - v["won"] - v["lost"],
                           "scorePct": pct(v["points"], v["games"])} for k, v in by_opp.items()},
        "endings": {f"{k[0]}: {k[1]}": n for k, n in sorted(endings.items())},
    }
    return out


r = measure(files)
if as_json:
    print(json.dumps(r, indent=2))
else:
    for k, v in r.items():
        print(f"{k:24} {v}")
