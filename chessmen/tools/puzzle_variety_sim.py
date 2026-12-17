#!/usr/bin/env python3
"""TASK #026 phase 2C: puzzle variety for guests, old against new selection (simulation, no server).

Input: a features file made from the First Mates CSV and the database tags (one JSON list, fields apiId, fen, side,
pattern, sub, piece, band, pieces, checks, mates, hanging, capture, zone, direction, adjacent, shape, tags).
It models lila's guest rules (ChessmenGuest.pickFor and Bands.after) and tbase's pick (CompositionStore.PickGuest):
  - offer 1: starter=first (old and new: a starter tagged rook-edge, the exceptionally easy first card);
  - offers 2-5: starter=yes (old: tag "starter", 39 rook mates; new: tag "starter2", the wider beginner set);
  - later: the visitor's band (up after 2 first-try successes, cap 3; down after 2 misses), then lower bands, then
    higher ones; the last 30 puzzles are avoided unless nothing else is left.
New: among the fresh candidates the pick takes the lowest variety penalty (section VARIETY), at random among equals.

Usage: python -I puzzle_variety_sim.py <features.json> <out.md> [<gallery.html>] [--sessions 10000] [--seed 1]
"""
from __future__ import annotations

import argparse
import collections
import html
import json
import random
import statistics
import time

# ---------------------------------------------------------------- the new starter set (tag starter2)


def beginner_friendly(o: dict) -> bool:
    """Band 1, at most 3 checks that do not mate, nothing of the attacker's hanging, no capture, few pieces (a back
    rank behind its pawn wall counts as simple). The 39 old starters stay in the set."""
    if o["band"] != 1:
        return False
    if "starter" in o["tags"]:
        return True
    return (o["checks"] - o["mates"] <= 3 and o["hanging"] == 0 and not o["capture"]
            and (o["pieces"] <= 5 or o["sub"] == "back-rank"))


# ---------------------------------------------------------------- VARIETY (the same rules as tbase)

W_SAME_KIND = 8      # same pattern and mating piece as the last puzzle
W_SAME_SHAPE = 6     # same shape (pattern, piece, king zone, move direction, near/far) as one of the last 5
W_PIECE_3 = 4        # a third puzzle in a row with the same mating piece
W_SIDE_3 = 2         # a third puzzle in a row with the same side to move
W_PATTERN_SEEN = 1   # within the first five: a pattern already shown (prefer new patterns)


def penalty(c: dict, hist: list[dict]) -> int:
    """hist: the shown puzzles, newest first."""
    p = 0
    if hist:
        last = hist[0]
        if c["sub"] == last["sub"] and c["piece"] == last["piece"]:
            p += W_SAME_KIND
        if any(c["shape"] == h["shape"] for h in hist[:5]):
            p += W_SAME_SHAPE
        if len(hist) >= 2:
            if c["piece"] == hist[0]["piece"] == hist[1]["piece"]:
                p += W_PIECE_3
            if c["side"] == hist[0]["side"] == hist[1]["side"]:
                p += W_SIDE_3
        if len(hist) < 5 and any(c["sub"] == h["sub"] for h in hist):
            p += W_PATTERN_SEEN
    return p


class Selector:
    def __init__(self, rows: list[dict], new: bool, rnd: random.Random):
        self.rows, self.new, self.rnd = rows, new, rnd
        self.by_id = {r["apiId"]: r for r in rows}
        self.relaxed = 0
        self.picks = 0

    def pick(self, candidates: list[dict], recent: list[int]) -> dict | None:
        if not candidates:
            return None
        self.picks += 1
        avoid = set(recent)
        fresh = [c for c in candidates if c["apiId"] not in avoid]
        if not fresh:
            # all seen: the one seen longest ago
            return max(candidates, key=lambda c: recent.index(c["apiId"]) if c["apiId"] in recent else -1)
        if not self.new:
            return self.rnd.choice(fresh)
        hist = [self.by_id[i] for i in recent if i in self.by_id]
        scored = [(penalty(c, hist), c) for c in fresh]
        best = min(s for s, _ in scored)
        if best > 0:
            self.relaxed += 1
        return self.rnd.choice([c for s, c in scored if s == best])

    def guest_pick(self, band: int, starter: str | None, recent: list[int]) -> dict | None:
        pool = self.rows
        if starter in ("first", "yes"):
            tag = "starter2" if (self.new and starter == "yes") else "starter"
            cand = [r for r in pool if tag in r["tags"] and (starter == "yes" or "rook-edge" in r["tags"])]
            s = self.pick(cand, recent)
            if s:
                return s
            band = 1
        order = [band] + list(range(band - 1, 0, -1)) + list(range(band + 1, 6))
        for b in order:
            r = self.pick([x for x in pool if x["band"] == b], recent)
            if r:
                return r
        return None


# ---------------------------------------------------------------- visitors

KINDS = {  # first-try success chance by band (1, 2, 3+)
    "beginner": (0.55, 0.35, 0.25),
    "improving": (0.70, 0.55, 0.40),
    "intermediate": (0.85, 0.75, 0.65),
    "experienced": (0.97, 0.94, 0.90),
    "failing": (0.15, 0.08, 0.05),
}
MIX = [("beginner", 0.35), ("improving", 0.2), ("intermediate", 0.2), ("experienced", 0.15), ("failing", 0.1)]


def session(sel: Selector, kind: str, rnd: random.Random, length: int, state: dict | None = None) -> tuple[list[dict], dict]:
    st = state or {"band": 1, "streak": 0, "struggles": 0, "offers": 0, "recent": []}
    shown = []
    for _ in range(length):
        starter = "first" if st["offers"] == 0 else "yes" if st["offers"] < 5 else None
        p = sel.guest_pick(st["band"], starter, st["recent"])
        if p is None:
            break
        shown.append(p)
        distinct = p["apiId"] not in st["recent"]
        st["recent"] = ([p["apiId"]] + [i for i in st["recent"] if i != p["apiId"]])[:30]
        st["offers"] += 1 if distinct else 0
        chance = KINDS[kind][min(p["band"], 3) - 1]
        ok = rnd.random() < chance
        b, s, g = st["band"], st["streak"], st["struggles"]
        if ok:
            st["band"], st["streak"], st["struggles"] = ((b + 1, 0, 0) if s + 1 >= 2 and b < 3 else (b, s + 1, 0))
        else:
            st["band"], st["streak"], st["struggles"] = (((max(1, b - 1)), 0, 0) if g + 1 >= 2 else (b, 0, g + 1))
    return shown, st


def run(rows: list[dict], new: bool, n: int, seed: int) -> dict:
    rnd = random.Random(seed)
    sel = Selector(rows, new, random.Random(seed + 1))
    res = collections.defaultdict(list)
    t0 = time.perf_counter()
    for i in range(n):
        kind = rnd.choices([k for k, _ in MIX], [w for _, w in MIX])[0]
        returning = rnd.random() < 0.2
        length = rnd.randint(5, 15)
        shown, st = session(sel, kind, rnd, length)
        if returning:  # a second visit later: same memory, band one lower at most ("comfortable" start)
            st["band"] = max(1, st["band"] - 1)
            more, _ = session(sel, kind, rnd, rnd.randint(3, 10), st)
            res["returning"].append(more)
        res["sessions"].append(shown)
        res["kinds"].append(kind)
    res["seconds"] = time.perf_counter() - t0
    res["picks"] = sel.picks
    res["relaxed"] = sel.relaxed
    return res


# ---------------------------------------------------------------- measures


def pct(a: int, b: int) -> str:
    return f"{100 * a / b:.1f}%" if b else "-"


def measures(res: dict) -> dict:
    s = res["sessions"]
    first = collections.Counter(x[0]["sub"] for x in s if x)
    five = [x[:5] for x in s if len(x) >= 5]
    distinct5 = collections.Counter(len({p["sub"] for p in f}) for f in five)
    pairs = same_kind = same_shape = 0
    piece3 = side3 = triples = 0
    for x in s + res["returning"]:
        for a, b in zip(x, x[1:]):
            pairs += 1
            same_kind += a["sub"] == b["sub"]
            same_shape += a["shape"] == b["shape"]
        for a, b, c in zip(x, x[1:], x[2:]):
            triples += 1
            piece3 += a["piece"] == b["piece"] == c["piece"]
            side3 += a["side"] == b["side"] == c["side"]
    allp = [p for x in s for p in x]
    allp5 = [p for f in five for p in f]
    return {
        "first": first, "distinct5": distinct5, "five": len(five),
        "same_kind": pct(same_kind, pairs), "same_shape": pct(same_shape, pairs),
        "piece3": pct(piece3, triples), "side3": pct(side3, triples),
        "piece": collections.Counter(p["piece"] for p in allp), "piece5": collections.Counter(p["piece"] for p in allp5),
        "side": collections.Counter(p["side"] for p in allp), "band": collections.Counter(p["band"] for p in allp),
        "relaxed": pct(res["relaxed"], res["picks"]), "picks": res["picks"],
        "us_per_pick": 1e6 * res["seconds"] / max(1, res["picks"]),
        "at3": pct(sum(v for k, v in distinct5.items() if k >= 3), len(five)),
    }


def table_counter(title: str, old: collections.Counter, new: collections.Counter) -> list[str]:
    keys = sorted(set(old) | set(new), key=lambda k: -(old.get(k, 0) + new.get(k, 0)))
    to, tn = sum(old.values()), sum(new.values())
    out = [f"| {title} | Old | New |", "|---|---|---|"]
    out += [f"| {k} | {pct(old.get(k, 0), to)} | {pct(new.get(k, 0), tn)} |" for k in keys]
    return out


# ---------------------------------------------------------------- gallery

GLYPH = {"K": "♔", "Q": "♕", "R": "♖", "B": "♗", "N": "♘", "P": "♙",
         "k": "♚", "q": "♛", "r": "♜", "b": "♝", "n": "♞", "p": "♟"}


def board_html(fen: str, black_view: bool) -> str:
    rows = fen.split()[0].split("/")
    grid = []
    for r in rows:
        line = []
        for ch in r:
            line += [""] * int(ch) if ch.isdigit() else [ch]
        grid.append(line)
    ranks = range(8) if not black_view else range(7, -1, -1)
    files = range(8) if not black_view else range(7, -1, -1)
    cells = []
    for ri in ranks:
        for fi in files:
            ch = grid[ri][fi]
            dark = (ri + fi) % 2 == 1
            cls = "d" if dark else "l"
            col = "w" if ch.isupper() else "b"
            cells.append(f'<span class="{cls} {col}">{GLYPH.get(ch, "")}</span>')
    return '<div class="bd">' + "".join(cells) + "</div>"


def gallery(seqs: list[tuple[str, list[dict]]], path: str) -> None:
    parts = ["""<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><title>First five puzzles, TASK #026 phase 2C</title>
<style>body{font:14px system-ui,sans-serif;background:#161a1d;color:#e6e6e6;margin:24px}h1{font-size:20px}
.seq{margin:18px 0;padding:12px;background:#1f2428;border-radius:8px}.seq h2{font-size:14px;margin:0 0 8px;color:#9ad}
.row{display:flex;gap:14px;flex-wrap:wrap}.p{width:176px}.bd{display:grid;grid-template-columns:repeat(8,22px);border:1px solid #444}
.bd span{width:22px;height:22px;display:flex;align-items:center;justify-content:center;font-size:18px;line-height:1}
.l{background:#eeeed2}.d{background:#769656}.w{color:#fff;text-shadow:0 0 2px #000,0 0 1px #000}.b{color:#000}
.cap{font-size:12px;margin-top:4px;color:#bbb}.cap b{color:#fff}</style></head><body>
<h1>First five puzzles of simulated new visitors (new selection, TASK #026 phase 2C)</h1>
<p>Each row is one visitor: puzzles 1 to 5 in order, board seen from the side to move. Below each board: number, side to move, pattern, mating piece. No solutions are shown.</p>"""]
    for title, seq in seqs:
        parts.append(f'<div class="seq"><h2>{html.escape(title)}</h2><div class="row">')
        for i, p in enumerate(seq, 1):
            parts.append(f'<div class="p">{board_html(p["fen"], p["side"] == "black")}<div class="cap"><b>{i}.</b> '
                         f'{p["apiId"]} · {p["side"]} to move<br>{html.escape(p["sub"])} · {p["piece"]} · {p["pieces"]} pieces</div></div>')
        parts.append("</div></div>")
    parts.append("</body></html>")
    open(path, "w", encoding="utf-8").write("".join(parts))


# ---------------------------------------------------------------- main


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("features")
    ap.add_argument("out")
    ap.add_argument("gallery", nargs="?")
    ap.add_argument("--sessions", type=int, default=10000)
    ap.add_argument("--seed", type=int, default=20261217)
    a = ap.parse_args()
    rows = json.load(open(a.features, encoding="utf-8"))
    for r in rows:
        if beginner_friendly(r):
            r["tags"] = list(r["tags"]) + ["starter2"]
    starter2 = [r for r in rows if "starter2" in r["tags"]]
    old, new = run(rows, False, a.sessions, a.seed), run(rows, True, a.sessions, a.seed)
    mo, mn = measures(old), measures(new)
    L = [f"# Puzzle variety simulation (TASK #026 phase 2C)", "",
         f"{a.sessions} guest sessions per algorithm (5-15 puzzles each; 20% come back for 3-10 more), seed {a.seed}, "
         f"same visitors for both. Visitor mix: " + ", ".join(f"{k} {int(w * 100)}%" for k, w in MIX) + ".",
         f"Pool: {len(rows)} First Mates (band 1: {sum(r['band'] == 1 for r in rows)}, band 2: {sum(r['band'] == 2 for r in rows)}). "
         f"Old starters (tag starter): {sum('starter' in r['tags'] for r in rows)}. New starters (tag starter2): {len(starter2)}.", "",
         "## Summary", "", "| Measure | Old | New |", "|---|---|---|",
         f"| First five with at least 3 different patterns | {mo['at3']} | {mn['at3']} |",
         f"| Next puzzle with the same pattern as the last | {mo['same_kind']} | {mn['same_kind']} |",
         f"| Next puzzle with the same shape as the last | {mo['same_shape']} | {mn['same_shape']} |",
         f"| Three in a row with the same mating piece | {mo['piece3']} | {mn['piece3']} |",
         f"| Three in a row with the same side to move | {mo['side3']} | {mn['side3']} |",
         f"| Picks where a variety preference had to be relaxed | - | {mn['relaxed']} |",
         f"| Time per pick (Python, {mo['picks']} / {mn['picks']} picks) | {mo['us_per_pick']:.0f} µs | {mn['us_per_pick']:.0f} µs |", ""]
    L += ["## Distinct patterns in the first five", ""]
    L += table_counter("Distinct patterns", mo["distinct5"], mn["distinct5"]) + [""]
    L += ["## First puzzle pattern", ""] + table_counter("Pattern", mo["first"], mn["first"]) + [""]
    L += ["## Mating piece (first five puzzles)", ""] + table_counter("Piece", mo["piece5"], mn["piece5"]) + [""]
    L += ["## Mating piece (all puzzles)", ""] + table_counter("Piece", mo["piece"], mn["piece"]) + [""]
    L += ["## Side to move (all puzzles)", ""] + table_counter("Side", mo["side"], mn["side"]) + [""]
    L += ["## Difficulty band (all puzzles)", ""] + table_counter("Band", mo["band"], mn["band"]) + [""]
    L += ["## New starter set (starter2)", "", "| Pattern | Piece | Count |", "|---|---|---|"]
    for (s, p), n in collections.Counter((r["sub"], r["piece"]) for r in starter2).most_common():
        L.append(f"| {s} | {p} | {n} |")
    open(a.out, "w", encoding="utf-8").write("\n".join(L) + "\n")
    if a.gallery:
        rnd = random.Random(7)
        sel = Selector(rows, True, random.Random(8))
        seqs = []
        for i in range(24):
            kind = ["beginner", "improving", "intermediate", "experienced", "failing", "beginner"][i % 6]
            shown, _ = session(sel, kind, rnd, 5)
            seqs.append((f"Visitor {i + 1} ({kind})", shown))
        gallery(seqs, a.gallery)
    print("\n".join(L[:16]))


if __name__ == "__main__":
    main()
