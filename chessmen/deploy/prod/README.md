# play.chess.men: production server files

Plan and order of work: `docs/PROD_SETUP.md` in the lila-fork folder (not in this repository).
Nothing here contains a secret: secrets are made on the server by `make-secrets.sh` and stay there.

| File | What | Installed as |
|---|---|---|
| `setup-prod.sh` | one-time system setup (root): packages, MongoDB 7, Redis, nginx, user `chessmen`, firewall, services | |
| `install-tools.sh` | build tools for user `chessmen`: Java build tool (sbt), Node 24 + pnpm | |
| `make-secrets.sh` | random secrets and lila's hand-over key, once | `/srv/chessmen/config/secrets.conf` (600) |
| `lila-prod.conf` | lila settings for play.chess.men (no secrets; includes secrets.conf and chess-stream.conf) | `/srv/chessmen/config/lila-prod.conf` |
| `chess-stream.conf.sample` | the public keys of Chess Stream (sign-in, hand-over, server API) | `/srv/chessmen/config/chess-stream.conf` |
| `lila-ws-prod.conf` | lila-ws settings | `/srv/chessmen/config/lila-ws-prod.conf` |
| `play.chess.men.nginx.conf` | nginx site: lila, lila-ws, Cloudflare origin certificate | `/etc/nginx/sites-available/play.chess.men.conf` |
| `lila.service`, `lila-ws.service` | systemd services (start at boot, restart on crash) | `/etc/systemd/system/` |
| `update-prod.sh` | build and switch to one exact commit (only when Chacha says "deploy") | |
| `backup-mongo.sh` | nightly MongoDB backup, 14 days kept | cron of user `chessmen` |
