# chess.men statistics MCP (read-only)

An MCP server with fixed, read-only questions about one playground, for Chacha, Claude and ChatGPT
(decided 2026-12-15). One instance per environment:

| Environment | Runs on | Started by | Address |
|---|---|---|---|
| dev (dev.chess.men) | Bima, `~/lila-fork/mcp/` | `~/lila-fork/mcp/start-mcp.sh` (called by `start-dev.sh`) | `https://dev.chess.men/mcp-<secret>/mcp` |
| prod (play.chess.men) | INDRA, `/srv/chessmen/mcp/` | systemd `chessmen-mcp.service` | `https://play.chess.men/mcp-<secret>/mcp` |

The secret path is the only protection: keep the addresses private. They are kept in
`C:\ChessmenKeys\mcp-url-dev.txt` and `C:\ChessmenKeys\indra\mcp-url-prod.txt` on YUDIS, and on the servers
(Bima `~/lila-fork/mcp/url.txt`, INDRA `/root/mcp-url.txt`). To change a secret: new path in the nginx block,
reload nginx, update the files and the clients.

## Tools

| Tool | Answers |
|---|---|
| `overview(days)` | Games per UTC day: kinds, speeds, finished / aborted, new members (counts only) |
| `live()` | Games in progress now, by kind and speed |
| `recent_games(limit, kind)` | Latest games (`kind` = ai, quick, friend) |
| `game(game_id)` | One game: kind, time control, sides, result, moves, times, link |
| `ai_report(hours)` | AI Player summary (`chessmen/tools/ai_report.py`) |
| `ai_game(game_id)` | AI Player move-by-move diagnostics |
| `waiting(days)` | Quick Pairing waiting statistics (`chessmen/tools/wait_report.py`) |
| `errors(hours, limit)` | Latest error / warning lines of lila's log, with IPs, numbers, e-mails and secrets removed |
| `health()` | lila and MongoDB up, running commit, load, memory, disk |
| `game_details(game_id)` | Everything recorded about one game: times, duration, result, sides by role, PGN with clocks, Quick Pairing wait (matched by time) |
| `ai_game_analysis(game_id)` | AI Player move-by-move: rank chosen, loss, kind of decision, timing, clock; summary; unrecorded fields reported as such |

Privacy: no account numbers, user ids, ratings, IP addresses, sessions or e-mail addresses ever leave it.
Players are "person", "guest" or "AI Player · strength". MongoDB has no users on our servers (localhost only),
so read-only is guaranteed by the code: only find / count / aggregate, and reading log files.

## Install / update

Files: `chessmen_mcp.py`, `requirements.txt` (mcp 2.x, pymongo), `chessmen-mcp.service` (INDRA),
`nginx-mcp.conf.sample` (the nginx block; the real one with the secret exists only on the server).

- INDRA: copy `chessmen_mcp.py` and `requirements.txt` to `/srv/chessmen/mcp/` (owner chessmen),
  `venv/bin/pip install -r requirements.txt`, `systemctl restart chessmen-mcp`.
  nginx: `/etc/nginx/snippets/chessmen-mcp.conf`, included from the play.chess.men site.
- Bima: copy the two files to `~/lila-fork/mcp/`, venv `~/lila-fork/mcp-venv`; restart with
  `kill $(cat ~/lila-fork/logs/mcp.pid); ~/lila-fork/mcp/start-mcp.sh`. nginx: the block in
  `~/lila-fork/deploy/dev.chess.men.conf`, installed with `sudo ~/lila-fork/deploy/install-nginx-dev.sh`.

## Account tools (CM-P013, CM-P024)

`get_internal_rating`, `get_recent_games` and `get_ai_scores` (results against each AI level and speed) look up ONE
account per call. With the sign-in on (administrators only) any account number may be given, for debugging; without
it only `CM_MCP_ADMINS` and `CM_MCP_PLAYER_NUMBERS`. There is no tool that lists
or searches members. Every lookup writes an `account-lookup` line to the audit log (who, tool, account, when, allowed).
Deploy: copy `chessmen_mcp.py`, `chessmen_mcp_ratings.py` and `chessmen_mcp_auth.py`, then restart as above.

## Event tools (TASK #033 phase 1)

`event_list`, `event_overview`, `event_participants`, `event_entries`, `event_pending_games`: administrative, read-only
event data for community events (PULUNG). They name participants by ChessmenNumber (= lila user id), so they answer
only with the OAuth sign-in on (administrators only) or on a local copy with `CM_EVENT_TOOLS_LOCAL=1`. Rules in
`chessmen_mcp_events.py`; event definitions in `events/*.json` next to the MCP (or `CM_EVENTS_DIR`). The
definitions (prizes, budgets, excluded accounts) are private: they are kept in SVN, not in this repository (CM-P054).
Deploy: copy `chessmen_mcp.py`, `chessmen_mcp_events.py` and the `events/` folder from SVN (INDRA: `/srv/chessmen/mcp/`,
owner chessmen; Bima: `~/lila-fork/mcp/`), then restart the MCP as above.

## Clients

- Claude Code on YUDIS: `chessmen-dev` and `chessmen-prod` in `lila-fork/.mcp.json` (type http).
- ChatGPT: Settings → Apps & Connectors → Advanced settings → Developer mode on; then Create (custom connector),
  MCP server URL = the address, Authentication = No authentication.
- claude.ai: Settings → Connectors → Add custom connector → the address.

## Sign-in (OAuth, TASK #016 phase 1)

With `CM_PUBLIC_URL` set, the MCP is an OAuth 2.1 server (`chessmen_mcp_auth.py`): clients such as
ChatGPT register themselves, the person signs in through the chess.men site (`/auth/to-mcp` there
issues a one-minute pass, act `mcp`), and only numbers in `CM_MCP_ADMINS` get tokens (access 1 h,
refresh 30 days, stored as hashes in `CM_STATE_DIR/oauth.sqlite`). Every tool call and sign-in
attempt goes to `CM_AUDIT` (JSON lines, no IP addresses, 90 days). nginx publishes it under
`/cm-mcp/` plus the two OAuth discovery addresses at the site root; the MCP address is
`https://<site>/cm-mcp/mcp`.

| Setting | dev (Bima, `mcp/start-mcp.sh`) |
|---|---|
| CM_PUBLIC_URL | https://dev.chess.men/cm-mcp |
| CM_SIGNIN_URL | https://web.chess.men/auth/to-mcp |
| CM_PASS_AUD | dev |
| CM_SITE_KEY_ID / CM_SITE_KEY_FILE | the chess.men site's hand-over key id and its PUBLIC key (`mcp-state/site-public-key.pem`) |
| CM_MCP_ADMINS | the administrators' chess.men numbers, comma-separated (set on the server only) |

Revoke everything: `CM_STATE_DIR=... python chessmen_mcp_auth.py revoke-all`; list: `tokens`.

