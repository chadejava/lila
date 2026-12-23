package views

import play.api.libs.json.Json

import lila.app.UiEnv.{ *, given }
import lila.app.mashup.Preload.Homepage
import lila.web.ui.lobby

def home(
    homepage: Homepage,
    practice: lila.web.ChessmenPractice.Position,
    queenOdds: Option[lila.web.ChessmenPractice.QueenOddsHero] = None
)(using ctx: Context) =
  import homepage.*
  lobby
    .page(siteName)
    .js(
      PageModule(
        "lobby",
        Json
          .obj(
            "data" -> data,
            "showRatings" -> ctx.pref.showRatings,
            "aiOpponent" -> lila.web.Chessmen.aiOpponent, // chessmen: computer opponent available
            "aiPlay" -> lila.web.Chessmen.aiPlay, // chessmen: Play with AI through Chess Intelligence (/ai)
            // chessmen: Quick Pairing may give an AI Player after a while (TASK #011 phase 2)
            "aiFallback" -> lila.core.chessmenAi.settings.enabled,
            "aiNotice" -> lila.core.chessmenAi.settings.notice,
            "cmText" -> lila.web.ui.ChessmenUi.lobbyText // chessmen: our texts in the visitor's language
          )
          .add("hasUnreadLichessMessage", hasUnreadLichessMessage)
          .add("playban", playban.map(lila.playban.TempBan.lobbyJson))
          .add(
            "aiWipSince",
            Option.when(!lila.web.Chessmen.aiOpponent && lila.web.Chessmen.homeWip)(
              lila.web.ui.ChessmenUi.wip("ai").since.toString
            )
          )
      )
    )
    .graph(
      OpenGraph(
        image = assetFullUrl("logo/lichess-tile-wide.png").some,
        // chessmen: was "The best free, adless Chess server"
        title = lila.web.ChessmenText("slogan"),
        url = netBaseUrl.into(Url),
        description = trans.site.siteDescription.txt()
      )
    ):
      // chessmen: chess.men home page instead of the three-column Lichess lobby (TASK #005 phase 2b.1):
      // headline, then practice (left) and play (right) side by side on desktop, or as two tabs on phones;
      // tools, philosophy and the privacy note below. See lila.web.ui.ChessmenUi
      val cm = lila.web.ui.ChessmenUi
      val playContent: Frag = currentGame
        .map(c => lobby.currentGameInfo(c.pov, c.opponent))
        .orElse(hasUnreadLichessMessage.option(lobby.showUnreadLichessMessage))
        .orElse(playban.map(ban => lobby.playbanInfo(timeRemaining(ban.endsAt))))
        .getOrElse:
          if ctx.blind then views.round.ui.blindLobby(blindGames)
          else
            // chessmen (M-149): the player's own time-control tiles (cookie), as the lobby script draws them
            val tcs = cm.myTcs(ctx.req.cookies.get(cm.tcsCookie).map(_.value), lila.pool.PoolList.clockStringSet)
            cm.appPlaceholder(tcs)
      main(
        cls := List(
          "cm-home" -> true,
          "lobby-nope" -> (playban.isDefined || currentGame.isDefined || homepage.hasUnreadLichessMessage)
        )
      )(
        cm.hero,
        cm.homeTabs,
        // tiles: practice and challenge a friend on the left, play on the right (phones: stacked, friend under either tab)
        div(cls := "cm-primary")(
          queenOdds.fold(cm.practiceFlagship(practice))(cm.queenOddsFlagship),
          cm.playCard(playContent, cm.secondaryPlaceholder(lila.web.Chessmen.aiOpponent)),
          cm.friendCard
        ),
        cm.philosophy,
        cm.privacyNote
      )
