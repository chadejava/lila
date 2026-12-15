#!/usr/bin/env python3
"""chess.men: capacity benchmark for Chess Intelligence opponents in Quick Pairing (TASK #011 phase 2).

Reproduces lila's engine pool (lila.fishnet.ChessmenEnginePool) outside lila, with the same settings:
N Stockfish processes, 1 thread each, Hash, MultiPV 10, search time per speed, one bounded queue. It plays
G simulated AI games at once, each with a real clock: the "human" moves after a human-like pause (its moves
come from a separate helper engine at depth 1, not counted), then the AI move waits in the queue, is searched,
and the AI's thinking time is waited without an engine, like lila does. The AI's clock pays queue + search +
the rest of the thinking time, minus nothing: an AI clock that runs out because of queue waiting is an
"unintended clock loss".

While it runs it measures CPU (whole machine and the pool processes), the pool's memory, searches per second,
queue length, queue and search latency (median, p95), and how fast lila still answers a page (impact on
normal human games). Standard library only (Python 3.9+); runs on Bima next to dev lila.

Usage (on Bima):
  python3 ai_capacity_bench.py --stockfish ~/lila-fork/stockfish/stockfish-19 --games 5,10,25,50,100 \
      --scenario mixed --minutes 3
  python3 ai_capacity_bench.py ... --scenario bullet       # Bullet-heavy: 70% 2+1, 20% 5+3, 10% 10+5
Options: --processes 2 --hash 16 --queue 16 --nice 5 --probe http://127.0.0.1:9663/ --seed 1
"""
import argparse
import queue
import random
import statistics
import subprocess
import threading
import time
import urllib.request

SEARCH_MS = {"bullet": 100, "blitz": 200, "rapid": 300, "classical": 300}
TC = {"2+1": ("bullet", 120, 1), "5+3": ("blitz", 300, 3), "10+5": ("rapid", 600, 5), "25+5": ("classical", 1500, 5)}
SCENARIOS = {
    "mixed": [("2+1", 25), ("5+3", 25), ("10+5", 25), ("25+5", 25)],
    "bullet": [("2+1", 70), ("5+3", 20), ("10+5", 10)],
}
# CI-1.1 rapid ranges (ms) and mix; scaled by speed: the AI's wanted thinking time before the clock budget
RANGES = [((1000, 4000), 15), ((400, 2000), 15), ((500, 3000), 5), ((2000, 7000), 6), ((3000, 10000), 24),
          ((8000, 20000), 20), ((15000, 30000), 3), ((1000, 6000), 12)]
MULT = {"bullet": 0.20, "blitz": 0.55, "rapid": 1.0, "classical": 1.8}
HUMAN_S = {"bullet": (0.8, 3), "blitz": (2, 9), "rapid": (4, 20), "classical": (8, 40)}


class Engine:
    def __init__(self, binary, hash_mb, nice):
        cmd = (["nice", "-n", str(nice)] if nice > 0 else []) + [binary]
        self.p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
        self.send("uci"); self.wait("uciok")
        for o in ("Threads value 1", f"Hash value {hash_mb}", "Ponder value false"):
            self.send("setoption name " + o)
        self.send("isready"); self.wait("readyok")

    def send(self, s):
        self.p.stdin.write(s + "\n"); self.p.stdin.flush()

    def wait(self, prefix):
        while True:
            line = self.p.stdout.readline()
            if not line:
                raise RuntimeError("engine died")
            if line.startswith(prefix):
                return line

    def search(self, moves, multipv, ms):
        self.send(f"setoption name MultiPV value {multipv}")
        self.send("position startpos" + (" moves " + " ".join(moves) if moves else ""))
        self.send(f"go movetime {ms}")
        pvs = {}
        while True:
            line = self.p.stdout.readline()
            if not line:
                raise RuntimeError("engine died")
            if line.startswith("bestmove"):
                break
            if " multipv " in line and " pv " in line:
                t = line.split()
                pvs[int(t[t.index("multipv") + 1])] = t[t.index("pv") + 1]
        return [pvs[k] for k in sorted(pvs)]

    def pid(self):
        return self.p.pid


class Pool:
    def __init__(self, a):
        self.q = queue.Queue(maxsize=a.queue)
        self.engines = [Engine(a.stockfish, a.hash, a.nice) for _ in range(a.processes)]
        self.lock = threading.Lock()
        self.queue_ms, self.search_ms, self.refused, self.done = [], [], 0, 0
        self.qlen = []
        for e in self.engines:
            threading.Thread(target=self.work, args=(e,), daemon=True).start()

    def work(self, e):
        while True:
            moves, ms, t0, box = self.q.get()
            t1 = time.time()
            try:
                box["lines"] = e.search(moves, 10, ms)
            except Exception as ex:  # noqa: BLE001
                box["error"] = str(ex)
            t2 = time.time()
            with self.lock:
                self.queue_ms.append((t1 - t0) * 1000)
                self.search_ms.append((t2 - t1) * 1000)
                self.done += 1
            box["ev"].set()

    def search(self, moves, ms):
        box = {"ev": threading.Event()}
        try:
            self.q.put_nowait((moves, ms, time.time(), box))
        except queue.Full:
            with self.lock:
                self.refused += 1
            return None
        box["ev"].wait()
        return box.get("lines")


def pick(weighted, rnd):
    total = sum(w for _, w in weighted)
    x = rnd.random() * total
    for v, w in weighted:
        x -= w
        if x < 0:
            return v
    return weighted[-1][0]


def thinking_ms(speed, remaining_ms, inc_ms, ply, rnd):
    lo, hi = pick(RANGES, rnd)
    ms = (lo + (hi - lo) * rnd.random() ** 1.6) * MULT[speed]
    moves_left = 35 if ply < 16 else 25
    budget = remaining_ms / moves_left + inc_ms * 0.8
    cap = min(budget * 2.5, remaining_ms * 0.12)
    if remaining_ms < 20000:
        cap = min(cap, budget)
    return max(150, min(ms, cap))


def game(pool, helper, helper_lock, tc_key, rnd, stats, stop):
    speed, limit, inc = TC[tc_key]
    ai_ms, moves, ply = limit * 1000.0, [], 0
    ai_white = rnd.random() < 0.5
    while not stop.is_set():
        human_turn = (ply % 2 == 0) != ai_white
        if human_turn:
            time.sleep(rnd.uniform(*HUMAN_S[speed]))
            with helper_lock:
                lines = helper.search(moves, 5, 5)
            if not lines:
                break
            moves.append(rnd.choice(lines))
        else:
            t0 = time.time()
            lines = pool.search(moves, SEARCH_MS[speed])
            if lines is None:
                stats["refused_moves"] += 1
                time.sleep(1)  # lila tries again after a moment
                continue
            if not lines:
                break
            used = (time.time() - t0) * 1000
            think = thinking_ms(speed, ai_ms, inc * 1000, ply, rnd)
            wait = max(0.0, think - used)
            time.sleep(wait / 1000)
            ai_ms -= used + wait
            if ai_ms <= 0:
                stats["clock_losses"] += 1
                if used > think:
                    stats["queue_clock_losses"] += 1
                break
            ai_ms += inc * 1000
            stats["ai_moves"] += 1
            moves.append(lines[min(len(lines) - 1, int(rnd.random() ** 2 * 3))])
        ply += 1
        if ply > 160:
            break
    stats["games_done"] += 1


def cpu_times():
    with open("/proc/stat") as f:
        v = [int(x) for x in f.readline().split()[1:]]
    return sum(v), v[3] + v[4]


def proc_ticks(pid):
    try:
        with open(f"/proc/{pid}/stat") as f:
            t = f.read().split(")")[1].split()
        return int(t[11]) + int(t[12])
    except OSError:
        return 0


def rss_mb(pid):
    try:
        with open(f"/proc/{pid}/status") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    return int(line.split()[1]) / 1024
    except OSError:
        pass
    return 0


def pct(xs, p):
    if not xs:
        return 0
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(len(xs) * p))]


def probe(url):
    t0 = time.time()
    try:
        urllib.request.urlopen(url, timeout=10).read()
        return (time.time() - t0) * 1000
    except Exception:  # noqa: BLE001
        return None


def run(a, n_games):
    rnd = random.Random(a.seed + n_games)
    pool = Pool(a)
    helper = Engine(a.stockfish, 16, a.nice)
    helper_lock = threading.Lock()
    stats = {"ai_moves": 0, "clock_losses": 0, "queue_clock_losses": 0, "refused_moves": 0, "games_done": 0}
    stop = threading.Event()
    base = [x for x in (probe(a.probe) for _ in range(5)) if x]
    threads = []
    end = time.time() + a.minutes * 60

    def keep_games():
        # keep n_games running: a finished game is replaced by a new one, like new players arriving
        while time.time() < end:
            threads[:] = [t for t in threads if t.is_alive()]
            while len(threads) < n_games:
                tc = pick(SCENARIOS[a.scenario], rnd)
                t = threading.Thread(target=game, args=(pool, helper, helper_lock, tc, random.Random(rnd.random()),
                                                        stats, stop), daemon=True)
                t.start()
                threads.append(t)
            time.sleep(0.5)

    filler = threading.Thread(target=keep_games, daemon=True)
    filler.start()
    pids = [e.pid() for e in pool.engines]
    c0, i0 = cpu_times()
    p0 = sum(proc_ticks(p) for p in pids)
    t_start = time.time()
    probes, mem = [], []
    while time.time() < end:
        time.sleep(2)
        pool.qlen.append(pool.q.qsize())
        mem.append(sum(rss_mb(p) for p in pids))
        x = probe(a.probe)
        if x:
            probes.append(x)
    stop.set()
    c1, i1 = cpu_times()
    p1 = sum(proc_ticks(p) for p in pids)
    secs = time.time() - t_start
    hz = 100
    cores = len([1 for line in open("/proc/stat") if line.startswith("cpu") and line[3].isdigit()])
    machine = 100.0 * (1 - (i1 - i0) / max(1, c1 - c0))
    pool_cores = (p1 - p0) / hz / secs
    for e in pool.engines + [helper]:
        e.p.kill()
    return {
        "games": n_games, "scenario": a.scenario, "seconds": round(secs),
        "ai_moves": stats["ai_moves"], "searches_per_s": round(pool.done / secs, 2),
        "cpu_machine_pct": round(machine, 1), "cpu_pool_cores": round(pool_cores, 2), "cores": cores,
        "pool_rss_mb": round(max(mem) if mem else 0), "queue_len_avg": round(statistics.mean(pool.qlen), 2) if pool.qlen else 0,
        "queue_len_max": max(pool.qlen) if pool.qlen else 0,
        "queue_ms_p50": round(pct(pool.queue_ms, 0.5)), "queue_ms_p95": round(pct(pool.queue_ms, 0.95)),
        "search_ms_p50": round(pct(pool.search_ms, 0.5)), "search_ms_p95": round(pct(pool.search_ms, 0.95)),
        "refused": pool.refused, "clock_losses": stats["clock_losses"],
        "clock_losses_from_queue": stats["queue_clock_losses"], "games_finished": stats["games_done"],
        "page_ms_base_p50": round(pct(base, 0.5)), "page_ms_p50": round(pct(probes, 0.5)),
        "page_ms_p95": round(pct(probes, 0.95)),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--stockfish", required=True)
    ap.add_argument("--games", default="5,10,25,50,100")
    ap.add_argument("--scenario", choices=list(SCENARIOS), default="mixed")
    ap.add_argument("--minutes", type=float, default=3)
    ap.add_argument("--processes", type=int, default=2)
    ap.add_argument("--hash", type=int, default=16)
    ap.add_argument("--queue", type=int, default=16)
    ap.add_argument("--nice", type=int, default=5)
    ap.add_argument("--probe", default="http://127.0.0.1:9663/")
    ap.add_argument("--seed", type=int, default=1)
    a = ap.parse_args()
    cols = None
    for n in [int(x) for x in a.games.split(",")]:
        r = run(a, n)
        if cols is None:
            cols = list(r)
            print("\t".join(cols), flush=True)
        print("\t".join(str(r[c]) for c in cols), flush=True)


if __name__ == "__main__":
    main()
