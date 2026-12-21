#!/usr/bin/env python3
"""chessmen: CM-P043, the beginner persona's rates in recorded games, by DEV10's CM-P026 definitions (python-chess, no
engine; written again here from CM-P026's character_beginner.json "definitions", independent of tbase's C# code):

  SEE        static exchange on one square, least valuable attacker first, x-rays by playing the captures out, pins
             and checks ignored; P1 N3 B3 R5 Q9.
  hang       after the move (not mate) the opponent has a legal capture with SEE > 0 that gains at least what the move
             itself captured + 1; piece = the one the opponent's best capture wins.
  free       a capturable opponent piece nothing defends (outside the recapture square); taken = the move captures a
             free piece at least as valuable as the best one; skipped = no capture with SEE > 0 at all.
  recapture  the opponent's last move captured on X and a legal capture on X has SEE > 0; taken = the move captures on X.
  mate in 1  the mover has a mating move; found = the move mates.
  phases     opening = moves 1-12; endgame = at most 6 pieces other than kings and pawns; else middlegame.

Input: a JSONL file of games {"id", "moves": [uci...], "fen"?: start, "measure": "white"|"black"|"both", "result"?,
"termination"?}. Output: the rates and the CM-P026 targets side by side (JSON on stdout with --json).
Usage: beginner_measure.py games.jsonl [--json]
"""
import json, sys
from collections import Counter, defaultdict

import chess

VAL = {chess.PAWN: 1, chess.KNIGHT: 3, chess.BISHOP: 3, chess.ROOK: 5, chess.QUEEN: 9, chess.KING: 100}
NAMES = {chess.PAWN: "pawn", chess.KNIGHT: "knight", chess.BISHOP: "bishop", chess.ROOK: "rook", chess.QUEEN: "queen"}

# CM-P026 targets: 400-600 and 600-750 bands (character_beginner.json) and the brief's numbers
TARGETS = {
    "hangPer100ExclPawns": (14.17, 11.48, "~12"),
    "hangPer100Pawn": (13.56, 12.35, ""),
    "hangPer100Queen": (2.5, 1.9, "~2"),
    "hangPer100Knight": (4.36, 3.69, ""),
    "hangPer100Bishop": (3.54, 2.91, ""),
    "hangPer100Rook": (3.77, 2.98, ""),
    "freeKnightSkippedPct": (42.0, 37.0, "~40"),
    "freeBishopSkippedPct": (39.5, 34.9, "~40"),
    "freeRookSkippedPct": (33.4, 28.0, ""),
    "freeQueenSkippedPct": (33.4, 27.8, ""),
    "freePawnSkippedPct": (53.9, 52.2, ""),
    "recaptureTakenPct": (76.5, 82.4, "~80"),
    "mateIn1FoundPct": (30.6, 40.8, "40 (Chacha)"),
}


def least_attacker(board, sq, color):
    best, bv = None, 10 ** 9
    for s in board.attackers(color, sq):
        v = VAL[board.piece_type_at(s)]
        if v < bv:
            best, bv = s, v
    return best


def see(board, move):
    """What the capture wins for the side making it (0 for a non-capture)."""
    b = board.copy(stack=False)
    mover = b.piece_at(move.from_square)
    if b.is_en_passant(move):
        captured = 1
        b.remove_piece_at(move.to_square + (-8 if mover.color == chess.WHITE else 8))
    elif b.piece_at(move.to_square):
        captured = VAL[b.piece_type_at(move.to_square)]
    else:
        return 0
    gain = [captured]
    on_square = VAL[mover.piece_type]
    b.remove_piece_at(move.from_square)
    b.set_piece_at(move.to_square, mover)
    side = not mover.color
    while len(gain) < 33:
        a = least_attacker(b, move.to_square, side)
        if a is None:
            break
        gain.append(on_square - gain[-1])
        p = b.piece_at(a)
        on_square = VAL[p.piece_type]
        b.remove_piece_at(a)
        b.set_piece_at(move.to_square, p)
        side = not side
    for d in range(len(gain) - 1, 0, -1):
        gain[d - 1] = -max(-gain[d - 1], gain[d])
    return gain[0]


def captured_value(board, move):
    if board.is_en_passant(move):
        return 1
    p = board.piece_type_at(move.to_square)
    return VAL[p] if p else 0


def hang_piece(board, move):
    """The piece type the opponent's best winning capture takes after the move, or None."""
    own = captured_value(board, move)
    after = board.copy(stack=False)
    after.push(move)
    if after.is_checkmate() or not any(True for _ in after.legal_moves):
        return None
    best = None
    for r in after.legal_moves:
        if not after.is_capture(r):
            continue
        g = see(after, r)
        if g <= 0 or g < own + 1:
            continue
        t = chess.PAWN if after.is_en_passant(r) else after.piece_type_at(r.to_square)
        key = (g, VAL[t])
        if best is None or key > best[0]:
            best = (key, t)
    return best[1] if best else None


def phase(board):
    if board.fullmove_number <= 12:
        return "opening"
    pieces = sum(1 for p in board.piece_map().values() if p.piece_type not in (chess.PAWN, chess.KING))
    return "endgame" if pieces <= 6 else "middlegame"


def measure(games):
    moves = 0
    by_phase = Counter()
    hang = Counter()
    hang_phase = Counter()
    free = defaultdict(Counter)       # piece -> taken / skipped / other
    recap = Counter()
    mate = Counter()
    ends = Counter()
    lengths = []
    for g in games:
        board = chess.Board(g.get("fen") or chess.STARTING_FEN)
        side = g.get("measure", "both")
        last, last_capture = None, False
        for uci in g["moves"]:
            mv = chess.Move.from_uci(uci)
            mover = board.turn
            counted = side == "both" or (side == "white") == (mover == chess.WHITE)
            if counted:
                moves += 1
                ph = phase(board)
                by_phase[ph] += 1
                legal = list(board.legal_moves)
                # mate in 1
                mates = [m for m in legal if board.gives_check(m) and is_mate_after(board, m)]
                if mates:
                    mate["chances"] += 1
                    mate["found"] += mv in mates
                # recapture
                x = last.to_square if last is not None and last_capture else None
                if x is not None:
                    rc = [m for m in legal if m.to_square == x and board.is_capture(m) and see(board, m) > 0]
                    if rc:
                        recap["chances"] += 1
                        recap["taken"] += mv.to_square == x and board.is_capture(mv)
                # free pieces
                opp = not mover
                frees = [m for m in legal if board.piece_at(m.to_square) is not None and board.color_at(m.to_square) == opp
                         and m.to_square != x and not board.is_attacked_by(opp, m.to_square)]
                if frees:
                    top = max(VAL[board.piece_type_at(m.to_square)] for m in frees)
                    kind = NAMES[next(board.piece_type_at(m.to_square) for m in frees if VAL[board.piece_type_at(m.to_square)] == top)]
                    free[kind]["chances"] += 1
                    if mv in frees and VAL[board.piece_type_at(mv.to_square)] >= top:
                        free[kind]["taken"] += 1
                    elif board.is_capture(mv) and see(board, mv) > 0:
                        free[kind]["other"] += 1
                    else:
                        free[kind]["skipped"] += 1
                # hang
                hp = hang_piece(board, mv)
                if hp is not None:
                    hang[NAMES[hp]] += 1
                    if hp != chess.PAWN:
                        hang_phase[ph] += 1
            last_capture = board.is_capture(mv)
            last = mv
            board.push(mv)
        ends[g.get("termination", "?")] += 1
        lengths.append(len(g["moves"]))
    per100 = lambda n: round(100.0 * n / moves, 2) if moves else None
    pct = lambda a, b: round(100.0 * a / b, 1) if b else None
    non_pawn = sum(v for k, v in hang.items() if k != "pawn")
    r = {
        "games": len(games), "movesMeasured": moves,
        "movesByPhasePct": {k: pct(v, moves) for k, v in by_phase.items()},
        "hangPer100ExclPawns": per100(non_pawn),
        "hangPer100Pawn": per100(hang["pawn"]),
        "hangPer100Queen": per100(hang["queen"]), "hangPer100Knight": per100(hang["knight"]),
        "hangPer100Bishop": per100(hang["bishop"]), "hangPer100Rook": per100(hang["rook"]),
        "hangExclPawnsPer100ByPhase": {k: round(100.0 * hang_phase[k] / by_phase[k], 2) if by_phase[k] else None for k in by_phase},
        "recaptureTakenPct": pct(recap["taken"], recap["chances"]), "recaptureChances": recap["chances"],
        "mateIn1FoundPct": pct(mate["found"], mate["chances"]), "mateIn1Chances": mate["chances"],
        "endings": dict(ends), "medianPlies": sorted(lengths)[len(lengths) // 2] if lengths else None,
    }
    for k in ("pawn", "knight", "bishop", "rook", "queen"):
        c = free[k]
        r[f"free{k.capitalize()}SkippedPct"] = pct(c["skipped"], c["chances"])
        r[f"free{k.capitalize()}Chances"] = c["chances"]
    return r


def is_mate_after(board, m):
    board.push(m)
    try:
        return board.is_checkmate()
    finally:
        board.pop()


def main():
    games = [json.loads(l) for l in open(sys.argv[1], encoding="utf-8") if l.strip()]
    r = measure(games)
    if "--json" in sys.argv:
        print(json.dumps({"measured": r, "targets": TARGETS}, indent=1))
        return
    print(f"games {r['games']}, moves measured {r['movesMeasured']}, by phase {r['movesByPhasePct']}, median plies {r['medianPlies']}")
    print(f"{'rate':28} {'measured':>9} {'400-600':>8} {'600-750':>8}  brief")
    for k, (a, b, brief) in TARGETS.items():
        print(f"{k:28} {str(r.get(k)):>9} {a:>8} {b:>8}  {brief}")
    print("hang excl. pawns by phase per 100:", r["hangExclPawnsPer100ByPhase"])
    print("chances: recapture", r["recaptureChances"], "mate-in-1", r["mateIn1Chances"],
          "free N/B/R/Q", [r[f"free{k}Chances"] for k in ("Knight", "Bishop", "Rook", "Queen")])
    print("endings:", r["endings"])


if __name__ == "__main__":
    main()
