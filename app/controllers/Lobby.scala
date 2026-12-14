package controllers

import play.api.libs.json.*
import play.api.mvc.*
import scalalib.model.Language

import lila.app.*
import lila.common.Json.given

final class Lobby(env: Env) extends LilaController(env):

  private lazy val lobbyJson = Json.obj(
    "lobby" -> Json.obj(
      "version" -> 0,
      "pools" -> lila.pool.PoolList.json
    ),
    "assets" -> Json.obj(
      "domain" -> env.net.domain
    )
  )

  def home = Open:
    negotiate(
      serveHtmlHome,
      json = Ok(lobbyJson).publicCache(7.days)
    )

  private def serveHtmlHome(using Context) =
    env
      .homeCache: () =>
        keyPages.homeHtml.map: html =>
          Ok(html).withCanonical("").noCache
      .map(env.security.lilaCookie.ensure)

  def homeLang(lang: Language) =
    staticRedirect(lang.value).map(Action.async(_)).getOrElse(LangPage("/")(serveHtmlHome)(lang))

  def handleStatus(status: Results.Status)(using Req): Fu[Result] =
    makeContext.flatMap: ctx =>
      keyPages.home(status)(using ctx)

  def seeks = OpenOrScoped():
    negotiateJson:
      ctx.me.fold(env.lobby.seekApi.forAnon)(me => env.lobby.seekApi.forMe(using me)).map { seeks =>
        // chessmen: other players' seeks show no username when anonymous, and no seek shows a rating
        // (not even the player's own: ratings never reach the browser)
        val anon = lila.core.chessmen.anonymous
        Ok(JsArray(seeks.map: seek =>
          if !anon then seek.render
          else if ctx.me.exists(_.is(seek.user.id)) then seek.render - "rating" - "provisional"
          else seek.render - "username" - "rating" - "provisional")).privateCache(10.seconds)
      }
