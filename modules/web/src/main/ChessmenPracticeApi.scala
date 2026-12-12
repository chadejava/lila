package lila.web

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyReadables.*
import play.api.libs.ws.DefaultBodyWritables.*
import play.api.libs.ws.StandaloneWSClient

/* chessmen: client of the chess.men practice API (contract: PRACTICE_API.md in the lila-fork notes).
 *
 * The API is a separate, private service (chess.college / tbase.chess.stream). lila only knows its
 * public URL (config chessmen.practice-api): no credential, no database. Players' browsers never call
 * it; they call lila (/position/...), and this class forwards. Any failure or timeout = None, and the
 * pages fall back to the built-in positions (ChessmenPractice.winning). */
final class ChessmenPracticeApi(ws: StandaloneWSClient, endpoint: Option[String])(using Executor):

  private val timeout = 3.seconds

  def enabled = endpoint.isDefined

  /* goal: "win" (default), "draw" (hold a drawn position) or "save" (defend a lost one) */
  def random(exclude: Int, goal: String = "win"): Fu[Option[JsObject]] =
    val g = if goal == "draw" || goal == "save" then goal else "win"
    getPosition(s"action=random&goal=$g&exclude=$exclude")

  def position(id: Int): Fu[Option[JsObject]] = getPosition(s"action=position&id=$id")

  /* The player's move, forwarded as is (JSON text). Status and body of the API answer. */
  def move(body: String): Fu[(Int, String)] =
    endpoint.fold(fuccess(503 -> unavailable)): url =>
      ws.url(s"$url?action=move")
        .withRequestTimeout(timeout)
        .addHttpHeaders("Content-Type" -> "application/json")
        .post(body)
        .map(res => res.status -> res.body[String])
        .recover { case _: Exception => 503 -> unavailable }

  /* Home page: one random position, kept a few seconds (all lila calls share one IP at the API). */
  @volatile private var homeCache: Option[(Long, ChessmenPractice.Position)] = None

  def homePosition: Fu[ChessmenPractice.Position] =
    val now = nowMillis
    homeCache match
      case Some((at, pos)) if now - at < 5000 => fuccess(pos)
      case _ =>
        random(0).map: js =>
          val pos = js.flatMap(ChessmenPractice.fromApi).getOrElse(ChessmenPractice.ofTheDay())
          homeCache = (now -> pos).some
          pos

  private def getPosition(query: String): Fu[Option[JsObject]] =
    endpoint.fold(fuccess(none[JsObject])): url =>
      ws.url(s"$url?$query")
        .withRequestTimeout(timeout)
        .get()
        .map: res =>
          if res.status == 200 then
            Json.parse(res.body[String]).asOpt[JsObject].flatMap: js =>
              (js \ "ok").asOpt[Boolean].filter(identity).flatMap(_ => (js \ "position").asOpt[JsObject])
          else none
        .recover { case _: Exception => none }

  private val unavailable = """{"ok":false,"error":"Practice is resting. Please come back later.","maintenance":true}"""
