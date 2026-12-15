#!/usr/bin/env python3
"""chess.men waiting statistics (TASK #005 phase 2b).

Reads lila's log lines written by the "cmwait" logger (lila.pool.waitLog, lila.lobby.waitLog) and prints
a daily report per time control and guest/member. The lines hold no account, name, rating, IP or browser
id: only a random search id (sid), the time control, guest or member, the seconds waited and, when two
searches became one game, a random pairing id.

    python3 wait_report.py LOGFILE [LOGFILE ...] [--day 2026-12-14] [--days 7]

A search is counted once (its sid); repeated lines for the same event are ignored and counted as
duplicates. Every search that started is in the denominator of every percentage.
Searches still open at the end of the log are listed as "still waiting".
"""

import argparse
import re
import statistics
import sys
from collections import defaultdict
from datetime import date, datetime, timedelta, timezone

LINE = re.compile(r"cmwait (?P<kv>t=\S+ ev=\S+ .*)$")
ANSI = re.compile(r"\x1b\[[0-9;]*m")
ENDS = ("paired", "ai", "cancel", "gone", "switch")


def parse(paths):
    events = []
    for path in paths:
        with open(path, encoding="utf-8", errors="replace") as f:
            for raw in f:
                m = LINE.search(ANSI.sub("", raw.rstrip("\n")))
                if not m:
                    continue
                kv = dict(p.split("=", 1) for p in m.group("kv").split() if "=" in p)
                try:
                    kv["t"] = datetime.fromisoformat(kv["t"].replace("Z", "+00:00"))
                except (KeyError, ValueError):
                    continue
                events.append(kv)
    events.sort(key=lambda e: e["t"])
    return events


def build(events):
    """sid -> search; duplicates counted."""
    searches, dups = {}, 0
    for e in events:
        sid, ev = e.get("sid"), e.get("ev")
        if not sid or not ev:
            continue
        if ev == "start":
            if sid in searches:
                dups += 1
                continue
            searches[sid] = {"start": e["t"], "tc": e.get("tc", "?"), "who": e.get("who", "?"), "mode": e.get("mode", "people"), "end": None}
        elif ev in ENDS:
            s = searches.get(sid)
            if s is None:  # end without a start (log began mid-search): not a valid search
                continue
            if s["end"]:
                dups += 1
                continue
            s.update(end=ev, wait=float(e.get("wait", "nan")), reason=e.get("reason"), pair=e.get("pair"))
    return searches, dups


def pct(n, d):
    return f"{100 * n / d:5.1f}%" if d else "    -"


def stats(xs):
    xs = sorted(x for x in xs if x == x)
    if not xs:
        return "-"
    p90 = xs[min(len(xs) - 1, int(round(0.9 * (len(xs) - 1))))]
    return f"avg {statistics.mean(xs):.1f}s, median {statistics.median(xs):.1f}s, p90 {p90:.1f}s (n={len(xs)})"


def report(title, group):
    n = len(group)
    paired = [s for s in group if s["end"] == "paired"]  # people only: an AI game never counts as a pairing
    ai = [s for s in group if s["end"] == "ai"]
    abandoned = [s for s in group if s["end"] in ("cancel", "gone", "switch")]
    open_ = [s for s in group if s["end"] is None]
    reasons = defaultdict(int)
    for s in group:
        if s["end"] == "cancel":
            reasons[s.get("reason") or "cancel"] += 1
    pairs = {s["pair"] for s in paired if s.get("pair")}
    print(f"\n== {title}")
    print(f"  searches            {n}")
    print(f"  paired              {len(paired)}  {pct(len(paired), n)}   (games: {len(pairs)})")
    for limit in (10, 30, 60, 120):
        k = sum(1 for s in paired if s["wait"] <= limit)
        print(f"  paired within {limit:>3}s  {k}  {pct(k, n)}")
    print(f"  wait when paired    {stats(s['wait'] for s in paired)}")
    mixed = sum(1 for s in group if s["mode"] == "mixed")
    print(f"  searches allowing AI {mixed}  {pct(mixed, n)}   (people only: {n - mixed})")
    print(f"  AI Player instead   {len(ai)}  {pct(len(ai), n)}   wait {stats(s['wait'] for s in ai)}")
    print(f"  wait when given up  {stats(s['wait'] for s in abandoned)}")
    cancels = sum(reasons.values())
    print(f"  cancelled           {cancels}  {pct(cancels, n)}")
    print(f"  left / disconnected {sum(1 for s in group if s['end'] == 'gone')}  "
          f"{pct(sum(1 for s in group if s['end'] == 'gone'), n)}")
    print(f"  switched time ctrl  {sum(1 for s in group if s['end'] == 'switch')}  "
          f"{pct(sum(1 for s in group if s['end'] == 'switch'), n)}")
    print(f"  chose instead       practice {reasons['practice']}, friend {reasons['friend']}, "
          f"another time control {reasons['other']}")
    if open_:
        print(f"  still waiting       {len(open_)}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("logs", nargs="+")
    ap.add_argument("--day", help="UTC day YYYY-MM-DD (default: all days in the log, one report each)")
    ap.add_argument("--days", type=int, help="only the last N days")
    a = ap.parse_args()
    searches, dups = build(parse(a.logs))
    by_day = defaultdict(list)
    for s in searches.values():
        by_day[s["start"].astimezone(timezone.utc).date()].append(s)
    days = sorted(by_day)
    if a.day:
        days = [d for d in days if d == date.fromisoformat(a.day)]
    if a.days:
        since = datetime.now(timezone.utc).date() - timedelta(days=a.days - 1)
        days = [d for d in days if d >= since]
    if not days:
        print("No searches in the log for that period.")
        return
    for d in days:
        group = by_day[d]
        print(f"\n######## {d} (UTC)")
        report("all", group)
        for key in sorted({(s["tc"], s["who"]) for s in group}):
            report(f"{key[0]} {key[1]}", [s for s in group if (s["tc"], s["who"]) == key])
    print(f"\nduplicate lines ignored: {dups}")


if __name__ == "__main__":
    sys.exit(main())
