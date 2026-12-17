"""chessmen: shadow calibration of puzzle difficulty, joint simulation (TASK #026 phase 2B milestone 2,
docs/GUEST_PERSONALIZATION.md section 9).

Each puzzle is treated like an opponent with its own hidden difficulty. The live guest estimate keeps using the
seeded band strengths (guest_rating_sim.py); this file compares two ways of learning the puzzles' real difficulty
from first attempts, before anything is switched on:

  online  Glicko-1 step per attempt: the puzzle moves less when the visitor's own estimate is uncertain (a new
          visitor and a new puzzle never both take a full step), and less as the puzzle's own uncertainty shrinks.
  batch   a nightly fit of the whole attempt log (Rasch / Elo maximum a posteriori): visitors' abilities and puzzles'
          difficulties together, priors N(300, 400) for visitors and N(seed, 200) for puzzles. Order-free, so the
          adaptive delivery (strong visitors see harder puzzles) does not bias it: the model already knows who
          attempted what.

Simulated world: puzzles have a true difficulty = their band's seeded strength + noise (sd 150), visitors a true
ability from a beginner-heavy mix, success = Elo logistic. Visitors get puzzles by the live band rules.
Run:  python -I -X utf8 puzzle_calibration_sim.py [visitors] > results.md   (seeded: same command, same tables)
"""
import math
import os
import random
import statistics
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # our own folder only (python -I drops it)
from guest_rating_sim import BAND_STRENGTH, W_PUZZLE, Bands, GuestRating  # noqa: E402

Q = math.log(10) / 400.0


def p_success(ability, difficulty):
    return 1.0 / (1.0 + 10 ** ((difficulty - ability) / 400.0))


# ----------------------------------------------------------------------------- simulated world

def make_world(rng, sizes=None):
    sizes = sizes or {1: 180, 2: 147, 3: 120}
    puzzles = []
    for band, n in sizes.items():
        for _ in range(n):
            puzzles.append({"id": len(puzzles), "band": band, "seed": BAND_STRENGTH[band],
                            "true": BAND_STRENGTH[band] + rng.gauss(0, 150)})
    return puzzles


def true_ability(rng):
    r = rng.random()
    if r < 0.6:
        a = rng.gauss(250, 120)
    elif r < 0.9:
        a = rng.gauss(600, 200)
    else:
        a = rng.gauss(1200, 300)
    return max(0.0, min(2500.0, a))


def simulate(rng, puzzles, visitors, saboteurs=0.0):
    """The attempt log, in time order: (visitor, puzzle, success, visitor estimate before, rated results before)."""
    by_band = {b: [p for p in puzzles if p["band"] == b] for b in (1, 2, 3)}
    log, truth = [], {}
    order = []
    for v in range(visitors):
        n = max(1, int(rng.expovariate(1 / 12.0)))  # most visitors do a few puzzles, some many
        order += [v] * min(n, 60)
        truth[v] = ("saboteur", 0.0) if rng.random() < saboteurs else ("normal", true_ability(rng))
    rng.shuffle(order)  # visitors interleave in time
    state = {v: (GuestRating(), Bands(), set()) for v in truth}
    for v in order:
        rating, bands, seen = state[v]
        pool = [p for p in by_band[bands.band] if p["id"] not in seen] or by_band[bands.band]
        pz = rng.choice(pool)
        seen.add(pz["id"])
        kind, ability = truth[v]
        success = False if kind == "saboteur" else rng.random() < p_success(ability, pz["true"])
        n_before = int(round(rating.weight / W_PUZZLE))
        log.append((v, pz["id"], success, rating.value, n_before))
        rating.record(("e", pz["id"]), pz["id"], BAND_STRENGTH[pz["band"]], 1.0 if success else 0.0, W_PUZZLE)
        bands.after(success, False)
    return log, truth


# ----------------------------------------------------------------------------- online shadow (Glicko-1)

def visitor_rd(n_rated):
    return max(80.0, 350.0 / math.sqrt(1.0 + n_rated))


def online(puzzles, log, rd0=200.0, rd_floor=40.0):
    r = {p["id"]: float(p["seed"]) for p in puzzles}
    rd = {p["id"]: rd0 for p in puzzles}
    for _, pid, success, est, n in log:
        rdv = visitor_rd(n)
        g = 1.0 / math.sqrt(1.0 + 3 * Q * Q * rdv * rdv / math.pi ** 2)
        e = 1.0 / (1.0 + 10 ** (-g * (r[pid] - est) / 400.0))  # the puzzle "wins" when the visitor misses
        s = 0.0 if success else 1.0
        d2 = 1.0 / (Q * Q * g * g * e * (1 - e))
        denom = 1.0 / rd[pid] ** 2 + 1.0 / d2
        r[pid] += Q / denom * g * (s - e)
        rd[pid] = max(rd_floor, math.sqrt(1.0 / denom))
    return r, rd


# ----------------------------------------------------------------------------- batch fit (Rasch MAP)

def batch(puzzles, log, iterations=30, visitor_prior=(300.0, 400.0), puzzle_sd=200.0):
    diff = {p["id"]: float(p["seed"]) for p in puzzles}
    seed = dict(diff)
    by_v, by_p = {}, {}
    for v, pid, success, _, _ in log:
        by_v.setdefault(v, []).append((pid, success))
        by_p.setdefault(pid, []).append((v, success))
    abil = {v: visitor_prior[0] for v in by_v}
    s = 400.0 / math.log(10)  # Elo scale

    def newton(x, mu, sd, items, sign):
        # maximise log-likelihood + log prior for one parameter, the others fixed
        for _ in range(3):
            grad = -(x - mu) / sd ** 2
            hess = -1.0 / sd ** 2
            for other, success in items:
                # p: the chance that this side "wins" (visitor: solves; puzzle: is missed)
                p = 1.0 / (1.0 + math.exp(-(x - other) / s))
                y = 1.0 if (success if sign > 0 else not success) else 0.0
                grad += (y - p) / s
                hess -= p * (1 - p) / s ** 2
            x -= grad / hess
        return x

    for _ in range(iterations):
        for v, items in by_v.items():
            abil[v] = newton(abil[v], visitor_prior[0], visitor_prior[1], [(diff[p], ok) for p, ok in items], +1)
        for pid, items in by_p.items():
            diff[pid] = newton(diff[pid], seed[pid], puzzle_sd, [(abil[v], ok) for v, ok in items], -1)
    return diff


# ----------------------------------------------------------------------------- report

def metrics(puzzles, est, attempts, min_attempts):
    sel = [p for p in puzzles if attempts.get(p["id"], 0) >= min_attempts]
    if not sel:
        return None
    err = [est[p["id"]] - p["true"] for p in sel]
    rmse = math.sqrt(sum(e * e for e in err) / len(err))
    return len(sel), rmse, statistics.mean(err)


def spearman(a, b):
    def ranks(x):
        order = sorted(range(len(x)), key=lambda i: x[i])
        r = [0] * len(x)
        for k, i in enumerate(order):
            r[i] = k
        return r
    ra, rb = ranks(a), ranks(b)
    n = len(a)
    return 1 - 6 * sum((x - y) ** 2 for x, y in zip(ra, rb)) / (n * (n * n - 1))


def run(visitors, saboteurs, seed=26):
    rng = random.Random(seed)
    puzzles = make_world(rng)
    log, _ = simulate(rng, puzzles, visitors, saboteurs)
    attempts = {}
    for _, pid, _, _, _ in log:
        attempts[pid] = attempts.get(pid, 0) + 1
    seeds = {p["id"]: float(p["seed"]) for p in puzzles}
    on, rd = online(puzzles, log)
    ba = batch(puzzles, log)
    # anchoring: the scale is pinned to the seeds (the mean of the calibrated puzzles stays the mean of their seeds),
    # so visitors whose estimate trails their real strength cannot drag every puzzle down (or up) over time
    shift = statistics.mean(seeds.values()) - statistics.mean(on.values())
    an = {k: v + shift for k, v in on.items()}
    rows = []
    for k in (1, 10, 30, 100):
        row = [k]
        for name, est in (("seed", seeds), ("online", on), ("anchored", an), ("batch", ba)):
            m = metrics(puzzles, est, attempts, k)
            row.append(m)
        rows.append(row)
    within = [p for p in puzzles if attempts.get(p["id"], 0) >= 10]
    rank = {name: spearman([est[p["id"]] for p in within], [p["true"] for p in within])
            for name, est in (("online", on), ("anchored", an), ("batch", ba))}
    # within a band, the seed says nothing about order: how well each method orders band 1 alone
    b1 = [p for p in within if p["band"] == 1]
    rank_b1 = {name: spearman([est[p["id"]] for p in b1], [p["true"] for p in b1])
               for name, est in (("online", on), ("anchored", an), ("batch", ba))}
    return len(log), rows, rank, rank_b1, statistics.mean(rd.values())


def fmt(m):
    return "–" if m is None else f"{m[1]:.0f} ({m[2]:+.0f})"


def main():
    visitors = int(sys.argv[1]) if len(sys.argv) > 1 else 3000
    print("# Puzzle calibration, joint simulation\n")
    print(f"Seeded world (random seed 26): 447 puzzles (band 1: 180, band 2: 147, band 3: 120), true difficulty = "
          f"seeded band strength + noise (sd 150). Visitors from a beginner-heavy mix, puzzles by the live band rules.\n")
    print("Cells: RMSE against the true difficulty (mean error in brackets: + = rated too hard), for puzzles with at "
          "least k first attempts.\n")
    for v, sab in ((300, 0.0), (visitors, 0.0), (visitors, 0.05), (visitors * 3, 0.0)):
        n, rows, rank, rank_b1, mean_rd = run(v, sab)
        print(f"## {v} visitors, {int(sab * 100)}% always failing on purpose: {n} first attempts\n")
        print("| k | puzzles | seed only | online (Glicko) | online, anchored | batch (Rasch MAP) |")
        print("|---|---|---|---|---|---|")
        for k, s, o, a, b in rows:
            cnt = s[0] if s else 0
            print(f"| {k} | {cnt} | {fmt(s)} | {fmt(o)} | {fmt(a)} | {fmt(b)} |")
        print(f"\nRank correlation with the truth (puzzles with 10+ attempts): online {rank['online']:.2f}, "
              f"batch {rank['batch']:.2f}; inside band 1 only (the seed cannot order these): online "
              f"{rank_b1['online']:.2f}, batch {rank_b1['batch']:.2f}. Mean online uncertainty (RD) at the end: "
              f"{mean_rd:.0f}.\n")


if __name__ == "__main__":
    main()
