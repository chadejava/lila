package lila.web

import java.security.{ MessageDigest, SecureRandom }
import java.util.concurrent.ConcurrentHashMap
import play.api.libs.json.*
import play.api.mvc.{ Cookie, RequestHeader }
import reactivemongo.api.bson.*
import reactivemongo.api.bson.Macros.Annotations.Key

import lila.db.dsl.{ *, given }

/* chessmen: anonymous visitor memory and the hidden guest estimate (TASK #026 phase 2B, milestone 2,
 * lila-fork/docs/GUEST_PERSONALIZATION.md).
 *
 * A visitor without an account gets a random, opaque token in a host-only cookie (cm_guest) the first time they open
 * a puzzle. The server keeps a small profile under the token's SHA-256 (chessmen_guest): never the token itself, no
 * IP, no fingerprint, no account. Without a yes to "remember my progress" the cookie lives for the browser session
 * and the profile 24 hours after the last visit; with a yes, both 90 days after the last visit (TTL index on exp).
 *
 * The estimate (start 300, 100..3000) is never shown, never in HTML, analytics or a public API: only this class and
 * the attempt log see it. It moves only on the first genuine attempt at a distinct puzzle of a calibrated
 * collection (config chessmen.guest.rated-collections): first move right = success, first move wrong = miss,
 * right first move then a wrong one (mate in 2) = miss, right first move then leaving = nothing. Retries, refreshes,
 * repeats of a puzzle and duplicate requests give no evidence. Formula: lila/chessmen/tools/guest_rating_sim.py.
 *
 * Every counted attempt is also written to chessmen_puzzle_attempt (one per visitor and puzzle) for the shadow
 * calibration of puzzle difficulty: it never changes which puzzles are picked. */
final class ChessmenGuest(guestColl: Coll, attemptColl: Coll, val config: ChessmenGuest.Config)(using Executor):

  import ChessmenGuest.{ *, given }

  private val log = lila.log("chessmenGuest")

  def enabled = config.enabled

  /* ---------- cookie and profile ---------- */

  def tokenOf(req: RequestHeader): Option[String] =
    req.cookies.get(cookieName).map(_.value).filter(tokenRegex.matches)

  def has(req: RequestHeader): Boolean = enabled && tokenOf(req).isDefined

  def get(req: RequestHeader): Fu[Option[Profile]] =
    if !enabled then fuccess(none) else tokenOf(req).fold(fuccess(none))(t => byId(hash(t)))

  /* The visitor's profile, made at the first puzzle; the cookie to set when it is new or its life changed. */
  def getOrCreate(req: RequestHeader): Fu[(Profile, Option[Cookie])] =
    tokenOf(req) match
      case Some(token) =>
        byId(hash(token)).flatMap:
          case Some(p) => touch(p).map(_ -> none)
          case None => create(hash(token)).map(_ -> none) // expired on the server: a fresh start, same cookie
      case None =>
        val token = newToken()
        create(hash(token)).map(_ -> cookie(token, persistent = false).some)

  private def byId(id: String): Fu[Option[Profile]] =
    guestColl.one[Profile](bid(id)).recover { case e: Exception =>
      log.warn(s"read ${e.getClass.getSimpleName}")
      none
    }

  private def create(id: String): Fu[Profile] =
    val p = Profile.fresh(id)
    guestColl.update.one(bid(id), p, upsert = true).inject(p).recover { case _: Exception => p }

  // a visit: the life is counted from the last visit; a returning visitor (6 hours away) starts with a comfortable
  // puzzle (one band below what the estimate suggests)
  private def touch(p: Profile): Fu[Profile] =
    val now = nowInstant
    val away = p.seen.isBefore(now.minusSeconds(6 * 3600))
    val q = p.copy(
      seen = now,
      exp = now.plusSeconds(lifeSeconds(p.persistent)),
      band = if away then startBand(p.est, config.maxBand) else p.band,
      streak = if away then 0 else p.streak,
      struggles = if away then 0 else p.struggles
    )
    save(q)

  private def save(p: Profile): Fu[Profile] =
    guestColl.update.one(bid(p.id), p, upsert = true).inject(p).recover { case e: Exception =>
      log.warn(s"save ${e.getClass.getSimpleName}")
      p
    }

  def cookie(token: String, persistent: Boolean): Cookie =
    Cookie(
      cookieName,
      token,
      maxAge = Option.when(persistent)(persistDays * 24 * 3600),
      path = "/",
      domain = none, // host-only: never sent to another chess.men site (dev and production stay apart)
      secure = config.secure,
      httpOnly = true,
      sameSite = Cookie.SameSite.Lax.some
    )

  /* ---------- the adaptive pick ---------- */

  /* What tbase needs to choose the next puzzle: the band, the starter rule (first card: the 21 rook edge mates;
   * the first five distinct puzzles: the 39 starters) and the last 30 puzzles. */
  def pickFor(p: Option[Profile]): Pick = p match
    case None => Pick(1, "first".some, Nil)
    case Some(p) =>
      val starter = if p.offers == 0 then "first".some else if p.offers < 5 then "yes".some else none
      Pick(p.band, starter, p.recent)

  /* "Try an easier position": one band down before the next pick (milestone 3 shows the button). */
  def easier(p: Profile): Fu[Profile] =
    save(p.copy(band = (p.band - 1).atLeast(1), streak = 0, struggles = 0))

  /* ---------- the puzzle page and the moves ---------- */

  /* A puzzle page was opened: it becomes the current attempt (once; a refresh changes nothing). */
  def opened(p: Profile, js: JsObject): Fu[Profile] =
    puzzleOf(js) match
      case None => fuccess(p)
      case Some(pz) if p.cur.exists(c => c.puzzle == pz.id && !c.done) => fuccess(p)
      case Some(pz) =>
        val distinct = !p.recent.contains(pz.id)
        save:
          p.copy(
            cur = Current(pz.id, pz.collection, pz.band, nowMillis, none, done = false, solved = false).some,
            recent = (pz.id :: p.recent.filterNot(_ == pz.id)).take(recentSize),
            offers = if distinct then p.offers + 1 else p.offers
          )

  /* The API's answer to a move of the current puzzle. Returns the updated profile and what the page may know
   * (whether to ask "remember my progress"; never the estimate). */
  def moved(p: Profile, puzzleId: Int, answer: JsObject, gpc: Boolean): Fu[(Profile, JsObject)] =
    p.cur.filter(_.puzzle == puzzleId) match
      case None => fuccess(p -> Json.obj())
      case Some(c) =>
        val finished = (answer \ "finished").asOpt[Boolean].has(true)
        val outcome = (answer \ "outcome").asOpt[String]
        val solved = finished && outcome.has("solved")
        val firstOk = (answer \ "firstMoveCorrect").asOpt[Boolean]
        // the first genuine attempt: decided by the first move, or (right first move) by the end of the puzzle
        val result: Option[(Boolean, Boolean, Boolean)] = // (success, firstMoveCorrect, completed)
          if c.done then none
          else
            c.firstOk match
              case None =>
                firstOk match
                  case Some(false) => (false, false, false).some
                  case Some(true) if solved => (true, true, true).some
                  case _ => none
              case Some(true) if finished => (solved, true, solved).some
              case _ => none
        val waiting = !c.done && c.firstOk.isEmpty && firstOk.has(true) && !finished
        val c2 = c.copy(
          firstOk = if waiting then true.some else c.firstOk,
          done = c.done || result.isDefined,
          solved = c.solved || solved
        )
        val p2 = p.copy(cur = c2.some, solved = if solved && !c.solved then p.solved + 1 else p.solved)
        result
          .fold(fuccess(p2)): (success, fmc, completed) =>
            record(p2, c, success, fmc, completed)
          .flatMap(save)
          .map: p3 =>
            val ask = solved && p3.consent.isEmpty && !gpc && config.askConsent
            p3 -> Json.obj("ask" -> ask).add("milestone" -> milestone(p, p3))

  // 3, 5 and 10 first-try successes in a row (milestone 3 shows them); only once, when reached
  private def milestone(before: Profile, after: Profile): Option[Int] =
    List(3, 5, 10).find(n => after.streakAll == n && before.streakAll < n)

  private def record(p: Profile, c: Current, success: Boolean, fmc: Boolean, completed: Boolean): Fu[Profile] =
    if p.counted.contains(c.puzzle) then fuccess(p) // a puzzle gives evidence once per visitor
    else
      val rated = config.ratedCollections.contains(c.collection)
      val attempt = bdoc(
        "_id" -> s"${pseudonym(p.id)}:${c.puzzle}",
        "g" -> pseudonym(p.id),
        "puzzle" -> c.puzzle,
        "collection" -> c.collection,
        "seedBand" -> c.band,
        "est" -> math.round(p.est),
        "w" -> p.weight,
        "firstMoveCorrect" -> fmc,
        "completed" -> completed,
        "success" -> success,
        "ms" -> math.min(math.max(nowMillis - c.at, 0L), 3600_000L),
        "at" -> nowInstant,
        "alg" -> algorithm,
        "mode" -> (if rated then "rated" else "record")
      )
      // the unique _id makes a repeated request a no-op: only the first insert changes the estimate
      attemptColl.insert
        .one[Bdoc](attempt)
        .map(_ => true)
        .recover { case e: Exception =>
          if !Option(e.getMessage).exists(_.contains("E11000")) then log.warn(s"attempt ${e.getClass.getSimpleName}")
          false
        }
        .map: inserted =>
          val counted = (c.puzzle :: p.counted).take(countedSize)
          val streakAll = if success then p.streakAll + 1 else 0
          if !inserted then p.copy(counted = counted)
          else if !rated then p.copy(counted = counted, firstTry = p.firstTry + (if success then 1 else 0))
          else
            val (est, weight, sum) = Rating.update(p.est, p.weight, p.sum, bandStrength(c.band), success)
            val (band, streak, struggles) = Bands.after(p.band, p.streak, p.struggles, success, config.maxBand)
            p.copy(
              counted = counted,
              est = est,
              weight = weight,
              sum = sum,
              band = band,
              streak = streak,
              struggles = struggles,
              streakAll = streakAll,
              firstTry = p.firstTry + (if success then 1 else 0)
            )

  /* ---------- consent: "remember my progress on this device" ---------- */

  def remember(req: RequestHeader, yes: Boolean): Fu[Option[Cookie]] =
    tokenOf(req).filter(_ => enabled) match
      case None => fuccess(none)
      case Some(token) =>
        byId(hash(token)).flatMap:
          case None => fuccess(none)
          case Some(p) =>
            val now = nowInstant
            save(
              p.copy(
                consent = (if yes then "yes" else "no").some,
                persistent = yes,
                exp = now.plusSeconds(lifeSeconds(yes))
              )
            ).inject(cookie(token, persistent = yes).some)

  /* ---------- web.chess.men: the same visitor on the C# home page (host-only cookies, server handoff) ---------- */

  private val handoffs = ConcurrentHashMap[String, (String, Long)]()

  /* Chess Stream asks (signed) for a one-time token for its visitor's cookie hash; valid 60 seconds, used once. */
  def handoffStart(webHash: String): Option[String] =
    Option.when(enabled && hexRegex.matches(webHash)):
      if handoffs.size > 10000 then handoffs.entrySet.removeIf(_.getValue._2 < nowMillis)
      val t = newToken()
      handoffs.put(t, webHash -> (nowMillis + 60_000))
      t

  /* The browser arrives with the token: this visitor's profile is linked to the web.chess.men cookie hash. */
  def handoffFinish(req: RequestHeader, token: String): Fu[Option[Cookie]] =
    Option(handoffs.remove(token)).filter(_._2 > nowMillis).map(_._1) match
      case None => fuccess(none)
      case Some(webHash) =>
        getOrCreate(req).flatMap: (p, newCookie) =>
          guestColl.update
            .one(bdoc("web" -> webHash, "_id" -> bdoc("$ne" -> p.id)), bdoc("$unset" -> bdoc("web" -> true)), multi = true)
            .recover { case _: Exception => () }
            .flatMap(_ => save(p.copy(web = webHash.some)))
            .inject(newCookie)

  def byWeb(webHash: String): Fu[Option[Profile]] =
    if !enabled || !hexRegex.matches(webHash) then fuccess(none)
    else guestColl.one[Profile](bdoc("web" -> webHash)).recover { case _: Exception => none }

object ChessmenGuest:

  case class Config(
      enabled: Boolean,
      ratedCollections: Set[String],
      maxBand: Int,
      askConsent: Boolean,
      secure: Boolean
  )

  val cookieName = "cm_guest"
  val algorithm = "guest-1"
  private val persistDays = 90
  private val recentSize = 30
  private val countedSize = 500
  private val tokenRegex = "[A-Za-z0-9_-]{32}".r
  private val hexRegex = "[0-9a-f]{64}".r
  private val random = SecureRandom()

  def lifeSeconds(persistent: Boolean): Long = if persistent then persistDays * 24 * 3600L else 24 * 3600L

  def newToken(): String =
    val bytes = new Array[Byte](24)
    random.nextBytes(bytes)
    java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  def hash(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8")).map("%02x".format(_)).mkString

  // the attempt log's visitor id: not the profile key (a log line cannot be turned back into a cookie or a profile)
  private def pseudonym(id: String): String = hash(s"attempt:$id").take(16)

  /* What leaves lila for a browser: never the seeded band, the starter tag or the first-move flag. */
  def publicJs(js: JsObject): JsObject = js - "band" - "starter" - "firstMoveCorrect"

  case class Pick(band: Int, starter: Option[String], recent: List[Int]):
    def query: String =
      s"&band=$band" + starter.so(s => s"&starter=$s") +
        (if recent.isEmpty then "" else s"&recent=${recent.take(30).mkString(",")}")

  case class Puzzle(id: Int, collection: String, band: Int)

  def puzzleOf(js: JsObject): Option[Puzzle] =
    for
      id <- (js \ "id").asOpt[Int]
      if (js \ "goal").asOpt[String].has("mate")
      collection <- (js \ "collection" \ "key").asOpt[String]
    yield Puzzle(id, collection, (js \ "band").asOpt[Int].filter(b => b >= 1 && b <= 5) | 3)

  case class Current(
      puzzle: Int,
      collection: String,
      band: Int,
      at: Long,
      firstOk: Option[Boolean],
      done: Boolean,
      solved: Boolean
  )

  case class Profile(
      @Key("_id") id: String,
      persistent: Boolean,
      consent: Option[String],
      est: Double,
      weight: Double,
      sum: Double,
      band: Int,
      streak: Int,
      struggles: Int,
      streakAll: Int,
      recent: List[Int],
      counted: List[Int],
      offers: Int,
      solved: Int,
      firstTry: Int,
      cur: Option[Current],
      web: Option[String],
      created: Instant,
      seen: Instant,
      exp: Instant
  )

  object Profile:
    def fresh(id: String): Profile =
      val now = nowInstant
      Profile(id, false, none, Rating.start, 0, 0, 1, 0, 0, 0, Nil, Nil, 0, 0, 0, none, none, now, now,
        now.plusSeconds(lifeSeconds(false)))

  private given BSONDocumentHandler[Current] = Macros.handler
  private given BSONDocumentHandler[Profile] = Macros.handler

  /* provisional challenge strength of a seeded band (TASK #026 milestone 1) */
  def bandStrength(band: Int): Double = band match
    case 1 => 200
    case 2 => 400
    case 3 => 650
    case 4 => 950
    case _ => 1300

  // a returning visitor starts one band below what the estimate suggests
  def startBand(est: Double, cap: Int): Int =
    val b = if est < 450 then 1 else if est < 700 then 2 else 3
    (b - 1).atLeast(1).atMost(cap)

  /* The guest estimate, exactly as simulated in lila/chessmen/tools/guest_rating_sim.py (accepted 2026-12-17). */
  object Rating:
    val start = 300.0
    private val low = 100.0
    private val high = 3000.0
    private val priorWeight = 1.0
    private val provisionalUntil = 3.0
    val puzzleWeight = 0.2
    private val maxStep = 50.0
    private val ceilingAbove = 600.0

    /* (estimate, weight, provisional sum) after one puzzle result against a challenge of this strength */
    def update(est: Double, weight: Double, sum: Double, strength: Double, success: Boolean): (Double, Double, Double) =
      val w = puzzleWeight
      val score = if success then 1.0 else 0.0
      if weight < provisionalUntil then
        val perf = strength + 400.0 * (2 * score - 1)
        val s2 = sum + w * perf
        val w2 = weight + w
        (clamp((priorWeight * start + s2) / (priorWeight + w2)), w2, s2)
      else
        val expected = 1.0 / (1.0 + math.pow(10, (strength - est) / 400.0))
        val k = math.max(16.0, 64.0 / (1.0 + (weight - provisionalUntil) / 10.0))
        val raw = (k * (w / puzzleWeight) * (score - expected)).max(-maxStep).min(maxStep)
        val step = if raw > 0 then raw.min(strength + ceilingAbove - est).max(0.0) else raw
        (clamp(est + step), weight + w, sum)

    private def clamp(v: Double) = v.max(low).min(high)

  /* Recent results move the band: up after two first-try successes in a row (never above the cap), down after two
   * misses in a row. */
  object Bands:
    def after(band: Int, streak: Int, struggles: Int, success: Boolean, cap: Int): (Int, Int, Int) =
      if success then
        if streak + 1 >= 2 && band < cap then (band + 1, 0, 0) else (band, streak + 1, 0)
      else if struggles + 1 >= 2 then ((band - 1).atLeast(1), 0, 0)
      else (band, 0, struggles + 1)
