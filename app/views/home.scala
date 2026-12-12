package views

import play.api.libs.json.Json

import lila.app.UiEnv.{ *, given }
import lila.app.mashup.Preload.Homepage
import lila.web.ui.lobby

def home(homepage: Homepage)(using ctx: Context) =
  import homepage.*
  lobby
    .page(siteName)
    .js(
      PageModule(
        "lobby",
        Json
          .obj(
            "data" -> data,
            "showRatings" -> ctx.pref.showRatings
          )
          .add("hasUnreadLichessMessage", hasUnreadLichessMessage)
          .add("playban", playban.map(lila.playban.TempBan.lobbyJson))
      )
    )
    .graph(
      OpenGraph(
        image = assetFullUrl("logo/lichess-tile-wide.png").some,
        // chessmen: was "The best free, adless Chess server"
        title = "Play the board, not your opponent.",
        url = netBaseUrl.into(Url),
        description = trans.site.siteDescription.txt()
      )
    ):
      // chessmen: centered chess.men home page (UX redesign phase 1) instead of the
      // three-column Lichess lobby; see lila.web.ui.ChessmenUi
      val cm = lila.web.ui.ChessmenUi
      main(
        cls := List(
          "cm-home" -> true,
          "lobby-nope" -> (playban.isDefined || currentGame.isDefined || homepage.hasUnreadLichessMessage)
        )
      )(
        cm.hero,
        cm.playCard(
          currentGame
            .map(c => lobby.currentGameInfo(c.pov, c.opponent))
            .orElse:
              hasUnreadLichessMessage.option(lobby.showUnreadLichessMessage)
            .orElse:
              playban.map(ban => lobby.playbanInfo(timeRemaining(ban.endsAt)))
            .getOrElse:
              if ctx.blind then views.round.ui.blindLobby(blindGames) else cm.appPlaceholder
        ),
        cm.secondaryPlaceholder,
        cm.practiceCard,
        cm.privacyNote
      )
