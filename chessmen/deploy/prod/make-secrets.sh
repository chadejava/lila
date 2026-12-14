#!/bin/bash
# play.chess.men: makes the server's own secrets, ONCE. Run as user chessmen:
#   bash /srv/chessmen/lila/chessmen/deploy/prod/make-secrets.sh
# Writes /srv/chessmen/config/secrets.conf (mode 600) and lila's hand-over key pair.
# Never run it again on a live server: new values sign everyone out, and a new
# user.password.bpass.secret makes existing passwords unusable. It refuses if secrets.conf exists.
# The secrets never leave this server. Only the PUBLIC key printed at the end goes to the chess.men C# site.
set -euo pipefail
[ "$(whoami)" = chessmen ] || { echo "Run as user chessmen"; exit 1; }
C=/srv/chessmen/config
umask 077
[ -e $C/secrets.conf ] && { echo "$C/secrets.conf exists already: not changed."; exit 1; }

r() { openssl rand -base64 48 | tr -d '\n/+=' | cut -c1-48; }

openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out $C/handover-play-private.pem 2>/dev/null
openssl pkey -in $C/handover-play-private.pem -pubout -out $C/handover-play-public.pem

cat > $C/secrets.conf <<EOF
# play.chess.men secrets, made $(date -u +%F) by make-secrets.sh. Mode 600. Never copy anywhere.
play.http.secret.key = "$(r)"
user.password.bpass.secret = "$(openssl rand -base64 16)"
security.password_reset.secret = "$(r)"
security.email_confirm.secret = "$(r)"
security.email_change.secret = "$(r)"
security.login_token.secret = "$(r)"
security.turnstile_cookie.secret = "$(r)"
storm.secret = "$(r)"
api.token = "$(r)"
memo.picfit.secretKey = "$(r)"
oauth.signedClients.takex3.secrets = ["$(r)"]
chessmen.alias-secret = "$(r)"
chessmen.handover.private-key = """$(cat $C/handover-play-private.pem)"""
EOF
chmod 600 $C/secrets.conf $C/handover-play-private.pem

echo "OK: $C/secrets.conf written."
echo
echo "Give this PUBLIC key to the chess.men C# site (setting for lila's hand-over, prod):"
cat $C/handover-play-public.pem
