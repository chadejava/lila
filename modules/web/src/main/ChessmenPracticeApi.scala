package lila.web

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyReadables.*
import play.api.libs.ws.DefaultBodyWritables.*
import play.api.libs.ws.{ StandaloneWSClient, StandaloneWSRequest }

/* chessmen: client of the chess.men practice API (contract: PRACTICE_API.md in the lila-fork notes).
 *
 * The API is a separate, private service (chess.college / tbase.chess.stream). lila only knows its
 * public URL (config chessmen.practice-api): no credential, no database. Players' browsers never call
 * it; they call lila (/position/...), and this class forwards. Any failure or timeout = None, and the
 * pages fall back to the built-in positions (ChessmenPractice.winning).
 *
 * direct (config chessmen.practice-api-direct + practice-api-host): the same API on the local network, without
 * Cloudflare (0.2 s instead of 0.5 to 3 s on dev, 2026-12-13). Tried first; the public URL when it fails. */
final class ChessmenPracticeApi(
    ws: StandaloneWSClient,
    endpoint: Option[String],
    direct: Option[(String, String)] = None,
    // chessmen: curated collections offered on the home card and as puzzles (TASK #018, config
    // chessmen.practice-collections, e.g. "sam-loyd"; empty = none: the API never sends a composition then)
    collections: List[String] = Nil
)(using Executor):

  private val timeout = 3.seconds
  private val directTimeout = 2.seconds

  /* the direct request (url, virtual host), then the public one */
  private def requests(query: String, ci: Boolean = false): List[StandaloneWSRequest] =
    // ci: Chess Intelligence, its own handler next to the practice API (ci.ashx instead of chessmen.ashx)
    def at(url: String) = if ci then url.replace("/chessmen.ashx", "/ci.ashx") else url
    direct.toList.map((url, host) => ws.url(s"${at(url)}?$query").withVirtualHost(host).withRequestTimeout(directTimeout)) :::
      endpoint.toList.map(url => ws.url(s"${at(url)}?$query").withRequestTimeout(timeout))

  def enabled = endpoint.isDefined

  /* goal: "win" (default), "draw" (hold a drawn position), "save" (defend a lost one) or "mate" (a puzzle of the
   * configured collections). hero: the home card, where a collection may take its configured share of the picks.
   * collection (TASK #025): "Another puzzle" stays in the puzzle's own collection when it is one of the configured
   * ones (else all of them, as before). */
  def random(
      exclude: Int,
      goal: String = "win",
      hero: Boolean = false,
      collection: Option[String] = None
  ): Fu[Option[JsObject]] =
    val g = if goal == "draw" || goal == "save" || goal == "mate" then goal else "win"
    val withCollections = collections.nonEmpty && (hero && g == "win" || g == "mate")
    if g == "mate" && !withCollections then fuccess(none)
    else
      val asked = collection.filter(c => g == "mate" && collections.contains(c)).fold(collections)(List(_))
      val c = if withCollections then s"&collections=${asked.mkString(",")}" else ""
      getPosition(s"action=random&goal=$g&exclude=$exclude$c")

  /* chessmen: a composition of a collection that is not configured here is "not found" (TASK #031): unpublished
   * books stay unreachable by id even if the practice API would serve them (the live tbase refuses them as well). */
  def position(id: Int): Fu[Option[JsObject]] =
    getPosition(s"action=position&id=$id").map:
      _.filter: js =>
        (js \ "source").asOpt[String] != Some("composition") ||
          (js \ "collection" \ "key").asOpt[String].exists(collections.contains)

  /* chessmen: a puzzle for a visitor without an account (TASK #026 phase 2B): tbase picks by the visitor's band,
   * the starter rule and the last puzzles, among the calibrated collections only. The answer keeps the seeded band
   * and the starter tag: callers pass it through ChessmenGuest.publicJs before it reaches a browser. */
  def guestPick(exclude: Int, pick: ChessmenGuest.Pick, among: Set[String]): Fu[Option[JsObject]] =
    if among.isEmpty then fuccess(none)
    else getPosition(s"action=random&goal=mate&exclude=$exclude&collections=${among.toList.sorted.mkString(",")}${pick.query}")

  /* The home card of a first visit (no guest cookie): one of the 21 rook edge mates, fetched in advance like
   * homePosition (the home page of a first visit is shared for a second by HomeCache). */
  @volatile private var starterReady: Option[JsObject] = None
  @volatile private var starterRefilling = false

  def starterCard(among: Set[String]): Fu[Option[JsObject]] =
    val first = ChessmenGuest.Pick(1, "first".some, Nil)
    starterReady match
      case Some(js) =>
        starterReady = None
        starterRefill(js, among)
        fuccess(js.some)
      case None =>
        guestPick(0, first, among).map: js =>
          js.foreach(starterRefill(_, among))
          js

  private def starterRefill(shown: JsObject, among: Set[String]): Unit =
    if !starterRefilling then
      starterRefilling = true
      guestPick((shown \ "id").asOpt[Int] | 0, ChessmenGuest.Pick(1, "first".some, Nil), among)
        .recover { case _: Exception => none }
        .foreach: next =>
          starterReady = next
          starterRefilling = false

  /* The player's move, forwarded as is (JSON text). Status and body of the API answer. */
  def move(body: String): Fu[(Int, String)] = postJson("action=move", body)

  /* chessmen: lessons (docs/LESSON_PLAYER.md). The lesson's chapters (start, intro, goal; never the rules or the
   * answers), and the student's move in a chapter, forwarded as is. key and lang are checked by the caller. */
  def lesson(key: String, lang: String): Fu[Option[JsObject]] =
    getField(s"action=lesson&key=$key&lang=$lang", "lesson")

  def lessonMove(body: String): Fu[(Int, String)] = postJson("action=lesson-move", body)

  /* chessmen: CM-P037 A3. granted: the player opened this students-only lesson with chess.men's ticket, so tbase
   * may serve it (header X-Chessmen-Lesson-Access; tbase accepts it only from our servers). Unlike the other calls,
   * the public address is tried only when the direct one cannot be reached: a "not found" stays not found.
   * The lesson: Right(json); Left(404) = not found (or not for this player); Left(other) = tbase is resting. */
  def lessonFor(key: String, lang: String, granted: Boolean): Fu[Either[Int, JsObject]] =
    def get(reqs: List[StandaloneWSRequest]): Fu[Either[Int, JsObject]] = reqs match
      case Nil => fuccess(Left(503))
      case req :: rest =>
        req
          .addHttpHeaders(grantHeader(granted)*)
          .get()
          .map: res =>
            if res.status == 200 then
              Json
                .parse(res.body[String])
                .asOpt[JsObject]
                .flatMap(js => (js \ "lesson").asOpt[JsObject])
                .toRight(503)
            else Left(res.status)
          .recover { case _: Exception => Left(0) }
          .flatMap:
            case Left(0) if rest.nonEmpty => get(rest)
            case Left(0) => fuccess(Left(503))
            case found => fuccess(found)
    get(requests(s"action=lesson&key=$key&lang=$lang"))

  def lessonMove(body: String, granted: Boolean): Fu[(Int, String)] =
    postJson("action=lesson-move", body, headers = grantHeader(granted))

  private def grantHeader(granted: Boolean): List[(String, String)] =
    if granted then List("X-Chessmen-Lesson-Access" -> "granted") else Nil

  /* chessmen: Play with Artificial Intelligence (TASK #011, lila-fork/docs/CHESS_INTELLIGENCE.md). Chess
   * Intelligence is its own handler next to the practice API (ci.ashx instead of chessmen.ashx). A practice
   * session (no account, no personal data), and the AI Player's choice among the browser's Stockfish candidates.
   * The developer numbers are never asked for here: "diagnostics" is always false. */
  def aiSession: Fu[(Int, String)] = postJson("action=session", "{}", ci = true)

  def aiMove(body: String): Fu[(Int, String)] =
    scala.util.Try(Json.parse(body)).toOption.flatMap(_.asOpt[JsObject]) match
      case None => fuccess(400 -> Json.obj("ok" -> false, "code" -> "body", "error" -> "Bad request.").toString)
      case Some(js) =>
        postJson("action=select", ChessmenPracticeApi.browserAiBody(js).toString, ci = true)

  /* chessmen: M-153, a move of the practice page's AI Player at Strong (expert) or Human (`human`, the level the
   * controller found); any other strength is refused, so the page cannot pick a level by name */
  def practiceAiMove(body: String, human: String): Fu[(Int, String)] =
    scala.util.Try(Json.parse(body)).toOption.flatMap(_.asOpt[JsObject]) match
      case None => fuccess(400 -> Json.obj("ok" -> false, "code" -> "body", "error" -> "Bad request.").toString)
      case Some(js) =>
        (js \ "difficulty").asOpt[String] match
          case Some(choice @ ("strong" | "human")) =>
            val level = if choice == "strong" then "expert" else human
            postJson(
              "action=select",
              ChessmenPracticeApi.browserAiBody(js ++ Json.obj("difficulty" -> level)).toString,
              ci = true
            )
          case _ => fuccess(400 -> Json.obj("ok" -> false, "code" -> "body", "error" -> "Bad request.").toString)

  private def postJson(
      query: String,
      body: String,
      ci: Boolean = false,
      headers: List[(String, String)] = Nil
  ): Fu[(Int, String)] =
    def post(reqs: List[StandaloneWSRequest]): Fu[(Int, String)] = reqs match
      case Nil => fuccess(503 -> unavailable)
      case req :: rest =>
        req
          .addHttpHeaders(("Content-Type" -> "application/json") :: headers*)
          .post(body)
          .map(res => res.status -> res.body[String])
          .recover { case _: Exception => 0 -> "" }
          .flatMap: (status, text) =>
            if status == 0 then post(rest) else fuccess(status -> text)
    post(requests(query, ci))

  /* Home page: the API takes a moment to answer, so a position is fetched in advance and the next visitor gets it
   * at once; while the next one is on its way, the last one is shown again (all lila calls share one IP at the API,
   * at most one call in flight for the home page). */
  @volatile private var ready: Option[ChessmenPractice.Position] = None
  @volatile private var last: Option[ChessmenPractice.Position] = None
  @volatile private var refilling = false

  def homePosition: Fu[ChessmenPractice.Position] =
    ready match
      case Some(pos) =>
        ready = None
        last = pos.some
        refill(pos)
        fuccess(pos)
      case None if refilling && last.isDefined => fuccess(last.get)
      case None =>
        random(0, hero = true).map: js =>
          val pos = js.flatMap(ChessmenPractice.fromApi).getOrElse(ChessmenPractice.ofTheDay())
          last = pos.some
          refill(pos)
          pos

  private def refill(shown: ChessmenPractice.Position): Unit =
    if !refilling then
      refilling = true
      random(~shown.apiId, hero = true)
        .map(_.flatMap(ChessmenPractice.fromApi))
        .recover { case _: Exception => none }
        .foreach: next =>
          ready = next
          refilling = false

  private def getPosition(query: String): Fu[Option[JsObject]] = getField(query, "position")

  private def getField(query: String, field: String): Fu[Option[JsObject]] =
    def get(reqs: List[StandaloneWSRequest]): Fu[Option[JsObject]] = reqs match
      case Nil => fuccess(none)
      case req :: rest =>
        req
          .get()
          .map: res =>
            if res.status == 200 then
              Json.parse(res.body[String]).asOpt[JsObject].flatMap: js =>
                (js \ "ok").asOpt[Boolean].filter(identity).flatMap(_ => (js \ field).asOpt[JsObject])
            else none
          .recover { case _: Exception => none }
          .flatMap:
            case None if rest.nonEmpty => get(rest)
            case found => fuccess(found)
    get(requests(query))

  private val unavailable = """{"ok":false,"error":"Practice is resting. Please come back later.","maintenance":true}"""

object ChessmenPracticeApi:

  /* TASK #024 phase 2: what the browser's /ai page may send to Chess Intelligence. A "ci" block (persona, strategy,
   * algorithm, settings version, game context) is never taken from a browser: it is removed, and the page plays the
   * baseline as before (tbase derives nothing from it). The player's own choices (difficulty, clocks, timing) stay.
   * Diagnostics are never asked for here; the mode is always practice. */
  def browserAiBody(js: JsObject): JsObject =
    (js - "ci") ++ Json.obj("diagnostics" -> false, "mode" -> "practice")
