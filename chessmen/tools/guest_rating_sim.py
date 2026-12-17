"""chessmen: guest strength estimate, simulation (TASK #026 phase 2B, docs/GUEST_PERSONALIZATION.md).

One hidden estimate per anonymous visitor (start 300, bounds 100..3000), never shown. This file holds the
proposed formula (GuestRating) and a simulation of simulated visitors against the adaptive band rules, so the
formula can be judged before anything uses it. Run:  python -I guest_rating_sim.py [runs] > results.md

No randomness outside the seeded generator: the same command gives the same tables.
"""
import math
import random
import statistics
import sys

# ----------------------------------------------------------------------------- formula (proposal)

START, LOW, HIGH = 300.0, 100.0, 3000.0
PRIOR_WEIGHT = 1.0          # the start value counts like one complete game
PROVISIONAL_UNTIL = 3.0     # evidence weight after which the Elo-style phase begins
BAND_STRENGTH = {1: 200, 2: 400, 3: 650, 4: 950, 5: 1300}  # provisional challenge strength per band

# evidence weight per kind of result (a complete game = 1). Every puzzle result has the same weight: unequal
# weights per outcome bias the estimate (first version: a true 300 visitor drifted to 480). A puzzle counts as
# solved only when the first move was right (as puzzle ratings usually do); a later solve or giving up is a miss.
# Its small weight is why "a wrong first move is not a lost game": a miss moves the estimate a fifth as much.
W_PUZZLE = 0.2
W_PUZZLE_FIRST_TRY = W_PUZZLE_RETRIES = W_PUZZLE_GAVE_UP = W_PUZZLE
W_GAME = 1.0                # complete game against a calibrated opponent (not used for guests in the MVP)

MAX_STEP = 50.0             # Elo phase: largest change from one result
CEILING_ABOVE = 600.0       # a win never lifts the estimate above challenge + 600


class GuestRating:
    """State kept server-side: value, total evidence weight, puzzles already counted (ids)."""

    def __init__(self):
        self.value = START
        self.weight = 0.0
        self.sum = 0.0          # provisional: weighted sum of performances
        self.counted = set()    # puzzles that already gave evidence (a repeat gives none)
        self.seen_events = set()

    @property
    def provisional(self):
        return self.weight < PROVISIONAL_UNTIL

    def record(self, event_id, puzzle_id, strength, score, weight):
        """score 1 win / 0.5 draw / 0 loss. Idempotent per event_id; a puzzle counts once per visitor."""
        if event_id in self.seen_events:
            return False
        self.seen_events.add(event_id)
        if puzzle_id is not None:
            if puzzle_id in self.counted:
                return False
            self.counted.add(puzzle_id)
        if self.provisional:
            perf = strength + 400.0 * (2 * score - 1)          # win +400, draw 0, loss -400
            self.sum += weight * perf
            self.weight += weight
            self.value = (PRIOR_WEIGHT * START + self.sum) / (PRIOR_WEIGHT + self.weight)
        else:
            expected = 1.0 / (1.0 + 10 ** ((strength - self.value) / 400.0))
            k = max(16.0, 64.0 / (1.0 + (self.weight - PROVISIONAL_UNTIL) / 10.0))  # less sensitive with evidence
            step = max(-MAX_STEP, min(MAX_STEP, k * (weight / W_PUZZLE) * (score - expected)))
            if step > 0:
                step = max(0.0, min(step, strength + CEILING_ABOVE - self.value))
            self.value += step
            self.weight += weight
        self.value = max(LOW, min(HIGH, self.value))
        return True


# ----------------------------------------------------------------------------- adaptive bands (MVP rules)

class Bands:
    """Recent performance moves the band; the estimate only sets the starting band of a returning visitor."""

    def __init__(self, cap=3):
        self.band, self.cap, self.streak, self.struggles = 1, cap, 0, 0

    def after(self, first_try, gave_up):
        if first_try:
            self.streak += 1
            self.struggles = 0
            if self.streak >= 2 and self.band < self.cap:
                self.band, self.streak = self.band + 1, 0
        else:
            self.streak = 0
            self.struggles += 1
            if gave_up or self.struggles >= 2:
                self.band, self.struggles = max(1, self.band - 1), 0

    @staticmethod
    def start_for(estimate, cap=3):
        # a returning visitor starts one band below what the estimate suggests ("comfortable puzzle")
        b = 1 if estimate < 450 else 2 if estimate < 700 else 3
        return max(1, min(cap, b - 1))


# ----------------------------------------------------------------------------- simulated visitors

def p_first_try(true, strength):
    return 1.0 / (1.0 + 10 ** ((strength - true) / 400.0))


def puzzle(rng, true, band):
    """(first_try, solved, gave_up) for one puzzle of the band."""
    d = BAND_STRENGTH[band]
    if rng.random() < p_first_try(true, d):
        return True, True, False
    for _ in range(2):  # two more tries before the "easier" offer
        if rng.random() < p_first_try(true, d) * 0.8:
            return False, True, False
    return False, False, True


def run(rng, truth_at, n, rating=None, bands=None, repeat_same=False):
    rating = rating or GuestRating()
    bands = bands or Bands()
    pid = rng.randrange(10 ** 9)
    trace = []
    for i in range(n):
        true = truth_at(i)
        band = bands.band
        if not repeat_same:
            pid = rng.randrange(10 ** 9)
        first, solved, gave_up = puzzle(rng, true, band)
        if first:
            rating.record(("e", pid, i), pid, BAND_STRENGTH[band], 1.0, W_PUZZLE_FIRST_TRY)
        elif solved:
            rating.record(("e", pid, i), pid, BAND_STRENGTH[band], 0.0, W_PUZZLE_RETRIES)
        else:
            rating.record(("e", pid, i), pid, BAND_STRENGTH[band], 0.0, W_PUZZLE_GAVE_UP)
        bands.after(first, gave_up)
        trace.append((rating.value, bands.band))
    return rating, bands, trace


PROFILES = {
    "Complete beginner (true 150)": lambda i: 150,
    "Beginner as assumed (true 300)": lambda i: 300,
    "Improving beginner (200 -> 900 over 80)": lambda i: 200 + 700 * min(1.0, i / 80),
    "Intermediate (true 1200)": lambda i: 1200,
    "Experienced (true 2000)": lambda i: 2000,
    "Repeatedly failing (true 0)": lambda i: 0,
}
CHECKPOINTS = (1, 3, 5, 10, 20, 40, 80)


def pct(xs, p):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, max(0, int(round(p / 100 * (len(xs) - 1)))))]


def main():
    runs = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
    rng = random.Random(20261217)
    print("# Guest strength estimate: simulation results\n")
    print(f"{runs} simulated visitors per profile, seed 20261217. Estimate after N puzzles: median "
          "(10th–90th percentile); band = median band of the next puzzle. Puzzles only (games are recorded, "
          "not rated, in the MVP). Bands capped at 3 for guests.\n")
    print("| Profile | " + " | ".join(f"N={c}" for c in CHECKPOINTS) + " | band at 80 |")
    print("|---|" + "---|" * (len(CHECKPOINTS) + 1))
    for name, truth in PROFILES.items():
        traces = [run(rng, truth, max(CHECKPOINTS))[2] for _ in range(runs)]
        cells = []
        for c in CHECKPOINTS:
            vals = [t[c - 1][0] for t in traces]
            cells.append(f"{statistics.median(vals):.0f} ({pct(vals, 10):.0f}–{pct(vals, 90):.0f})")
        bands = [t[-1][1] for t in traces]
        print(f"| {name} | " + " | ".join(cells) + f" | {statistics.median(bands):.0f} |")

    print("\n## Abuse and edge cases\n")
    # same puzzle solved again and again (refresh, back button)
    r, _, tr = run(rng, lambda i: 300, 50, repeat_same=True)
    print(f"- **Same puzzle solved 50 times:** estimate {START:.0f} -> {tr[0][0]:.0f} after the first, "
          f"{tr[-1][0]:.0f} after 50 (only the first counts).")
    # duplicate submissions of one event
    g = GuestRating()
    a = g.record("evt-1", 42, 200, 1.0, W_PUZZLE_FIRST_TRY)
    v1 = g.value
    b = g.record("evt-1", 42, 200, 1.0, W_PUZZLE_FIRST_TRY)
    print(f"- **Duplicate submission:** first accepted={a}, value {v1:.0f}; second accepted={b}, value {g.value:.0f}.")
    # refreshing / leaving without a move: no event at all
    print("- **Refresh, navigation, leaving before the first move (or after a right first move of a longer puzzle):** no event, estimate unchanged (by rule). The first wrong move is the miss; three wrong moves only bring the “easier” offer.")
    # band-1 farming: an expert solving only band 1
    g = GuestRating()
    for i in range(400):
        g.record(("f", i), i, BAND_STRENGTH[1], 1.0, W_PUZZLE_FIRST_TRY)
    print(f"- **400 different band 1 puzzles, all first try:** estimate {g.value:.0f} "
          f"(ceiling band 1 + {CEILING_ABOVE:.0f} = {BAND_STRENGTH[1] + CEILING_ABOVE:.0f}).")
    # puzzle at band 3 only, perfect
    g = GuestRating()
    for i in range(400):
        g.record(("g", i), i, BAND_STRENGTH[3], 1.0, W_PUZZLE_FIRST_TRY)
    print(f"- **400 different band 3 puzzles, all first try:** estimate {g.value:.0f} "
          f"(guests cannot be measured above about {BAND_STRENGTH[3] + CEILING_ABOVE:.0f} from puzzles alone).")
    # returning visitor: 20 puzzles, leave, come back
    r, b, tr = run(rng, lambda i: 700, 20)
    start = Bands.start_for(r.value)
    print(f"- **Returning visitor (true 700):** after 20 puzzles estimate {r.value:.0f}, band {b.band}; "
          f"next visit starts at band {start} (one below the estimate's band), then the usual rules.")
    # cleared cookies
    print(f"- **Cookies cleared / persistence declined:** a new profile, estimate {START:.0f}, band 1.")
    # a wrong first move vs a lost game
    g1, g2 = GuestRating(), GuestRating()
    g1.record("w", 7, BAND_STRENGTH[1], 0.0, W_PUZZLE_RETRIES)
    g2.record("l", None, 300, 0.0, W_GAME)
    print(f"- **Wrong first move then solved (band 1)** moves 300 -> {g1.value:.0f}; "
          f"**a lost game against a 300 opponent** would move 300 -> {g2.value:.0f}.")


if __name__ == "__main__":
    main()
