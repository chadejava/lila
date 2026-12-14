#!/bin/bash
# play.chess.men: nightly MongoDB backup (cron of user chessmen, 03:15). Keeps 14 days.
# Copies off the server are made by the backup machine pulling /srv/chessmen/backup (docs/PROD_SETUP.md step 9).
set -euo pipefail
B=/srv/chessmen/backup
DAY=$(date +%F)
mongodump --quiet --db lichess --gzip --archive=$B/lichess-$DAY.archive.gz
find $B -name 'lichess-*.archive.gz' -mtime +14 -delete
echo "$(date) backup ok: $(du -h $B/lichess-$DAY.archive.gz | cut -f1)"
