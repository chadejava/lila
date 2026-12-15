#!/usr/bin/env python3
"""AI Player diagnostics from lila's log (TASK #011 phase 2.1). Read-only; Python 3.9+, no packages.

lila writes one line per event with the prefix "cmai": ev=start, ev=move (needs chessmen.ai-fallback.diagnostics
= true), ev=retry, ev=technical, ev=end, ev=rematch. No player names, accounts, IP addresses or ratings are in them.

  One game, move by move:
    python3 ai_report.py --game 33kV9VCm
  Summary of the last 24 hours (or --hours N):
    python3 ai_report.py
  Other log files (default: ~/lila-fork/logs/lila.out and ~/lila-fork/logs/archive/lila.out.*):
    python3 ai_report.py --hours 72 path/to/lila.out ...
"""
import argparse
import glob
import os
import re
import statistics
import sys
from datetime import datetime, timedelta, timezone

PAIR = re.compile(r"(\w+)=(\S*)")


def parse(line):
    i = line.find("cmai ")
    if i < 0:
        return None
    body = line[i + 5:].rstrip("\n")
    err = ""
    j = body.find(" error=")
    if j >= 0:
        err = body[j + 7:]
        body = body[:j]
    d = dict(PAIR.findall(body))
    if "ev" not in d:
        return None
    if err:
        d["error"] = err
    if "t" in d:
        try:
            # lila writes nanoseconds; Python reads at most microseconds
            t = re.sub(r"(\.\d{6})\d+", r"\1", d["t"]).replace("Z", "+00:00")
            d["time"] = datetime.fromisoformat(t)
        except ValueError:
            d["time"] = None
    else:
        d["time"] = None
    return d


def read(files):
    events = []
    for f in files:
        try:
            with open(f, encoding="utf-8", errors="replace") as fh:
                for line in fh:
                    if "cmai " in line:
                        e = parse(line)
                        if e:
                            events.append(e)
        except OSError as ex:
            print(f"cannot read {f}: {ex}", file=sys.stderr)
    # events without a time (old lines) keep their file order after the dated ones of the same game
    return events


def num(d, k):
    try:
        return int(float(d.get(k, "")))
    except ValueError:
        return None


def fnum(d, k):
    try:
        return float(d.get(k, "0"))
    except ValueError:
        return 0.0


def inc_ms(tc):
    try:
        return int(tc.split("+")[1]) * 1000
    except (IndexError, ValueError):
        return 0


def stats(values):
    v = sorted(x for x in values if x is not None)
    if not v:
        return "-"
    p90 = v[min(len(v) - 1, int(len(v) * 0.9))]
    return f"n={len(v):<4} min={v[0]:>6} median={int(statistics.median(v)):>6} avg={int(sum(v) / len(v)):>6} p90={p90:>6} max={v[-1]:>6}"


def game_report(events, gid):
    ev = [e for e in events if e.get("game") == gid]
    if not ev:
        print(f"No AI events for game {gid} in the log files given.")
        return
    start = next((e for e in ev if e["ev"] == "start"), {})
    end = next((e for e in ev if e["ev"] == "end"), {})
    tc = start.get("tc") or end.get("tc", "")
    print(f"Game {gid}  tc={tc}  profile={start.get('profile', end.get('profile', '-'))}  "
          f"personality={start.get('personality', end.get('personality', '-'))}  who={start.get('who', '-')}")
    if start:
        print(f"  started {start.get('t', '-')}")
    moves = [e for e in ev if e["ev"] == "move"]
    inc = inc_ms(tc)
    if moves:
        print()
        print("  ply category     tempo  flags              move   rank clockBefore  think  queue search   ci   wait elapsed clockAfter used")
        for i, m in enumerate(moves):
            after = num(moves[i + 1], "clockBeforeMs") if i + 1 < len(moves) else num(end, "aiClockMs")
            before = num(m, "clockBeforeMs")
            used = before - after + inc if before is not None and after is not None else None
            print(f"  {m.get('ply', '-'):>3} {m.get('category', '-'):<12} {m.get('tempo', '-'):<6} {m.get('flags', '-'):<18} "
                  f"{m.get('move', '-'):<6} {m.get('rank', '-'):>4} {m.get('clockBeforeMs', '-'):>11} {m.get('thinkMs', '-'):>6} "
                  f"{m.get('queueMs', '-'):>6} {m.get('searchMs', '-'):>6} {m.get('ciMs', '-'):>4} {m.get('waitMs', '-'):>6} "
                  f"{m.get('elapsedMs', '-'):>7} {after if after is not None else '-':>10} {used if used is not None else '-':>5}")
        late = [m for m in moves if num(m, "elapsedMs") is not None and num(m, "thinkMs") is not None
                and num(m, "elapsedMs") - num(m, "thinkMs") > 500]
        print(f"\n  requested thinking: {stats([num(m, 'thinkMs') for m in moves])}")
        print(f"  actual elapsed:     {stats([num(m, 'elapsedMs') for m in moves])}")
        print(f"  moves more than 0.5 s later than requested: {len(late)}")
        dm = [m for m in moves if "defense" in m]
        if dm:
            # CI-1.3 adaptive defence and cooldown (TASK #011 phase 2.2)
            print("\n  ply   move  rank lossCp  evalCp defense                pool  limit mistakeRate maxLoss cooldown counted")
            for m in dm:
                print(f"  {m.get('ply', '-'):>3} {m.get('move', '-'):>6} {m.get('rank', '-'):>5} {m.get('lossCp', '-'):>6} "
                      f"{m.get('evalCp', '-'):>7} {m.get('defense', '-'):<22} {m.get('pool', '-'):>5} {m.get('limit', '-'):>6} "
                      f"{m.get('mistakeRate', '-'):>11} {m.get('maxLossCp', '-'):>7} "
                      f"{m.get('cooldownLeft', '-') + '@' + m.get('cooldown', '-'):>8} {m.get('countedLossCp', '-'):>7}")
            big = [num(m, "countedLossCp") or 0 for m in dm]
            twice = sum(1 for i in range(1, len(big)) if big[i] >= 200 and big[i - 1] >= 200)
            print(f"\n  moves losing 200+ cp: {sum(1 for x in big if x >= 200)}   two in a row: {twice}")
    else:
        print("  (no ev=move lines: is chessmen.ai-fallback.diagnostics on?)")
    for e in ev:
        if e["ev"] in ("retry", "technical"):
            print(f"  {e['ev']}: {e.get('t', '-')} ply={e.get('ply', '-')} kind={e.get('kind', '-')} error={e.get('error', '-')}")
    if end:
        print(f"\n  ended {end.get('t', '-')}: result={end.get('result')} reason={end.get('reason', '-')} "
              f"status={end.get('status')} plies={end.get('plies')} aiClockMs={end.get('aiClockMs', '-')} "
              f"humanClockMs={end.get('humanClockMs', '-')}")
    else:
        print("\n  no end line (still playing, or the log was cut by a restart)")


def summary(events, hours):
    since = datetime.now(timezone.utc) - timedelta(hours=hours)
    recent = [e for e in events if e["time"] and e["time"] >= since]
    starts = [e for e in recent if e["ev"] == "start"]
    ends = [e for e in recent if e["ev"] == "end"]
    moves = [e for e in recent if e["ev"] == "move"]
    print(f"AI Player, last {hours} h (since {since:%Y-%m-%d %H:%M} UTC)")
    print(f"  games started: {len(starts)}   games ended: {len(ends)}   AI moves logged: {len(moves)}")
    print(f"  retries: {sum(1 for e in recent if e['ev'] == 'retry')}   "
          f"technical resignations: {sum(1 for e in recent if e['ev'] == 'technical')}")
    reasons = {}
    for e in ends:
        r = e.get("reason") or ("status-" + e.get("status", "?"))
        reasons[r] = reasons.get(r, 0) + 1
    print("\nEndings:")
    for r, n in sorted(reasons.items(), key=lambda kv: -kv[1]):
        flag = "   <- abnormal" if r.startswith("technical") or r.startswith("other") else ""
        print(f"  {r:<28} {n}{flag}")
    abnormal = [e for e in ends if (e.get("reason") or "").startswith(("technical", "other"))]
    for e in abnormal:
        print(f"    {e.get('game')} {e.get('t')} {e.get('reason')} plies={e.get('plies')}")
    unfinished = {e.get("game") for e in starts} - {e.get("game") for e in ends}
    if unfinished:
        print(f"  started without an end line (playing, abandoned or cut by a restart): {' '.join(sorted(unfinished))}")

    print("\nThinking time per time control (ms):")
    for tc in sorted({m.get("tc", "-") for m in moves}):
        ms = [m for m in moves if m.get("tc", "-") == tc]
        late = sum(1 for m in ms if num(m, "elapsedMs") is not None and num(m, "thinkMs") is not None
                   and num(m, "elapsedMs") - num(m, "thinkMs") > 500)
        print(f"  {tc}")
        print(f"    requested  {stats([num(m, 'thinkMs') for m in ms])}")
        print(f"    elapsed    {stats([num(m, 'elapsedMs') for m in ms])}")
        print(f"    engine     {stats([num(m, 'searchMs') for m in ms])}   queue {stats([num(m, 'queueMs') for m in ms])}")
        print(f"    CI API     {stats([num(m, 'ciMs') for m in ms])}")
        print(f"    later than requested by more than 0.5 s: {late}")
        cats = {}
        for m in ms:
            cats[m.get("category", "-")] = cats.get(m.get("category", "-"), 0) + 1
        print("    kinds: " + ", ".join(f"{k} {100 * v / len(ms):.0f}%" for k, v in sorted(cats.items(), key=lambda kv: -kv[1])))

    dm = [m for m in moves if "defense" in m]
    if dm:
        print("\nAdaptive defence (CI-1.3), moves with the defence asked:")
        for prof in sorted({m.get("profile", "-") for m in dm}):
            ps = [m for m in dm if m.get("profile", "-") == prof]
            losing = [m for m in ps if (num(m, "evalCp") or 0) < -200]
            big = [m for m in ps if (num(m, "countedLossCp") or 0) >= 200]
            cool = [m for m in ps if fnum(m, "cooldown") > 0]
            print(f"  {prof:<13} moves {len(ps):>5}   losing (< -2.00) {len(losing):>5}   lost 200+ cp {len(big):>4}   "
                  f"in cooldown {len(cool):>4}   avg loss {stats([num(m, 'lossCp') for m in ps])}")


def main():
    ap = argparse.ArgumentParser(description="AI Player diagnostics from lila's log")
    ap.add_argument("--game", help="one game id")
    ap.add_argument("--hours", type=float, default=24)
    ap.add_argument("files", nargs="*")
    a = ap.parse_args()
    files = a.files
    if not files:
        home = os.path.expanduser("~/lila-fork/logs")
        files = sorted(glob.glob(os.path.join(home, "archive", "lila.out.*"))) + [os.path.join(home, "lila.out")]
    events = read(files)
    if a.game:
        game_report(events, a.game)
    else:
        summary(events, a.hours)


if __name__ == "__main__":
    main()
