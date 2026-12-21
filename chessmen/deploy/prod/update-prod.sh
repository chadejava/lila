#!/bin/bash
# play.chess.men: build and switch to ONE exact, approved commit. Only when Chacha says "deploy".
# Run as user chessmen, at low priority, in the background:
#   (setsid nohup nice -n 10 /srv/chessmen/lila/chessmen/deploy/prod/update-prod.sh <lila-commit> [<lila-ws-commit>] \
#      > /srv/chessmen/logs/update.log 2>&1 < /dev/null &)
# The site keeps running on the old build until the new one is built; then lila is restarted (about 30 s).
# CM-P051: before the restart, drain mode (no new games) waits until 0 running games, at most DRAIN_MINUTES
# (default 20); with games still running it reopens and stops WITHOUT restarting (ask Chacha, then run again, or
# FORCE=1 to restart anyway). Drain mode is switched off again when this script ends, whatever happens.
# Needs sudo rights for exactly: systemctl restart lila / lila-ws (docs/PROD_SETUP.md step 4).
set -euo pipefail
[ "$(whoami)" = chessmen ] || { echo "Run as user chessmen"; exit 1; }
LILA_COMMIT="${1:?give the lila commit to deploy}"
WS_COMMIT="${2:-}"
APP=/srv/chessmen
export PATH="$HOME/.local/share/coursier/bin:$HOME/.local/bin:$PATH"
export NVM_DIR="$HOME/.nvm"; . "$NVM_DIR/nvm.sh"; nvm use 24.20.0 >/dev/null
echo $$ > $APP/update.pid
export CHESSMEN_DRAIN_FILE=$APP/drain.flag # = chessmen.drain.file in lila-prod.conf
DRAIN="bash $APP/lila/chessmen/deploy/drain.sh"
trap "rm -f $APP/update.pid; rm -f $APP/drain.flag; cd $APP/lila && sbt shutdown >/dev/null 2>&1 || true" EXIT

echo "=== update start $(date)  lila $LILA_COMMIT  lila-ws ${WS_COMMIT:-unchanged}"
cd $APP/lila
git fetch --quiet origin
git checkout --quiet --detach "$LILA_COMMIT"
# exact running version, shown on /source (AGPL)
TZ=UTC git log -1 --date=iso-strict-local --pretty="format:app.version.commit = \"%H\"%napp.version.date = \"%ad\"" > conf/version.conf
echo; cat conf/version.conf; echo

echo "=== UI build $(date)"
./ui/build
echo "=== server build and package $(date)"
sbt compile
sbt stage

echo "=== drain $(date)"
$DRAIN on
if ! $DRAIN wait "${DRAIN_MINUTES:-20}"; then
  if [ "${FORCE:-0}" != 1 ]; then
    echo "=== NOT restarted: games still running. Built and staged; ask, then run again (FORCE=1 restarts anyway)"
    exit 3
  fi
  echo "FORCE=1: restarting with games running"
fi

if [ -n "$WS_COMMIT" ]; then
  echo "=== lila-ws $(date)"
  cd $APP/lila-ws
  git fetch --quiet origin
  git checkout --quiet --detach "$WS_COMMIT"
  sbt -J-Xmx2g Universal/stage
  sbt shutdown >/dev/null 2>&1 || true
  sudo /usr/bin/systemctl restart lila-ws
fi

echo "=== restart lila $(date)"
sudo /usr/bin/systemctl restart lila
# reopen once lila answers again (drain mode stays on while it starts: the flag file outlives the restart)
for i in $(seq 1 36); do
  code=$(curl -s -o /dev/null -w "%{http_code}" http://127.0.0.1:9663/ || true)
  [ "$code" = 200 ] || [ "$code" = 301 ] || [ "$code" = 303 ] && break
  sleep 5
done
echo "lila answers: $code"
$DRAIN off
cd $APP/lila && mongosh --quiet lichess chessmen/cms/load.js
echo "=== update done $(date)"
