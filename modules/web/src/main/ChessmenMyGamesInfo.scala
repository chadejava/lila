package lila.web

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyReadables.*
import play.api.libs.ws.DefaultBodyWritables.*
import play.api.libs.ws.StandaloneWSClient

/* chessmen: M-351, My games. The player's own game titles, the games they reviewed with Chessmen AI and how many
 * finished games the page shows live only in the chess.men site (SSCH). lila asks <chessmen.site-url>/api/play/my-games
 * with a pass signed by its hand-over key (act "my-games", the player's number) on every visit of the page (no copy is
 * kept, so a new title shows at once). No answer within 3 seconds or any error gives `none`: the page then looks as
 * before M-351 (all games, opening names, no marks).
 * Answer: {"ok":true,"limit":100,"tab":true,"titles":{"bZvHAF5x":"My attack"},"reviewed":["bZvHAF5x"]} */
final class ChessmenMyGamesInfo(ws: StandaloneWSClient, direct: Option[(String, String)])(using Executor):

  import ChessmenMyGamesInfo.Info

  private val logger = lila.log("chessmen")
  private val path = "/api/play/my-games"
  private val gameId = "[A-Za-z0-9]{8}"

  def of(number: String): Fu[Option[Info]] =
    if !number.matches("[0-9]{6,15}") then fuccess(none)
    else
      ChessmenHandover.make(number, Some("my-games")) match
        case None => fuccess(none)
        case Some(pass) =>
          val body = Map("pass" -> Seq(pass))
          val viaDirect = direct.map((url, host) => ws.url(s"${url.stripSuffix("/")}$path").withVirtualHost(host))
          val viaSite = Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$path"))
          def attempt(rs: List[play.api.libs.ws.StandaloneWSRequest]): Fu[Option[Info]] = rs match
            case Nil => fuccess(none)
            case r :: more =>
              r.withRequestTimeout(3.seconds)
                .post(body)
                .map: res =>
                  if res.status == 200 then read(Json.parse(res.body[String])) else none
                .recover { case _: Exception => none }
                .flatMap:
                  case None if more.nonEmpty => attempt(more)
                  case found =>
                    if found.isEmpty then logger.info("My games info of a member not answered by the site")
                    fuccess(found)
          attempt(viaDirect.toList ::: viaSite.toList)

  private def read(js: JsValue): Option[Info] =
    (js \ "ok")
      .asOpt[Boolean]
      .filter(identity)
      .map: _ =>
        Info(
          limit = (js \ "limit").asOpt[Int].filter(_ >= 0) | 0,
          tab = (js \ "tab").asOpt[Boolean] | false,
          titles = (js \ "titles")
            .asOpt[Map[String, String]]
            .orZero
            .collect { case (g, t) if g.matches(gameId) && t.trim.nonEmpty => g -> t.trim.take(60) },
          reviewed = (js \ "reviewed").asOpt[List[String]].orZero.filter(_.matches(gameId)).toSet
        )

object ChessmenMyGamesInfo:
  /* limit: the newest finished games shown, 0 = all. tab: the player has the Chessmen AI tab (the "Reviewed" mark and
   * filter show only then). */
  case class Info(limit: Int, tab: Boolean, titles: Map[String, String], reviewed: Set[String])
