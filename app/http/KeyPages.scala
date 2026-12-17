package lila.app
package http

import play.api.mvc.*

import lila.app.{ *, given }
import lila.memo.CacheApi.*
import lila.mon.extensions.*

final class KeyPages(val env: Env)(using Executor)
    extends lila.web.ResponseWriter
    with RequestContext
    with CtrlPage
    with lila.web.CtrlErrors
    with lila.web.CtrlGivens
    with ControllerHelpers:

  def home(status: Results.Status)(using Context): Fu[Result] =
    homeHtml.map: html =>
      env.security.lilaCookie.ensure(status(html))

  def homeHtml(using ctx: Context): Fu[lila.ui.RenderedPage] =
    env
      .preloader(
        tours = ctx.userId
          .so(env.team.cached.teamIdsList)
          .flatMap(env.tournament.featuring.homepage.get)
          .recoverDefault,
        swiss = env.swiss.feature.onHomepage.getUnit.getIfPresent,
        events = env.event.api.promoteTo(ctx.acceptLanguages).recoverDefault,
        simuls = env.simul.allCreatedFeaturable.get {}.recoverDefault,
        streamerSpots = env.streamer.homepageMaxSetting.get()
      )
      .mon(lila.mon.lobby.segment("preloader.total"))
      .flatMap: h =>
        ctx.me.filter(_.hasTitle).foreach(env.msg.systemMsg.twoFactorReminder(_))
        // chessmen: the practice card asks the chess.men practice API (falls back to built-in positions)
        guestOrHomePosition.flatMap: practice =>
          renderPage:
            lila.mon.chronoSync(lila.mon.lobby.segment("renderSync")):
              // chessmen: now and then queen odds instead (TASK #027 phase 1.2; members only until guest tracking)
              val queenOdds = Option.when(lila.web.Chessmen.pickQueenOddsHero(member = ctx.isAuth))(
                lila.web.ChessmenPractice.QueenOddsHero.random
              )
              views.home(h, practice, queenOdds)

  /* chessmen: a visitor without an account gets an easy puzzle (TASK #026 phase 2B, dev only): a first visit one of
   * the 21 rook edge mates, a known visitor a calibrated puzzle of their band. Members: as before. */
  private def guestOrHomePosition(using ctx: Context): Fu[lila.web.ChessmenPractice.Position] =
    val guest = env.web.chessmenGuest
    val practice = env.web.chessmenPractice
    if !guest.enabled || ctx.isAuth then practice.homePosition
    else
      guest
        .get(ctx.req)
        .flatMap:
          case None => practice.starterCard(guest.config.ratedCollections)
          case Some(p) => practice.guestPick(0, guest.pickFor(p.some), guest.config.ratedCollections)
        .map(_.flatMap(lila.web.ChessmenPractice.fromApi))
        .flatMap(_.fold(practice.homePosition)(fuccess))

  def notFound(msg: Option[String])(using Context): Fu[Result] =
    NotFound.page(views.base.notFound(msg))

  def notFoundEmbed(msg: Option[String])(using EmbedContext): Result =
    NotFound.snip(views.base.notFoundEmbed(msg))

  def blacklisted(using Context): Result =
    if lila.security.Mobile.Api.requested
    then Unauthorized(jsonError(views.site.message.blacklistedMessage))
    else Unauthorized(views.site.message.blacklistedSnippet)
