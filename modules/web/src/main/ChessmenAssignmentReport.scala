package lila.web

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyWritables.*
import play.api.libs.ws.StandaloneWSClient

import lila.common.Bus

/* chessmen: CM-P037 (lila-fork/docs/reports/CM-P037_A1_REPORT.md), the end of a coach's assignment game.
 * When a game whose persona carries an assignment ticket ends, lila tells Chess Stream: a pass signed with lila's
 * hand-over key (act "assignment-result") with the ticket, the game, the member's result and the plies, POSTed to
 * <chessmen.site-url>/api/coach/assignment-result. Chess Stream decides whether it counts; lila keeps no count.
 * A lost report is not a loss: Chess Stream also reconciles open attempts from the progress API.
 * CM-P037 A4: for a thematic opening (the persona has a steer line) also "m", the game's first 40 plies in UCI
 * (castling as e1g1), so Chess Stream can tell whether the game reached the opening and where it left the line. */
final class ChessmenAssignmentReport(ws: StandaloneWSClient, direct: Option[(String, String)])(using
    ec: Executor,
    scheduler: Scheduler
):
  private val retries = List(5.seconds, 30.seconds, 2.minutes)
  private val logger = lila.log("chessmen")

  Bus.sub[lila.core.game.FinishGame]:
    case lila.core.game.FinishGame(game, _) => onEnd(game)

  private def onEnd(game: lila.core.game.Game): Unit =
    if game.aiLevel.isDefined && ChessmenHandover.canSend then
      lila.core.chessmenAi
        .personaOf(game.id.value)
        .foreach:
          _.flatMap(p => p.assignment.map(p -> _)).foreach: (p, ticket) =>
            val memberColor = if p.aiColor == "white" then chess.Color.Black else chess.Color.White
            game.player(memberColor).userId.map(_.value).filter(_.matches("[0-9]{6,15}")).foreach: number =>
              val result =
                if game.aborted then "aborted"
                else game.winnerColor.fold("draw")(c => if c == memberColor then "won" else "lost")
              val fields = Json.obj(
                "t" -> ticket,
                "g" -> game.id.value,
                "r" -> result,
                "p" -> game.playedPlies.value,
                "s" -> game.status.name
              ) ++ (if p.steer.isEmpty then Json.obj()
                    else
                      chess.format
                        .UciDump(game.sans.take(40), none, game.variant, legacyStandardCastling = true)
                        .toOption
                        .fold(Json.obj())(ms => Json.obj("m" -> ms.mkString(" "))))
              send(number, fields, game.id.value, retries)

  /* CM-P037 A3: a chapter of a coach's lesson assignment was solved (tbase said so in its answer to lila). */
  def lessonChapter(number: String, ticket: String, lessonKey: String, chapter: String, playChapters: List[String]): Unit =
    if ChessmenHandover.canSend && playChapters.nonEmpty then
      val fields = Json.obj("t" -> ticket, "k" -> lessonKey, "c" -> chapter, "p" -> playChapters.mkString(","))
      send(number, fields, s"lesson $lessonKey $chapter", retries, "lesson-result", "/api/coach/lesson-result")

  private def send(
      number: String,
      fields: JsObject,
      gameId: String,
      left: List[FiniteDuration],
      act: String = "assignment-result",
      path: String = "/api/coach/assignment-result"
  ): Unit =
    ChessmenHandover.make(number, Some(act), fields) match
      case None => logger.warn(s"Assignment result of $gameId not sent: no hand-over key")
      case Some(pass) =>
        post(pass, path)
          .map(_ => logger.info(s"Assignment result of $gameId sent"))
          .recover { case e: Exception =>
            left match
              case next :: rest =>
                logger.info(s"Assignment result of $gameId not sent (${e.getMessage}), again in $next")
                scheduler.scheduleOnce(next)(send(number, fields, gameId, rest, act, path))
              case Nil => logger.warn(s"Assignment result of $gameId not sent (${e.getMessage}), given up")
          }

  private def post(pass: String, path: String): Funit =
    val body = Map("pass" -> Seq(pass))
    val viaDirect = direct.map((url, host) => ws.url(s"${url.stripSuffix("/")}$path").withVirtualHost(host))
    val viaSite = Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$path"))
    (viaDirect.toList ::: viaSite.toList) match
      case Nil => fufail("no chess.men site address")
      case first :: rest =>
        def attempt(r: play.api.libs.ws.StandaloneWSRequest, others: List[play.api.libs.ws.StandaloneWSRequest]): Funit =
          r.withRequestTimeout(10.seconds)
            .post(body)
            .flatMap: res =>
              if res.status == 200 then funit
              else fufail(s"status ${res.status}")
            .recoverWith { case e: Exception =>
              others match
                case next :: more => attempt(next, more)
                case Nil => fufail(e.getMessage)
            }
        attempt(first, rest)
