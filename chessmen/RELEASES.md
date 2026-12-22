# chess.men releases (play.chess.men)

Each production release of this fork gets a git tag `chessmen-r<N>` on the commit that runs in production.
The running commit is also shown on the site's `/source` page.

## R23 (2026-12-22): tag `chessmen-r23` = f4b64b504b

Before: f419045293. The release goes together with the chess.men site and database changes and the move service (tbase) settings of the same day.

- CM-P039 / CM-P051: planted chances in AI games, for testers only (`chessmen.ai-fallback.chance.testers`).
- CM-P043 / CM-P045: the Beginner and Rookie AI characters, for testers only, with their calibration tools.
- Legal-move dots set per member by chess.men (automatic by hidden rating, on or off); hidden on lila's preferences page.
- CM-P047: roaming characters. e4cool and isnusun can be the AI opponent in Quick Pairing and AI substitution:
  - at most 1 in 4 of a member's last 10 AI games;
  - only when the character's rating is within 150 of the member's;
  - never in relief games, and never against the person behind the character.

  Their test links (`/ai?character=`) are closed for everyone.
- CM-P049: thematic games from Practice (unrated), with generic start settings in `POST /api/chessmen/assignment/game`.
- CM-P050: chess.men texts in `conf/chessmen-text/<language>.json` (translation step 1).
- CM-P051:
  - Drain mode for safe restarts (`chessmen.drain.file`, admin page `/chessmen/drain`, `update-prod.sh` waits for running games).
  - No game start while an admin views the site as a player.
- CM-P052: AI premoves (decided by the move service; `chessmen.ai-fallback.premove-fast` skips the search for them).
- CM-P053: the philosophy sentence without "your identity".
- Master level: tester list changed.

Rollback:
- Run `update-prod.sh f419045293` with the previous config (`lila-prod.conf.bak-r23`).
- Restore the move service from its `backup-r23-2026-12-21` folder.
