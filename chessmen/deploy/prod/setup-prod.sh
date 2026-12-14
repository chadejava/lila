#!/bin/bash
# play.chess.men: one-time system setup of a NEW, dedicated Debian 12 server. Run as root:
#   sudo bash setup-prod.sh
# Safe to run again: every step checks first. It does NOT start lila (no settings yet, see docs/PROD_SETUP.md).
#
# What it does:
#  1. packages: git, curl, nginx, Redis, Java 21, build tools, MongoDB 7.0 (official repository)
#  2. user "chessmen" (home /srv/chessmen) who owns and runs lila
#  3. firewall: SSH open; web ports 80/443 only from Cloudflare; everything else closed
#  4. MongoDB and Redis listen on this machine only
#  5. services lila and lila-ws (systemd, not started), nginx site (not enabled), nightly backup
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "Please run with sudo"; exit 1; }
. /etc/os-release
[ "$ID" = debian ] && [ "$VERSION_ID" = 12 ] || { echo "This script is for Debian 12 (found: $PRETTY_NAME)"; exit 1; }

HERE="$(cd "$(dirname "$0")" && pwd)"
APP=/srv/chessmen

echo "=== 1. packages"
apt-get update
apt-get install -y git curl gnupg ca-certificates nginx redis-server sudo \
  build-essential unzip ufw logrotate cron unattended-upgrades
# Java 21: Debian 12 has only Java 17; Eclipse Temurin (Adoptium) publishes Java 21 for Debian 12
if ! command -v java >/dev/null || ! java -version 2>&1 | grep -q '"21'; then
  curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor -o /usr/share/keyrings/adoptium.gpg
  echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb bookworm main" \
    > /etc/apt/sources.list.d/adoptium.list
  apt-get update
  apt-get install -y temurin-21-jdk
fi
# security updates every day, installed automatically (no automatic restarts)
echo 'APT::Periodic::Update-Package-Lists "1";
APT::Periodic::Unattended-Upgrade "1";' > /etc/apt/apt.conf.d/20auto-upgrades
if ! command -v mongod >/dev/null; then
  curl -fsSL https://www.mongodb.org/static/pgp/server-7.0.asc | gpg --dearmor -o /usr/share/keyrings/mongodb-server-7.0.gpg
  echo "deb [ signed-by=/usr/share/keyrings/mongodb-server-7.0.gpg ] http://repo.mongodb.org/apt/debian bookworm/mongodb-org/7.0 main" \
    > /etc/apt/sources.list.d/mongodb-org-7.0.list
  apt-get update
  apt-get install -y mongodb-org
fi

echo "=== 2. MongoDB and Redis: this machine only"
grep -q "bindIp: 127.0.0.1$" /etc/mongod.conf || sed -i 's/^\(\s*bindIp:\).*/\1 127.0.0.1/' /etc/mongod.conf
sed -i 's/^bind .*/bind 127.0.0.1 -::1/' /etc/redis/redis.conf
systemctl enable --now mongod
systemctl restart redis-server

echo "=== 3. user chessmen"
id chessmen >/dev/null 2>&1 || useradd --system --create-home --home-dir $APP --shell /bin/bash chessmen
install -d -o chessmen -g chessmen -m 750 $APP/config $APP/logs $APP/backup
chmod 750 $APP

echo "=== 4. firewall (SSH always open; 80/443 only from Cloudflare)"
ufw allow OpenSSH
CF4=$(curl -fsSL https://www.cloudflare.com/ips-v4)
CF6=$(curl -fsSL https://www.cloudflare.com/ips-v6)
for r in $CF4 $CF6; do ufw allow proto tcp from "$r" to any port 80,443 comment cloudflare >/dev/null; done
ufw default deny incoming
ufw default allow outgoing
ufw --force enable
ufw status | head -5

echo "=== 5. services, nginx site, backup (nothing started yet)"
# chessmen may restart its own two services (update-prod.sh), nothing else
echo 'chessmen ALL=(root) NOPASSWD: /usr/bin/systemctl restart lila, /usr/bin/systemctl restart lila-ws' > /etc/sudoers.d/chessmen
chmod 440 /etc/sudoers.d/chessmen
visudo -cf /etc/sudoers.d/chessmen >/dev/null || { rm -f /etc/sudoers.d/chessmen; echo "sudoers rule failed, removed"; exit 1; }
install -m 644 "$HERE/lila.service" /etc/systemd/system/lila.service
install -m 644 "$HERE/lila-ws.service" /etc/systemd/system/lila-ws.service
systemctl daemon-reload
systemctl enable lila-ws lila
install -m 644 "$HERE/play.chess.men.nginx.conf" /etc/nginx/sites-available/play.chess.men.conf
rm -f /etc/nginx/sites-enabled/default
install -m 755 "$HERE/backup-mongo.sh" $APP/backup-mongo.sh
# (a user without a crontab yet makes "crontab -l" fail: that is not an error here)
if ! { crontab -u chessmen -l 2>/dev/null || true; } | grep -q backup-mongo.sh; then
  { crontab -u chessmen -l 2>/dev/null || true; echo "15 3 * * * $APP/backup-mongo.sh >> $APP/logs/backup.log 2>&1"; } | crontab -u chessmen -
fi
cat > /etc/logrotate.d/chessmen <<EOF
$APP/logs/*.log {
  weekly
  rotate 8
  compress
  missingok
  notifempty
  copytruncate
}
EOF

echo
echo "OK: system ready. Next (docs/PROD_SETUP.md): install-tools.sh as chessmen, make-secrets.sh, settings, first build."
