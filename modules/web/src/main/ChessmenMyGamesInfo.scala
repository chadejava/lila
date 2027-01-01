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
 * Answer: {"ok":true,"limit":100,"tab":true,"titles":{"bZvHAF5x":"My attack"},"reviewed":["bZvHAF5x"]}
 * M-386: also "students":[{"n":"...","name":"...","since":"2026-12-20T00:00:00Z"}] (coaches and assistant coaches, the
 * students they may see today); asked again with "games" it answers the titles of those students' games. */
final class ChessmenMyGamesInfo(ws: StandaloneWSClient, direct: Option[(String, String)])(using Executor):

  import ChessmenMyGamesInfo.{ Info, Student }

  private val logger = lila.log("chessmen")
  private val path = "/api/play/my-games"
  private val gameId = "[A-Za-z0-9]{8}"

  def of(number: String): Fu[Option[Info]] = ask(number, Map.empty)(read)

  /* M-386: the titles of these games of the person's visible students: game id -> student number -> title */
  def studentTitles(number: String, games: List[String]): Fu[Map[String, Map[String, String]]] =
    val ids = games.filter(_.matches(gameId)).distinct.take(200)
    if ids.isEmpty then fuccess(Map.empty)
    else
      ask(number, Map("games" -> Seq(ids.mkString(",")))): js =>
        (js \ "ok").asOpt[Boolean].filter(identity).map: _ =>
          (js \ "titles")
            .asOpt[Map[String, Map[String, String]]]
            .orZero
            .collect { case (g, m) if g.matches(gameId) => g -> m.filter((n, t) => n.matches("[0-9]{6,15}") && t.trim.nonEmpty).view.mapValues(_.trim.take(60)).toMap }
      .dmap(_.orZero)

  private def ask[A](number: String, extra: Map[String, Seq[String]])(parse: JsValue => Option[A]): Fu[Option[A]] =
    if !number.matches("[0-9]{6,15}") then fuccess(none)
    else
      ChessmenHandover.make(number, Some("my-games")) match
        case None => fuccess(none)
        case Some(pass) =>
          val body = Map("pass" -> Seq(pass)) ++ extra
          val viaDirect = direct.map((url, host) => ws.url(s"${url.stripSuffix("/")}$path").withVirtualHost(host))
          val viaSite = Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$path"))
          def attempt(rs: List[play.api.libs.ws.StandaloneWSRequest]): Fu[Option[A]] = rs match
            case Nil => fuccess(none)
            case r :: more =>
              r.withRequestTimeout(3.seconds)
                .post(body)
                .map: res =>
                  if res.status == 200 then parse(Json.parse(res.body[String])) else none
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
          reviewed = (js \ "reviewed").asOpt[List[String]].orZero.filter(_.matches(gameId)).toSet,
          students = (js \ "students")
            .asOpt[List[JsObject]]
            .orZero
            .flatMap: o =>
              for
                n <- (o \ "n").asOpt[String].filter(_.matches("[0-9]{6,15}"))
                name <- (o \ "name").asOpt[String].map(_.trim.take(80)).filter(_.nonEmpty)
                since <- (o \ "since").asOpt[String].flatMap(x => scala.util.Try(java.time.Instant.parse(x)).toOption)
              yield Student(n, name, since)
        )

object ChessmenMyGamesInfo:
  /* limit: the newest finished games shown, 0 = all. tab: the player has the Chessmen AI tab (the "Reviewed" mark and
   * filter show only then). */
  case class Info(
      limit: Int,
      tab: Boolean,
      titles: Map[String, String],
      reviewed: Set[String],
      students: List[Student] = Nil // M-386: a coach's or assistant coach's visible students, by name
  )
  /* M-386: n = the student's number (= Play user id), since = the day coaching started (only games from then on) */
  case class Student(n: String, name: String, since: java.time.Instant)
