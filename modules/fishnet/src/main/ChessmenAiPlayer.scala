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
    attempts: Int
)(using Executor, Scheduler):

  private val log = lila.log("chessmenAi")

  // games with an AI move in the last 10 minutes: the concurrent AI game count for the capacity check
  private val active = ConcurrentHashMap[GameId, Long]()
  private val sessions = ConcurrentHashMap[GameId, (String, String)]()
  // "gameId:ply" of the moves being worked on: a second request for the same move is ignored
  private val inFlight = ConcurrentHashMap[String, java.lang.Boolean]()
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
      else play(game, level, 1).addEffectAnyway(inFlight.remove(key))

  def finished(game: Game): Unit =
    if chessmenAi.isCi(game.aiLevel) then
      active.remove(game.id)
      sessions.remove(game.id)
      inFlight.keySet.removeIf(_.startsWith(s"${game.id}:"))
      val aiColor = game.players.find(_.isAi).map(_.color)
      val result = game.winnerColor match
        case None => "draw"
        case Some(c) if aiColor.contains(c) => "ai-won"
        case _ => "ai-lost"
      val level = game.aiLevel.getOrElse(0)
      log.info:
        s"cmai t=${java.time.Instant.now} ev=end game=${game.id} profile=${chessmenAi.profileOf(level)} " +
          s"personality=${chessmenAi.personalityOf(level)} tc=${game.clock.so(_.config.show)} result=$result " +
          s"status=${game.status} plies=${game.ply.value}"

  private def nowMillis = System.currentTimeMillis

  private def play(game: Game, level: Int, attempt: Int): Funit =
    val started = nowMillis
    val aiColor = game.turnColor
    val speed = game.clock.fold("rapid")(c => chessmenAi.speedOf(c.config))
    val movetime = searchMs.getOrElse(speed, 300)
    (for
      moves <- uciMemo.get(game)
      sign <- uciMemo.sign(game)
      found <- pool.search(ChessmenAiPlayer.position(game, moves), multiPv, movetime)
      answer <- choose(game, level, speed, found)
    yield (sign, found, answer))
      .flatMap: (sign, found, answer) =>
        val waitMs = (answer.thinkingMs - (nowMillis - started)).atLeast(0).atMost(120000)
        log.debug(
          s"game=${game.id} ply=${game.ply.value} move=${answer.move} queue=${found.queueMs}ms " +
            s"search=${found.searchMs}ms think=${answer.thinkingMs}ms wait=${waitMs}ms"
        )
        LilaFuture.delay(waitMs.millis):
          fuccess:
            Bus.pub(Tell(game.id, RoundBus.FishnetPlay(chess.format.Uci(answer.move).get, sign)))
      .recoverWith { case e: Exception =>
        val badInput = e.isInstanceOf[ChessmenEnginePool.BadInput]
        if !badInput then failedUntil = nowMillis + 60 * 1000
        if attempt < attempts && !badInput then
          log.info(s"game=${game.id} attempt $attempt failed: ${e.getMessage}")
          LilaFuture.delay((1000 * attempt).millis)(play(game, level, attempt + 1))
        else
          log.warn(s"cmai ev=technical game=${game.id} aiColor=${aiColor.name} error=${e.getMessage}: AI resigns")
          fuccess(Bus.pub(Tell(game.id, RoundBus.ChessmenResignAi)))
      }

  private case class Answer(move: String, thinkingMs: Int)

  private def choose(
      game: Game,
      level: Int,
      speed: String,
      found: ChessmenEnginePool.Result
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
          clock.fold(Json.obj())(c => Json.obj("clock" -> c)))
      )
      post("action=select", body).flatMap:
        case (200, js) =>
          (js \ "move").asOpt[String] match
            case Some(m) if (js \ "requestId").asOpt[String].contains(s"${game.id}-${game.ply.value}") =>
              fuccess(Answer(m, (js \ "thinkingTimeMs").asOpt[Int].getOrElse(0)))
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
