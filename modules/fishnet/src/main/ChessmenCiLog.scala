package lila.fishnet

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{ AtomicInteger, AtomicLong }
import play.api.libs.json.*
import reactivemongo.api.bson.*

import lila.db.dsl.{ Coll, given }
import lila.db.dsl.*

/* chessmen: the Chess Intelligence decision log (TASK #022 phase 0, lila-fork/docs/CI_OBSERVABILITY.md).
 *
 * One document per AI move (chessmen_ci_move, _id "<game>:<ply, 4 digits>"), one per AI game (chessmen_ci_game,
 * _id = game id), one per CI settings version (chessmen_ci_config) and the writer's counters (chessmen_ci_meta).
 * Everything comes from the decision as it was made: Stockfish's lines and tbase's diagnostics answer. Nothing is
 * searched or chosen again for the log.
 *
 * Never in the move's way: the move is played first, then the log write is started and not waited for. At most
 * `maxPending` writes are open at once; above that a write is dropped and counted. A failed write is counted and
 * never retried or thrown. No player identity is stored: only game ids, positions, moves and numbers.
 *
 * Retention: documents older than `retentionDays` are deleted every 6 hours (by the `at` field, indexed by
 * chessmen/deploy/ci-log-indexes.js). Config chessmen.ai-fallback.decision-log, off unless enabled = true.
 */
final class ChessmenCiLog(
    moveColl: Coll,
    gameColl: Coll,
    configColl: Coll,
    metaColl: Coll,
    val enabled: Boolean,
    retentionDays: Int,
    maxPending: Int
)(using Executor, Scheduler):

  private val log = lila.log("chessmenAi")
  private val pending = AtomicInteger(0)
  private val written = AtomicLong(0)
  private val dropped = AtomicLong(0)
  private val failed = AtomicLong(0)
  // what the last counter flush already added to chessmen_ci_meta
  private val flushed = Array(0L, 0L, 0L)
  @volatile private var lastDropWarn = 0L
  private val knownConfigs = ConcurrentHashMap.newKeySet[String]()
  private val configTried = ConcurrentHashMap[String, java.lang.Long]()
  private val gamesStarted = ConcurrentHashMap[String, java.lang.Long]()

  private def nowMillis = System.currentTimeMillis
  private def now = BSONDateTime(nowMillis)

  /* starts a write without waiting; bounded, counted, never throws */
  private def write(what: String)(f: => Fu[?]): Unit =
    if enabled then
      if pending.incrementAndGet() > maxPending then
        pending.decrementAndGet()
        dropped.incrementAndGet()
        if nowMillis - lastDropWarn > 60000 then
          lastDropWarn = nowMillis
          log.warn(s"cmci ev=dropped what=$what pending=$maxPending dropped=${dropped.get}")
      else
        val started =
          try f
          catch case e: Exception => fufail(e)
        started.onComplete: r =>
          pending.decrementAndGet()
          r match
            case scala.util.Success(_) => written.incrementAndGet()
            // the same move logged twice (a repeated request): the first one stays
            case scala.util.Failure(e) if Option(e.getMessage).exists(_.contains("E11000")) => ()
            case scala.util.Failure(e) =>
              failed.incrementAndGet()
              log.warn(s"cmci ev=failed what=$what error=${e.getClass.getSimpleName}")

  def moveId(gameId: String, ply: Int): String = f"$gameId:$ply%04d"

  def move(gameId: String, ply: Int, doc: BSONDocument): Unit =
    write("move"):
      moveColl.insert.one(BSONDocument("_id" -> moveId(gameId, ply), "g" -> gameId, "ply" -> ply, "at" -> now) ++ doc)

  /* the game's fixed facts, once per game (after a restart: $setOnInsert keeps the first record) */
  def gameStart(gameId: String, doc: BSONDocument): Unit =
    if enabled && gamesStarted.putIfAbsent(gameId, nowMillis) == null then
      if gamesStarted.size > 5000 then gamesStarted.entrySet.removeIf(_.getValue < nowMillis - 6 * 3600 * 1000L)
      write("game"):
        gameColl.update.one(
          BSONDocument("_id" -> gameId),
          BSONDocument("$setOnInsert" -> (BSONDocument("at" -> now) ++ doc)),
          upsert = true
        )

  def gameConfig(gameId: String, configVersion: String): Unit =
    write("game-config"):
      gameColl.update.one(
        BSONDocument("_id" -> gameId),
        BSONDocument("$addToSet" -> BSONDocument("ci.configVersions" -> configVersion))
      )

  def gameEnd(gameId: String, end: BSONDocument): Unit =
    gamesStarted.remove(gameId)
    write("game-end"):
      gameColl.update.one(
        BSONDocument("_id" -> gameId),
        BSONDocument(
          "$set" -> BSONDocument("end" -> (end ++ BSONDocument("at" -> now))),
          "$setOnInsert" -> BSONDocument("at" -> now)
        ),
        upsert = true
      )

  /* TASK #024 phase 2: the logged decisions of one game, for rebuilding its context once after a restart (only the
   * fields the context needs; by _id range, so the _id index serves it) */
  def recoveryDocs(gameId: String): Fu[List[BSONDocument]] =
    moveColl
      .find(
        BSONDocument("_id" -> BSONDocument("$gte" -> s"$gameId:", "$lt" -> s"$gameId;")),
        BSONDocument(
          "ply" -> 1,
          "move.uci" -> 1,
          "candidates.uci" -> 1,
          "candidates.rank" -> 1,
          "candidates.cp" -> 1,
          "candidates.mate" -> 1,
          "candidates.expectedReply" -> 1,
          "timing.category" -> 1,
          "decision.defense.countedLossCp" -> 1,
          "persona.eval" -> 1
        ).some
      )
      .cursor[BSONDocument]()
      .list(400)

  /* TASK #024 phase 2: how a game's context was rebuilt after a restart (on the game document, if it exists) */
  def gameContext(gameId: String, recovery: String, aiMovesBefore: Int, missing: List[Int], personaRecorded: Boolean): Unit =
    write("game-context"):
      gameColl.update.one(
        BSONDocument("_id" -> gameId),
        BSONDocument(
          "$push" -> BSONDocument(
            "contextRecoveries" -> BSONDocument(
              "at" -> now,
              "recovery" -> recovery,
              "aiMovesBefore" -> aiMovesBefore,
              "missingPlies" -> missing.take(40),
              "persona" -> (if personaRecorded then "recorded" else "derived")
            )
          )
        )
      )

  /* TASK #024 phase 2: what tbase said it can play, as lila last read it (for the MCP configuration tool) */
  def capabilities(answer: JsObject): Unit =
    write("capabilities"):
      metaColl.update.one(
        BSONDocument("_id" -> "capabilities"),
        BSONDocument(
          "$set" -> BSONDocument(
            "at" -> now,
            "configVersion" -> (answer \ "configVersion").asOpt[String].getOrElse(""),
            "algorithmVersion" -> (answer \ "algorithmVersion").asOpt[String].getOrElse(""),
            "ci" -> ChessmenCiLog.bson((answer \ "ci").asOpt[JsObject].getOrElse(Json.obj()))
          )
        ),
        upsert = true
      )

  /* Should the settings of this version be fetched from tbase now? Once per version, again after a failure
   * at most once a minute. */
  def needsConfig(version: String): Boolean =
    enabled && version.nonEmpty && !knownConfigs.contains(version) && {
      val last = Option(configTried.get(version)).fold(0L)(_.longValue)
      (nowMillis - last > 60000) && { configTried.put(version, nowMillis); true }
    }

  def config(version: String, answer: JsObject): Unit =
    knownConfigs.add(version)
    write("config"):
      configColl.update.one(
        BSONDocument("_id" -> version),
        BSONDocument(
          "$setOnInsert" -> BSONDocument(
            "fetchedAt" -> now,
            "algorithmVersion" -> (answer \ "algorithmVersion").asOpt[String].getOrElse(""),
            "selector" -> (answer \ "selector").asOpt[String].getOrElse(""),
            "settings" -> ChessmenCiLog.bson((answer \ "settings").asOpt[JsObject].getOrElse(Json.obj()))
          )
        ),
        upsert = true
      )

  // the counters, added up across restarts (each flush adds what is new since the last one)
  private def flushCounters(): Unit =
    val w = written.get
    val d = dropped.get
    val f = failed.get
    val inc = BSONDocument("written" -> (w - flushed(0)), "dropped" -> (d - flushed(1)), "failed" -> (f - flushed(2)))
    flushed(0) = w
    flushed(1) = d
    flushed(2) = f
    metaColl.update
      .one(
        BSONDocument("_id" -> "counters"),
        BSONDocument(
          "$inc" -> inc,
          "$set" -> BSONDocument("updatedAt" -> now, "retentionDays" -> retentionDays, "maxPending" -> maxPending),
          "$setOnInsert" -> BSONDocument("since" -> now)
        ),
        upsert = true
      )
      .recover { case _: Exception => () }

  private def cleanup(): Unit =
    val cutoff = BSONDocument("at" -> BSONDocument("$lt" -> BSONDateTime(nowMillis - retentionDays * 86400000L)))
    for
      m <- moveColl.delete.one(cutoff)
      g <- gameColl.delete.one(cutoff)
    do
      if m.n + g.n > 0 then log.info(s"cmci ev=cleanup moves=${m.n} games=${g.n} retentionDays=$retentionDays")

  if enabled then
    summon[Scheduler].scheduleWithFixedDelay(5.minutes, 5.minutes): () =>
      flushCounters()
    summon[Scheduler].scheduleWithFixedDelay(10.minutes, 6.hours): () =>
      cleanup()

object ChessmenCiLog:

  /* JSON to BSON, keeping whole numbers as integers (lila.db.JSON makes every number a double) */
  def bson(o: JsObject): BSONDocument = BSONDocument(o.fields.map((k, v) => k -> bval(v)))

  def bval(j: JsValue): BSONValue = j match
    case JsString(s) => BSONString(s)
    case JsNumber(n) =>
      if n.isValidInt then BSONInteger(n.toInt)
      else if n.isWhole && n.isValidLong then BSONLong(n.toLong)
      else BSONDouble(n.toDouble)
    case JsBoolean(b) => BSONBoolean(b)
    case o: JsObject => bson(o)
    case JsArray(a) => BSONArray(a.map(bval))
    case _ => BSONNull

  /* A simple phase for the log (lila's rule, not CI's): endgame when at most 6 queens, rooks, bishops and
   * knights are left in all; opening during the first 20 plies otherwise; middlegame after. */
  def phase(fen: String, ply: Int): String =
    val pieces = fen.takeWhile(_ != ' ').count(c => "QRBNqrbn".indexOf(c) >= 0)
    if pieces <= 6 then "endgame" else if ply < 20 then "opening" else "middlegame"
