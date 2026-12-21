#!/bin/bash
# chessmen: CM-P051, drain mode for a safe restart, from the shell (lila's chessmen.drain.file, same file).
#   drain.sh on                 no new games (Quick Pairing, AI, friend, rematch, assignments); running games go on
#   drain.sh off                games start again
#   drain.sh status             on or off, and the running games
#   drain.sh wait [minutes]     wait until 0 running games (default 20 minutes); exit 3 when some are still running
# CHESSMEN_DRAIN_FILE: the flag file (as chessmen.drain.file in lila's config). CHESSMEN_DB: default lichess.
# Running = created or started, and moved in the last hour (the same count as /chessmen/drain).
set -u
FLAG="${CHESSMEN_DRAIN_FILE:?set CHESSMEN_DRAIN_FILE to the chessmen.drain.file of lila}"
DB="${CHESSMEN_DB:-lichess}"
running() {
  mongosh --quiet "$DB" --eval 'print(db.game5.countDocuments({s:{$lt:25}, ua:{$gt:new Date(Date.now()-3600e3)}}))' < /dev/null
}
case "${1:-}" in
  on)
    echo "script $(date -Is)" > "$FLAG"
    sleep 3 # lila looks at the file every 2 seconds
    echo "drain ON ($FLAG): no new games. Running games: $(running)"
    ;;
  off)
    rm -f "$FLAG"
    echo "drain off: games start again"
    ;;
  status)
    if [ -f "$FLAG" ]; then echo "drain ON since $(cat "$FLAG")"; else echo "drain off"; fi
    echo "running games: $(running)"
    ;;
  wait)
    MIN="${2:-20}"
    END=$((SECONDS + MIN * 60))
    while true; do
      N=$(running)
      if [ "$N" = "0" ]; then echo "0 running games $(date +%T)"; exit 0; fi
      if [ $SECONDS -ge $END ]; then echo "still $N running games after $MIN minutes"; exit 3; fi
      echo "running games: $N (waiting, $(date +%T))"
      sleep 15
    done
    ;;
  *)
    echo "usage: drain.sh on | off | status | wait [minutes]"
    exit 2
    ;;
esac
