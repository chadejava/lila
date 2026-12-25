#!/bin/bash
# chessmen M-196: restart dev lila-ws only (used by the watchdog on Bima); lila is not touched
D=~/lila-fork
P=$D/logs/lila-ws.pid
if [ -e $P ] && kill -0 $(cat $P) 2>/dev/null; then
  kill $(cat $P)
  for i in $(seq 1 20); do kill -0 $(cat $P) 2>/dev/null || break; sleep 1; done
fi
export JAVA_OPTS="-Dlogback.configurationFile=$D/watchdog/lila-ws-logback.xml"  # log lines with the time
cd $D/lila-ws
setsid nohup nice -n 10 target/universal/stage/bin/lila-ws -J-Xmx1g -Dconfig.file=$D/deploy/lila-ws-dev.conf >> $D/logs/lila-ws.out 2>&1 < /dev/null &
echo $! > $P
echo "started lila-ws (pid $!)"
