package lila.fishnet

import java.util.concurrent.ConcurrentHashMap
import play.api.libs.json.*
import play.api.libs.ws.JsonBodyWritables.*
import play.api.libs.ws.JsonBodyReadables.*
import play.api.libs.ws.{ StandaloneWSClient, StandaloneWSRequest }

import lila.common.{ Bus, LilaFuture }
import lila.core.chessmenAi
import lila.core.round.{ RoundBus, Tell }

/* chessmen: plays the moves of Chess Intelligence opponents in Quick Pairing games (TASK #011 phase 2).
 *
 * On the AI's turn: the game's moves go to the local Stockfish pool (candidate lines), the candidates go to
 * Chess Intelligence on tbase (ci.ashx, the move choice and the thinking time), then lila waits the rest of
 * the thinking time without a thread or an engine (LilaFuture.delay) and hands the move to the game with the
 * position signature, like a fishnet move: the game refuses it if the position changed meanwhile, and checks
 * its legality and the AI's clock. Everything happens on the server; the human's browser plays no part.
 *
 * A failure (engine, queue, tbase) is tried again a few times; when the AI still cannot move, it resigns, so no
 * game is left with a silent opponent. A refused input (BadInput) is not tried again: it would fail the same way.
 * Each failure is logged as technical, apart from a real loss on time.
 *
 * Castling: lila's move list writes it as king takes rook (e8h8, the fishnet form); Stockfish in standard mode
 * wants e8g8, and refuses the whole position otherwise. The game's SAN list tells which moves are castles.
 */
final class ChessmenAiPlayer(
    pool: ChessmenEnginePool,
    ws: StandaloneWSClient,
    uciMemo: lila.core.game.UciMemo,
    endpoints: List[(String, Option[String])], // ci.ashx URLs, with the virtual host of a direct one
    maxGames: Int,
    multiPv: Int,
    searchMs: Map[String, Int],
    attempts: Int,
    diagnostics: Boolean // one "cmai ev=move" line per AI move at info level (else debug)
)(using Executor, Scheduler):

  private val log = lila.log("chessmenAi")

  // games with an AI move in the last 10 minutes: the concurrent AI game count for the capacity check
  private val active = ConcurrentHashMap[GameId, Long]()
  private val sessions = ConcurrentHashMap[GameId, (String, String)]()
  // "gameId:ply" of the moves being worked on: a second request for the same move is ignored
  private val inFlight = ConcurrentHashMap[String, java.lang.Boolean]()
  // per game: the kind of the AI's last move and the reply its line expected (for CI's thinking rhythm)
  private val lastMoves = ConcurrentHashMap[GameId, ChessmenAiPlayer.Previous]()
  // per game: why the AI resigned, when it was a technical failure
  private val technical = ConcurrentHashMap[GameId, String]()
  @volatile private var failedUntil = 0L

  def activeGames: Int =
    val cutoff = nowMillis - 10 * 60 * 1000
    active.entrySet.removeIf(_.getValue < cutoff)
    active.size

  /* Can another AI game start now? Engine queue below half, game limit, no failure in the last minute. */
  def capacity(): Boolean =
    nowMillis > failedUntil && pool.queueLength * 2 < pool.queueCapacity && activeGames < maxGames

  def apply(game: Game): Funit =
    game.aiLevel.filter(chessmenAi.is).so: level =>
      active.put(game.id, nowMillis)
      val key = s"${game.id}:${game.ply.value}"
      if inFlight.putIfAbsent(key, java.lang.Boolean.TRUE) != null then
        log.debug(s"game=${game.id} ply=${game.ply.value}: move already requested")
        funit
      else play(game, level, 1, nowMillis).addEffectAnyway(inFlight.remove(key))

  def finished(game: Game): Unit =
    if chessmenAi.isCi(game.aiLevel) then
      active.remove(game.id)
      sessions.remove(game.id)
      inFlight.keySet.removeIf(_.startsWith(s"${game.id}:"))
      lastMoves.remove(game.id)
      val tech = Option(technical.remove(game.id))
      val aiColor = game.players.find(_.isAi).map(_.color)
      val result = game.winnerColor match
        case None => "draw"
        case Some(c) if aiColor.contains(c) => "ai-won"
        case _ => "ai-lost"
      val status = game.status.toString
      // why the game ended, for the reports: a technical resignation is never counted as a normal one
      val normal = status match
        case "Mate" => "checkmate"
        case "Resign" => if result == "ai-won" then "human-resigned" else "ai-resigned"
        case "Outoftime" => if result == "ai-won" then "human-timeout" else "ai-timeout"
        case "Timeout" => "human-left"
        case "Draw" | "Stalemate" => "draw"
        case "Aborted" | "NoStart" => "aborted"
        case other => if game.winnerColor.isEmpty then s"draw-${other.toLowerCase}" else s"other-${other.toLowerCase}"
      val reason = tech | normal
      val level = game.aiLevel.getOrElse(0)
      val clocks = game.clock.so: c =>
        s" aiClockMs=${aiColor.so(col => c.remainingTime(col).millis.toInt)}" +
          s" humanClockMs=${aiColor.so(col => c.remainingTime(!col).millis.toInt)}"
      log.info:
        s"cmai t=${java.time.Instant.now} ev=end game=${game.id} profile=${chessmenAi.profileOf(level)} " +
          s"personality=${chessmenAi.personalityOf(level)} tc=${game.clock.so(_.config.show)} result=$result " +
          s"status=$status reason=$reason plies=${game.ply.value}$clocks"

  private def nowMillis = System.currentTimeMillis

  /* turnStart: when the first attempt for this move began (the AI's clock was already running) */
  private def play(game: Game, level: Int, attempt: Int, turnStart: Long): Funit =
    val aiColor = game.turnColor
    val speed = game.clock.fold("rapid")(c => chessmenAi.speedOf(c.config))
    val movetime = searchMs.getOrElse(speed, 300)
    val clockBefore = game.clock.map(_.remainingTime(aiColor).millis.toInt)
    val previous = Option(lastMoves.get(game.id))
    (for
      moves <- uciMemo.get(game)
      sign <- uciMemo.sign(game)
      std = ChessmenAiPlayer.standardCastling(moves, game.sans)
      found <- pool.search(ChessmenAiPlayer.position(game, moves), multiPv, movetime)
      ciStart = nowMillis
      answer <- choose(game, level, speed, found, ChessmenAiPlayer.Context(std.lastOption, game.sans, previous))
    yield (sign, found, answer, nowMillis - ciStart))
      .flatMap: (sign, found, answer, ciMs) =>
        val waitMs = (answer.thinkingMs - (nowMillis - turnStart)).atLeast(0).atMost(120000)
        lastMoves.put(
          game.id,
          ChessmenAiPlayer.Previous(
            answer.category,
            found.lines.find(_.uci == answer.move).flatMap(_.reply),
            (answer.countedLoss.toList ++ previous.fold(List.empty[Int])(_.losses)).take(6)
          )
        )
        LilaFuture.delay(waitMs.millis):
          fuccess:
            Bus.pub(Tell(game.id, RoundBus.FishnetPlay(chess.format.Uci(answer.move).get, sign)))
            val line =
              s"cmai t=${java.time.Instant.now} ev=move game=${game.id} ply=${game.ply.value} " +
                s"tc=${game.clock.so(_.config.show)} profile=${chessmenAi.profileOf(level)} " +
                s"personality=${chessmenAi.personalityOf(level)} category=${answer.category} " +
                s"tempo=${answer.tempo} flags=${answer.flags} move=${answer.move} rank=${answer.rank} " +
                s"lossCp=${answer.lossCp} budgetMs=${answer.budgetMs} clockBeforeMs=${clockBefore.fold("-")(_.toString)} " +
                s"thinkMs=${answer.thinkingMs} queueMs=${found.queueMs} searchMs=${found.searchMs} ciMs=$ciMs " +
                s"waitMs=$waitMs elapsedMs=${nowMillis - turnStart} retries=${attempt - 1}" + answer.defenseLog
            if diagnostics then log.info(line) else log.debug(line)
      .recoverWith { case e: Exception =>
        val badInput = e.isInstanceOf[ChessmenEnginePool.BadInput]
        if !badInput then failedUntil = nowMillis + 60 * 1000
        if attempt < attempts && !badInput then
          log.info(
            s"cmai t=${java.time.Instant.now} ev=retry game=${game.id} ply=${game.ply.value} attempt=$attempt " +
              s"kind=${ChessmenAiPlayer.failureKind(e)} error=${e.getMessage}"
          )
          LilaFuture.delay((1000 * attempt).millis)(play(game, level, attempt + 1, turnStart))
        else
          val kind = ChessmenAiPlayer.failureKind(e)
          technical.put(game.id, s"technical-$kind")
          log.warn(
            s"cmai t=${java.time.Instant.now} ev=technical game=${game.id} ply=${game.ply.value} " +
              s"aiColor=${aiColor.name} kind=$kind retries=${attempt - 1} error=${e.getMessage}: AI resigns"
          )
          fuccess(Bus.pub(Tell(game.id, RoundBus.ChessmenResignAi)))
      }

  private case class Answer(
      move: String,
      thinkingMs: Int,
      category: String,
      tempo: String,
      flags: String,
      rank: String,
      lossCp: String,
      budgetMs: String,
      countedLoss: Option[Int], // CI-1.3: this move's loss as the next cooldown counts it
      defenseLog: String // CI-1.3 diagnostics for the cmai line ("" when CI did not use the defence)
  )

  private def choose(
      game: Game,
      level: Int,
      speed: String,
      found: ChessmenEnginePool.Result,
      ctx: ChessmenAiPlayer.Context
  ): Fu[Answer] =
    session(game.id).flatMap: (sid, token) =>
      val color = game.turnColor
      val clock = game.clock.map: c =>
        Json.obj(
          "remainingMs" -> c.remainingTime(color).millis.toInt,
          "incrementMs" -> c.config.incrementSeconds.value * 1000,
          "initialMs" -> c.config.limitSeconds.value * 1000
        )
      val body = Json.obj(
        "sessionId" -> sid,
        "sessionToken" -> token,
        "requestId" -> s"${game.id}-${game.ply.value}",
        "gameId" -> game.id.value,
        "fen" -> chess.format.Fen.write(game.chess).value,
        "ply" -> game.ply.value,
        "difficulty" -> chessmenAi.profileOf(level),
        "mode" -> "practice",
        "engine" -> Json.obj(
          "name" -> "Stockfish",
          "depth" -> found.depth,
          "searchTimeMs" -> found.searchMs,
          "scorePerspective" -> "side-to-move"
        ),
        "candidates" -> found.lines
          .distinctBy(_.uci)
          .map { l =>
            Json.obj(
              "move" -> l.uci,
              "score" -> l.mate.fold(Json.obj("type" -> "cp", "value" -> l.cp.getOrElse(0)))(m =>
                Json.obj("type" -> "mate", "value" -> m)
              )
            )
          },
        "timing" -> (Json.obj("timeControl" -> speed, "personality" -> chessmenAi.personalityOf(level)) ++
          clock.fold(Json.obj())(c => Json.obj("clock" -> c)) ++ ctx.timing),
        "diagnostics" -> true // the move's kind and rank for our log; never shown to the player
      ) ++ (if chessmenAi.settings.defense then
              Json.obj(
                "selection" -> Json.obj(
                  "defense" -> true,
                  "recentLosses" -> ctx.previous.fold(List.empty[Int])(_.losses)
                )
              )
            else Json.obj())
      post("action=select", body).flatMap:
        case (200, js) =>
          (js \ "move").asOpt[String] match
            case Some(m) if (js \ "requestId").asOpt[String].contains(s"${game.id}-${game.ply.value}") =>
              val d = js \ "diagnostics"
              val th = d \ "thinking"
              val df = d \ "defense"
              def text(v: JsLookupResult): String =
                v.toOption match
                  case Some(JsString(x)) => if x.isEmpty then "-" else x
                  case Some(JsNumber(n)) => n.toString
                  case Some(JsBoolean(b)) => b.toString
                  case _ => "-"
              fuccess(
                Answer(
                  m,
                  (js \ "thinkingTimeMs").asOpt[Int].getOrElse(0),
                  (th \ "category").asOpt[String] | "",
                  text(th \ "tempo"),
                  text(th \ "flags"),
                  text(d \ "rank"),
                  text(d \ "lossCp"),
                  text(th \ "budgetMs"),
                  (df \ "countedLossCp").asOpt[Int],
                  if (df \ "asked").asOpt[Boolean].contains(true) then
                    s" evalCp=${text(df \ "evalCp")} defense=${text(df \ "mode")} " +
                      s"pool=${text(df \ "poolBefore")}>${text(df \ "poolAfter")} limit=${text(df \ "limit")} " +
                      s"mistakeRate=${text(df \ "mistakeRate")} maxLossCp=${text(df \ "maxLossCp")} " +
                      s"cooldownLeft=${text(df \ "cooldownLeft")} cooldown=${text(df \ "cooldownStrength")} " +
                      s"countedLossCp=${text(df \ "countedLossCp")}"
                  else ""
                )
              )
            case _ => fufail(Exception(s"bad CI answer $js"))
        case (_, js) if (js \ "code").asOpt[String].contains("session") =>
          sessions.remove(game.id)
          fufail(Exception("CI session expired"))
        case (400, js) => fufail(ChessmenEnginePool.BadInput(s"CI 400 ${(js \ "code").asOpt[String] | ""}"))
        case (status, js) => fufail(Exception(s"CI $status ${(js \ "code").asOpt[String] | ""}"))

  /* One CI session per game (the per-session rate limit then counts one game). */
  private def session(id: GameId): Fu[(String, String)] =
    Option(sessions.get(id)) match
      case Some(s) => fuccess(s)
      case None =>
        post("action=session", Json.obj()).flatMap:
          case (200, js) =>
            (for
              sid <- (js \ "sessionId").asOpt[String]
              token <- (js \ "sessionToken").asOpt[String]
            yield sid -> token) match
              case Some(s) =>
                sessions.put(id, s)
                fuccess(s)
              case None => fufail(Exception("bad CI session answer"))
          case (status, _) => fufail(Exception(s"CI session $status"))

  /* the direct endpoint first (local network), then the public one */
  private def post(query: String, body: JsObject): Fu[(Int, JsValue)] =
    def go(eps: List[(String, Option[String])]): Fu[(Int, JsValue)] = eps match
      case Nil => fufail(Exception("CI unreachable"))
      case (url, host) :: rest =>
        val req: StandaloneWSRequest = host.foldLeft(ws.url(s"$url?$query"))(_.withVirtualHost(_))
        req
          .withRequestTimeout(4.seconds)
          .post(body)
          .map(res => res.status -> (scala.util.Try(res.body[JsValue]).toOption | JsNull))
          .recoverWith { case _: Exception => go(rest) }
    go(endpoints)

object ChessmenAiPlayer:

  /* the AI's last move in a game: its kind (CI category) and the reply its line expected */
  case class Previous(category: String, expectedReply: Option[String], losses: List[Int] = Nil)

  /* what CI needs to know about the game so far for the thinking rhythm */
  case class Context(lastMove: Option[String], sans: Seq[chess.format.pgn.SanStr], previous: Option[Previous]):
    def timing: JsObject =
      val reply = for
        prev <- previous
        expected <- prev.expectedReply
        last <- lastMove
      yield if expected == last then "expected" else "unexpected"
      def opt(k: String, v: Option[String]) = v.fold(Json.obj())(x => Json.obj(k -> x))
      Json.obj("lastMoveCapture" -> sans.lastOption.exists(_.value.contains('x'))) ++
        opt("lastMove", lastMove) ++
        opt("opponentReply", reply) ++
        opt("previousCategory", previous.map(_.category).filter(_.nonEmpty))

  /* for the logs and the end reason: what kind of failure made the AI unable to move */
  def failureKind(e: Throwable): String =
    val m = Option(e.getMessage) | ""
    e match
      case _: ChessmenEnginePool.BadInput if m.startsWith("CI") => "ci-refused"
      case _: ChessmenEnginePool.BadInput => "invalid-position"
      case _ if m.contains("engine") || m.contains("bestmove") || m == "no lines" => "engine-failure"
      case _ if m.startsWith("CI") || m.startsWith("bad CI") => "ci-failure"
      case _ => "other"

  /* The UCI position command's argument for the game: its moves from the start with castling written the
   * standard way (king to the g- or c-file), so Stockfish keeps the game's history for repetitions. When the
   * move list does not cover the game (lila's memo keeps 300 plies at most, or a game from a position), the
   * current FEN instead. */
  def position(game: Game, moves: Seq[String]): String =
    val sans = game.sans
    if game.variant.standard && !game.fromPosition && moves.size == sans.size then
      val std = standardCastling(moves, sans)
      if std.isEmpty then "startpos" else std.mkString("startpos moves ", " ", "")
    else s"fen ${chess.format.Fen.write(game.chess).value}"

  /* castles (known from the SAN) written king to the g- or c-file; every other move as it is */
  def standardCastling(moves: Seq[String], sans: Seq[chess.format.pgn.SanStr]): Seq[String] =
    moves.zip(sans).map { (uci, san) =>
      val s = san.value
      if s.startsWith("O-O") && uci.length >= 4 then
        uci.take(2) + (if s.startsWith("O-O-O") then "c" else "g") + uci.charAt(1)
      else uci
    }
