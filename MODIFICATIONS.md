# Modifications

This is a **modified version of lila**, the free/libre chess server behind lichess.org
(https://github.com/lichess-org/lila), copyright (c) 2012-2026 the lila authors.

It is modified by Chacha Nugroho for the chess.men playground, starting 2026-12-11.
The modified program stays under the GNU Affero General Public License v3 or later (see `LICENSE`).
Third-party assets keep their own licenses (see `COPYING.md`).

- Modified source: https://github.com/chadejava/lila, branch `chessmen`
- WebSocket server: https://github.com/chadejava/lila-ws, branch `chessmen`
- Every change is in the git history of the `chessmen` branch. Changed code is marked with `chessmen:` comments.

## List of modifications

| Date | Change | Files |
|---|---|---|
| 2026-12-11 | Removed piece sets, a board and sound sets that are non-commercial or have no clear license from the selectable lists (the files are still in `public/` but no longer offered) | `modules/pref/src/main/PieceSet.scala`, `Theme.scala`, `SoundSet.scala` |
| 2026-12-11 | Source code links ("/source" page) point to this fork and its `chessmen` branch | `modules/web/src/main/ui/SitePages.scala`, `ui/bits/src/bits.ts` |
| 2026-12-11 | Added this file and the content of the "/source" page | `MODIFICATIONS.md`, `chessmen/cms/` |
| 2026-12-11 | Default sound set is SFX; "standard" (no free license) is no longer offered | `modules/pref/src/main/SoundSet.scala`, `ui/site/src/sound.ts` |
| 2026-12-11 | Anonymous playground (switch `chessmen.anonymous`, `modules/core/src/main/chessmen.scala`): players are shown by a per-game alias (HMAC of the player's game id, secret `chessmen.alias-secret`) instead of username, title, rating, rating change and profile link, on the game page, in live updates, PGN/JSON exports, page titles and previews, notifications, lobby, "now playing" and challenges; no head-to-head; ratings never shown (kept internally); no TV game pushed to the lobby; running games cannot be opened, exported, imaged or analysed by non-players; identity APIs blocked | `modules/core/src/main/chessmen.scala`, `modules/web/src/main/Chessmen.scala`, `modules/{round,game,lobby,challenge,notify,pref,tv,ui}/...`, `app/controllers/{Round,Lobby,Game,Export,UserAnalysis}.scala`; lila-ws: `Controller.scala` (no watcher socket on running games), `ipc/CrowdJson.scala` (no spectator names) |
| 2026-12-11 | Hidden features (not deleted): new switch `modules/web/src/main/Chessmen.scala` (config `chessmen.hidden`, default: all listed features). Hidden features have no menu, home page or footer links, and their URLs redirect to the home page (pages) or answer 404 (API). In-game chat hidden | `modules/web/src/main/{Chessmen,Env,HttpFilter}.scala`, `modules/web/src/main/ui/{TopNav,lobby}.scala`, `app/views/home.scala`, `app/views/round/player.scala` |
| 2026-12-11 | Temporary chess.men text logo replaces the Lichess logo (same file names in `public/logo`, made by `chessmen/bin/make_logo.py`); unused Lichess logo files deleted; header and OAuth pages show the logo image instead of the icon-font glyph; loading spinner is a plain ring instead of the horse-head outline; `COPYING.md` logo entry updated | `public/logo/*`, `public/favicon.ico`, `public/apple-touch-icon.png`, `COPYING.md`, `modules/web/src/main/ui/{layout,bits}.scala`, `modules/oauth/src/main/ui/AuthorizeUi.scala`, `modules/ui/src/main/helper/HtmlHelper.scala`, `ui/lib/src/view/controls.ts`, `ui/lib/css/component/_loader.scss`, `ui/lib/css/header/_title.scss`, `ui/bits/css/_oauth.scss` |
| 2026-12-11 | Site name: translations show the name from `chessmen/brand.txt` instead of Lichess / lichess.org (build-time substitution); hardcoded "Lichess" in top menu, home page, login/OAuth pages, web app manifest, social-media preview and desktop notifications replaced by the configured site name; Lichess mobile apps removed from the manifest | `project/I18n.scala`, `ui/.build/src/i18n.ts`, `chessmen/brand.txt`, `modules/ui/src/main/helper/AssetHelper.scala`, `modules/web/src/main/ui/{TopNav,layout,lobby,AuthUi}.scala`, `modules/web/src/main/StaticContent.scala`, `modules/oauth/src/main/ui/AuthorizeUi.scala`, `app/views/{home,base/page}.scala`, `ui/lib/src/notification.ts` |
| 2026-12-12 | "About" page text for chess.men; the menu beside the About, Terms, Privacy and Source pages has no links to hidden features or to lichess.org services; "/lag" page hidden | `chessmen/cms/{about.md,load.js}`, `modules/web/src/main/ui/SitePages.scala`, `modules/web/src/main/Chessmen.scala` |
