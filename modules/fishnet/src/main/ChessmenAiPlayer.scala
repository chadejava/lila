package lila.fishnet

import java.util.concurrent.ConcurrentHashMap
import play.api.libs.json.*
import play.api.libs.ws.JsonBodyWritables.*
import play.api.libs.ws.JsonBodyReadables.*
import play.api.libs.ws.{ StandaloneWSClient, StandaloneWSRequest, StandaloneWSResponse }
import reactivemongo.api.bson.*

import lila.common.{ Bus, LilaFuture }
import lila.core.chessmenAi
import lila.core.round.{ RoundBus, Tell }
import ChessmenCiContext.{ Eval, Previous, Recovery }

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
 *
 * TASK #024 phase 2: each game's persona (ChessmenCiPersona) and compact context (ChessmenCiContext) go to tbase in
 * the ci block, when tbase says it can play them. The context is kept in memory and rebuilt once per game after a
 * restart. Anything that keeps the block from being sent or used is a logged fallback to the CI-1.3 baseline request;
 * a refused block is never a reason for the AI to stop playing.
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
    diagnostics: Boolean, // one "cmai ev=move" line per AI move at info level (else debug)
    ciLog: ChessmenCiLog, // the decision log (TASK #022 phase 0), may be switched off
    personas: ChessmenCiPersona, // TASK #024 phase 2
    lilaEnv: String, // chessmen.env: dev, stage or prod (compared with the channel tbase gives this server)
    premoveFast: Boolean = false // chessmen: CM-P052, skip the search for tbase's "fast" premoves
)(using Executor, Scheduler):

  private val log = lila.log("chessmenAi")

  // games with an AI move in the last 10 minutes: the concurrent AI game count for the capacity check
  private val active = ConcurrentHashMap[GameId, Long]()
  private val sessions = ConcurrentHashMap[GameId, (String, String)]()
  // "gameId:ply" of the moves being worked on: a second request for the same move is ignored
  private val inFlight = ConcurrentHashMap[String, java.lang.Boolean]()
  // per game: persona and context (TASK #024 phase 2), loaded once per game (and once after a restart)
  private val contexts = ConcurrentHashMap[GameId, Fu[ChessmenCiContext.Game]]()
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
      contexts.remove(game.id)
      personas.forget(game.id.value)
      val tech = Option(technical.remove(game.id))
      chessmenAi.clearTechnical(game.id.value) // CM-P004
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
      ciLog.gameEnd(
        game.id.value,
        BSONDocument(
          "result" -> result,
          "reason" -> reason,
          "status" -> status,
          "plies" -> game.ply.value,
          "aiClockMs" -> game.clock.flatMap(c => aiColor.map(col => c.remainingTime(col).millis.toInt)),
          "humanClockMs" -> game.clock.flatMap(c => aiColor.map(col => c.remainingTime(!col).millis.toInt))
        )
      )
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
    (for
      ctx <- context(game, level)
      previous = ctx.previous
      moves <- uciMemo.get(game)
      sign <- uciMemo.sign(game)
      std = ChessmenAiPlayer.standardCastling(moves, game.sans)
      // chessmen: CM-P052, tbase planned a premove after the AI's last move and the opponent played the expected reply:
      // the line already approved the answer, so no search; tbase gets that move alone and decides (premove or not)
      fast = ctx.premove.filter(p => premoveFast && p.ply == game.ply.value && std.lastOption.contains(p.x))
      _ = { ctx.premove = None }
      // chessmen: TASK #027: a game from a known start position (queen odds) is searched with its whole history
      startFen = ctx.persona.startFen.filter(_ => game.fromPosition)
      // chessmen: CM-P021, the master level searches deeper (a node limit, its own time and fewer lines)
      asked = ChessmenAiPlayer.searchFor(ctx.persona, speed, clockBefore, multiPv, movetime)
      position = ChessmenAiPlayer.position(game, moves, startFen)
      searched <- fast.fold(pool.search(position, asked.multiPv, asked.movetimeMs, asked.nodes)): p =>
        fuccess(ChessmenEnginePool.Result(List(ChessmenEnginePool.Line(p.y, p.cp.some, None)), 0, 0, 0))
      ciStart = nowMillis
      fromStart = (game.variant.standard && !game.fromPosition || startFen.isDefined) && moves.size == game.sans.size
      cctx = ChessmenAiPlayer.Context(std.lastOption, game.sans, previous)
      first <- choose(game, level, speed, searched, cctx, ctx, std, fromStart)
      // chessmen: CM-P022b, the book's move was not among Stockfish's lines: search it alone and ask again
      checked <- checkBook(game, level, speed, searched, cctx, ctx, std, fromStart, position, asked, first)
      // chessmen: CM-P039, tbase asked for chance searches: run them and ask again (at most chance.max-rounds rounds)
      chanced <-
        if checked._3.isDefined then fuccess((checked._2, none[JsObject]))
        else chanceRounds(game, level, speed, checked._1, cctx, ctx, std, fromStart, position, asked, checked._2)
    yield (sign, checked._1, chanced._1, nowMillis - ciStart, ctx, previous, asked, checked._3, chanced._2))
      .flatMap: (sign, found, answer, ciMs, ctx, previous, asked, bookCheck, chanceSearch) =>
        val waitMs = (answer.thinkingMs - (nowMillis - turnStart)).atLeast(0).atMost(120000)
        ctx.previous = Previous(
          answer.category,
          found.lines.find(_.uci == answer.move).flatMap(_.reply),
          (answer.countedLoss.toList ++ previous.fold(List.empty[Int])(_.losses)).take(6),
          (answer.move :: previous.fold(List.empty[String])(_.moves)).take(3),
          // CM-P021: the AI's deliberate mistakes in this game (a profile's maxMistakesPerGame)
          // CM-P039: a planted chance counts as one of them
          previous.fold(0)(_.mistakes) +
            (if (answer.diag \ "reason").asOpt[String].exists(r => r == "mistake" || r == "chance") then 1 else 0)
        ).some
        chanceUpdate(game, ctx, answer, chanceSearch)
        // chessmen: CM-P052, a "fast" premove plan for the AI's next move (Y with the score of this move's line)
        ctx.premove = for
          next <- (answer.diag \ "premove" \ "next").asOpt[JsObject]
          if (next \ "status").asOpt[String].contains("set") && (next \ "fast").asOpt[Boolean].contains(true)
          x <- (next \ "x").asOpt[String]
          y <- (next \ "y").asOpt[String]
          line <- found.lines.find(_.uci == answer.move)
          cp <- line.cp
        yield ChessmenCiContext.Premove(game.ply.value + 2, x, y, cp)
        val eval = ChessmenAiPlayer.evalOf(found, game.ply.value)
        eval.foreach(ctx.addEval(_, chessmenAi.personaSettings.maxEvalHistory))
        // chessmen: M-191, the AI's last evaluation, for the time-loss rule of the internal rating
        eval.flatMap(ChessmenAiPlayer.evalCp).foreach(chessmenAi.noteAiEval(game.id.value, _))
        // chessmen: CM-P031b, a character resigns by its profile's rule (lost for movesInRow own moves, opponent's clock)
        val opponentClock = game.clock.map(_.remainingTime(!aiColor).millis.toInt)
        // chessmen: M-221, a member level (member-*) resigns only with the live switch ai.resign.members, and only in a
        // normal game: never in an assignment, a lesson or a practice position (from a position)
        val memberLevel = (answer.played | chessmenAi.profileOf(level)).startsWith("member-")
        val resignAllowed = !memberLevel || (chessmenAi.style.resignMembers && ctx.persona.assignment.isEmpty &&
          ctx.persona.startFen.isEmpty && !game.fromPosition &&
          (ctx.persona.origin == "new-game" || ctx.persona.origin == "rematch" || ctx.persona.origin == "substitution"))
        // chessmen: M-244, never in a "Can you finish it?" game: played until mate or a draw
        val finishGame = ctx.persona.playLink.exists(_.startsWith("finish:"))
        val resign = answer.resign.filter(_ => resignAllowed && !finishGame).map: rule =>
          // CM-P031c: once the rule fires, resign with the rule's probability, rolled ONCE per lost streak (the roll is
          // fixed by the game and the streak's first ply, so a failed roll stays failed until a new streak starts)
          ChessmenAiPlayer.resignCheck(rule, ctx.evals, game.ply.value, opponentClock, ChessmenAiPlayer.streakRoll(game.id.value, _))
        // chessmen: M-420, the welcome AI resigns when tbase says so (the visitor is winning and the game would not end
        // by itself); its own rule, not ai.resign.members; never in a "Can you finish it?" game
        val welcomeResign = ctx.persona.difficulty == chessmenAi.Welcome.key && !finishGame &&
          (answer.diag \ "welcome" \ "resign").asOpt[Boolean].contains(true)
        LilaFuture.delay(waitMs.millis):
          fuccess:
            if resign.exists(_.resign) || welcomeResign then
              Bus.pub(Tell(game.id, RoundBus.ChessmenResignAi))
              log.info:
                s"cmai t=${java.time.Instant.now} ev=resign game=${game.id} ply=${game.ply.value} " +
                  s"profile=${answer.played | chessmenAi.profileOf(level)} " +
                  (if welcomeResign then s"welcome=${(answer.diag \ "welcome" \ "resignWhy").asOpt[String] | "-"}"
                   else resign.so(_.logText))
            else Bus.pub(Tell(game.id, RoundBus.FishnetPlay(chess.format.Uci(answer.move).get, sign)))
            val line =
              s"cmai t=${java.time.Instant.now} ev=move game=${game.id} ply=${game.ply.value} " +
                s"tc=${game.clock.so(_.config.show)} profile=${chessmenAi.profileOf(level)} " +
                s"personality=${chessmenAi.personalityOf(level)} category=${answer.category} " +
                s"tempo=${answer.tempo} flags=${answer.flags} move=${answer.move} rank=${answer.rank} " +
                s"lossCp=${answer.lossCp} budgetMs=${answer.budgetMs} clockBeforeMs=${clockBefore.fold("-")(_.toString)} " +
                s"thinkMs=${answer.thinkingMs} queueMs=${found.queueMs} searchMs=${found.searchMs} ciMs=$ciMs " +
                s"waitMs=$waitMs elapsedMs=${nowMillis - turnStart} retries=${attempt - 1}" + answer.defenseLog
            if diagnostics then log.info(line) else log.debug(line)
            logDecision(game, level, found, answer, asked.movetimeMs, clockBefore, ciMs, waitMs, nowMillis - turnStart, attempt, ctx, previous, eval, asked.nodes, bookCheck, resign, chanceSearch)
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
          chessmenAi.markTechnical(game.id.value) // chessmen: CM-P004, not counted by the internal rating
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
      defenseLog: String, // CI-1.3 diagnostics for the cmai line ("" when CI did not use the defence)
      diag: JsObject, // tbase's whole diagnostics answer, for the decision log
      played: Option[String], // CM-P006: the profile key tbase says it played
      endpoint: String, // "direct" (local network) or "public" (through Cloudflare)
      algorithmVersion: Option[String], // top level of tbase's answer (TASK #022 logged it from the diagnostics: empty)
      ciSent: Boolean, // TASK #024 phase 2: the request carried the ci block
      fallbacks: List[String], // why the block was not sent or not used as asked (lila's and tbase's reasons)
      resign: Option[ChessmenAiPlayer.ResignRule] = None // chessmen: CM-P031b, the profile's resign rule (tbase)
  )

  /* chessmen: CM-P022b. tbase's book chose a move that is not among Stockfish's lines (status check): search that
   * move alone with the same budget, add it to the candidates and ask again. The second answer is used only when it
   * plays the book move; otherwise the first answer stands (normal play exactly as without the check). */
  private def checkBook(
      game: Game,
      level: Int,
      speed: String,
      found: ChessmenEnginePool.Result,
      cctx: ChessmenAiPlayer.Context,
      gctx: ChessmenCiContext.Game,
      std: Seq[String],
      fromStart: Boolean,
      position: String,
      asked: ChessmenAiPlayer.Search,
      first: Answer
  ): Fu[(ChessmenEnginePool.Result, Answer, Option[JsObject])] =
    ChessmenAiPlayer.bookCheckMove(first.diag).filterNot(m => found.lines.exists(_.uci == m)) match
      case None => fuccess((found, first, none))
      case Some(m) =>
        val t0 = nowMillis
        pool
          .search(position, 1, asked.movetimeMs, asked.nodes, List(m))
          .flatMap: extra =>
            extra.lines.find(_.uci == m) match
              case None => fuccess((found, first, Json.obj("move" -> m, "result" -> "no-line").some))
              case Some(line) =>
                val merged = found.copy(lines = found.lines :+ line)
                choose(game, level, speed, merged, cctx, gctx, std, fromStart, m.some).map: second =>
                  val fromBook = (second.diag \ "reason").asOpt[String].contains("book")
                  val info = Json.obj(
                    "move" -> m,
                    "cp" -> line.cp,
                    "mate" -> line.mate,
                    "searchMs" -> extra.searchMs,
                    "queueMs" -> extra.queueMs,
                    "ms" -> (nowMillis - t0)
                  ) ++ ChessmenAiPlayer.bookCheckResult(m, fromBook, second.move)
                  // a book answer is used: the checked move, or (CM-P022c) another book move when the checked one was rejected
                  if fromBook then (merged, second, info.some) else (found, first, info.some)
          .recover { case e: Exception =>
            (found, first, Json.obj("move" -> m, "result" -> "failed", "error" -> e.getMessage.take(80)).some)
          }

  /* chessmen: CM-P039. tbase's chance step asked for searches (diagnostics.chance.status "search"): positions after the
   * AI's candidate moves (2 lines), a shallow search, the solution's later moves, or for master one wider search. lila
   * runs them (the move's normal budget, or tbase's node limit) and asks again with every result so far, at most
   * chance.max-rounds times. Any failure: the answer before it stands (the normal move). */
  private def chanceRounds(
      game: Game,
      level: Int,
      speed: String,
      found: ChessmenEnginePool.Result,
      cctx: ChessmenAiPlayer.Context,
      gctx: ChessmenCiContext.Game,
      std: Seq[String],
      fromStart: Boolean,
      position: String,
      asked: ChessmenAiPlayer.Search,
      first: Answer
  ): Fu[(Answer, Option[JsObject])] =
    val t0 = nowMillis
    def stats(rounds: Int, searches: Int, engineMs: Int, queueMs: Int, error: Option[String]) =
      Option.when(rounds > 0 || error.isDefined)(
        Json.obj("rounds" -> rounds, "searches" -> searches, "engineMs" -> engineMs, "queueMs" -> queueMs,
          "wallMs" -> (nowMillis - t0)) ++ error.fold(Json.obj())(e => Json.obj("error" -> e.take(80)))
      )
    def go(answer: Answer, round: Int, results: List[JsObject], searches: Int, engineMs: Int, queueMs: Int): Fu[(Answer, Option[JsObject])] =
      val asks = ChessmenAiPlayer.chanceSearches(answer.diag)
      if asks.isEmpty || round >= chessmenAi.chance.maxRounds then fuccess(answer -> stats(round, searches, engineMs, queueMs, none))
      else
        Future
          .traverse(asks): a =>
            pool
              .search(ChessmenAiPlayer.extendPosition(position, a.moves), a.multiPv, asked.movetimeMs, a.nodes.orElse(asked.nodes))
              .map(a -> _)
          .flatMap: done =>
            val more = results ++ done.map((a, r) => ChessmenAiPlayer.chanceResult(a.id, r))
            choose(game, level, speed, found, cctx, gctx, std, fromStart, chanceResults = more).flatMap: next =>
              go(next, round + 1, more, searches + done.size, engineMs + done.map(_._2.searchMs).sum, queueMs + done.map(_._2.queueMs).sum)
          .recover { case e: Exception => answer -> stats(round, searches, engineMs, queueMs, e.getMessage.some) }
    go(first, 0, Nil, 0, 0, 0)

  /* chessmen: CM-P039, what tbase said about chances: count a planted one (persona: the AI's rating is then not updated),
   * keep it open, follow the player along its solution, close it when judged */
  private def chanceUpdate(game: Game, gctx: ChessmenCiContext.Game, answer: Answer, search: Option[JsObject]): Unit =
    // CM-P040b: count the AI moves where chance searches ran (tbase caps them per level)
    if search.exists(s => (s \ "rounds").asOpt[Int].exists(_ > 0)) then
      gctx.chance = gctx.chance.copy(checked = gctx.chance.checked + 1)
    (answer.diag \ "chance").asOpt[JsObject].foreach: c =>
      val st = gctx.chance
      (c \ "status").asOpt[String] match
        case Some("planted") =>
          val solution = (c \ "planted" \ "solution").asOpt[List[String]] | Nil
          gctx.chance = st.copy(
            planted = st.planted + 1,
            lastPly = game.ply.value,
            open = Option.when(solution.nonEmpty)(ChessmenCiContext.ChanceOpen(game.ply.value, answer.move, solution, 0))
          )
          personas.addChance(game.id.value)
          log.info:
            s"cmai t=${java.time.Instant.now} ev=chance game=${game.id} ply=${game.ply.value} move=${answer.move} " +
              s"solution=${solution.mkString(",")} band=${(c \ "band").asOpt[Int] | -1}"
        case Some("defend") =>
          gctx.chance = st.copy(open = st.open.map(_.copy(index = (c \ "index").asOpt[Int] | 0)))
        case Some("solved" | "found" | "missed" | "partial") => gctx.chance = st.copy(open = None)
        case _ => ()

  private def choose(
      game: Game,
      level: Int,
      speed: String,
      found: ChessmenEnginePool.Result,
      ctx: ChessmenAiPlayer.Context,
      gctx: ChessmenCiContext.Game,
      stdMoves: Seq[String],
      fromStart: Boolean,
      bookChecked: Option[String] = None, // CM-P022b: the book move searched alone and added to the candidates
      chanceResults: List[JsObject] = Nil // chessmen: CM-P039, the chance searches lila ran for this move
  ): Fu[Answer] =
    val settings = chessmenAi.personaSettings
    val decision = ChessmenCiContext.sendDecision(settings, chessmenAi.capabilities, gctx)
    val ciBlock = decision.toOption.map(caps =>
      ChessmenCiContext.block(gctx, caps, settings, game.ply.value, stdMoves, fromStart)
    )
    val lilaFallback = decision.left.toOption.filter(_ != "persona-off").toList
    lilaFallback.foreach(r => fallbackLog(game, gctx, r))
    // TASK #035 event profile or CM-P006 ladder level, pinned in the persona; None = the plain profile
    val eventDifficulty = Some(gctx.persona.difficulty).filter(_ != chessmenAi.profileOf(level))
    val missingCode =
      if gctx.persona.character.isDefined then "character-profile-missing" // CM-P028
      else if gctx.persona.ladder.isDefined then "ladder-profile-missing"
      else "event-profile-missing"
    session(game.id).flatMap: (sid, token) =>
      val color = game.turnColor
      val clock = game.clock.map: c =>
        Json.obj(
          "remainingMs" -> c.remainingTime(color).millis.toInt,
          "incrementMs" -> c.config.incrementSeconds.value * 1000,
          "initialMs" -> c.config.limitSeconds.value * 1000
        )
      // chessmen: M-420, the welcome AI's input: the game's moves (its repetition check) and the visitor's clock
      val welcome =
        if gctx.persona.difficulty != chessmenAi.Welcome.key then Json.obj()
        else
          Json.obj(
            "welcome" -> (Json.obj("game" -> 1) ++
              (if fromStart then Json.obj("moves" -> stdMoves.takeRight(1000)) else Json.obj()) ++
              game.clock.fold(Json.obj())(c =>
                Json.obj("opponentClockMs" -> c.remainingTime(!color).millis.toInt.atLeast(0).atMost(86400000))
              ))
          )
      val body = Json.obj(
        "sessionId" -> sid,
        "sessionToken" -> token,
        "requestId" -> s"${game.id}-${game.ply.value}",
        "gameId" -> game.id.value,
        "fen" -> chess.format.Fen.write(game.chess).value,
        "ply" -> game.ply.value,
        // chessmen: TASK #035, during an event a member's game plays the event's hidden profile (pinned in the persona)
        "difficulty" -> eventDifficulty.getOrElse(chessmenAi.profileOf(level)),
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
            ) ++ (if premoveFast && l.pv.sizeIs >= 2 then Json.obj("pv" -> l.pv.take(3)) else Json.obj()) // chessmen: CM-P052
          },
        "timing" -> (Json.obj("timeControl" -> speed, "personality" -> chessmenAi.personalityOf(level)) ++
          clock.fold(Json.obj())(c => Json.obj("clock" -> c)) ++ ctx.timing),
        "diagnostics" -> true // the move's kind and rank for our log; never shown to the player
      ) ++ (if chessmenAi.settings.defense then
              Json.obj(
                "selection" -> (Json.obj(
                  "defense" -> true,
                  "recentLosses" -> ctx.previous.fold(List.empty[Int])(_.losses),
                  // chessmen: CM-P018, a relief game, and the AI's own last moves (tbase uses them only with
                  // conversion.enabled on)
                  // CM-P039: not a strong player's relief with chances (that game keeps its level)
                  "relief" -> gctx.persona.relief.exists(!_.chance),
                  "recentMoves" -> ctx.previous.fold(List.empty[String])(_.moves)
                ) ++ gctx.persona.book.fold(Json.obj())(b =>
                  // chessmen: CM-P022, the opening-book persona; tbase uses it only with personaBooks.enabled.
                  // CM-P022b: lila can search a book move Stockfish did not send (bookCheck), and says which it added
                  Json.obj("bookPersona" -> b)
                ) ++ Json.obj("bookCheck" -> true) ++ bookChecked.fold(Json.obj())(m =>
                  Json.obj("bookChecked" -> m)
                ) ++ (if gctx.persona.steer.nonEmpty && fromStart && stdMoves.sizeIs < gctx.persona.steer.size then
                        // chessmen: CM-P037 A4, a coach's thematic opening: its line and the game so far, only while
                        // the game can still be inside it; tbase decides whether the AI plays the line's move
                        Json.obj("steer" -> gctx.persona.steer, "gameMoves" -> stdMoves)
                      else Json.obj()) ++ (if ChessmenAiPlayer.chanceEligible(gctx.persona, fromStart, game.variant.standard,
                          game.players.find(!_.isAi).flatMap(_.userId).map(_.value)) then
                        // chessmen: CM-P039, the chance state; tbase decides per level whether and when to plant
                        Json.obj("chance" -> ChessmenAiPlayer.chanceBlock(gctx, stdMoves.lastOption, chanceResults))
                      else Json.obj()) ++ (if gctx.persona.difficulty == chessmenAi.Master.key then
                        // chessmen: CM-P021, the master level's cap on deliberate mistakes per game
                        Json.obj("mistakes" -> ctx.previous.fold(0)(_.mistakes))
                      else Json.obj()) ++ welcome)
              )
            else if welcome.fields.nonEmpty then Json.obj("selection" -> welcome) // chessmen: M-420
            else Json.obj())
      def send(withCi: Boolean, fallbacks: List[String], plain: Boolean = false): Fu[Answer] =
        val asked = if plain then body ++ Json.obj("difficulty" -> chessmenAi.profileOf(level)) else body
        postAt("action=select", ciBlock.filter(_ => withCi).fold(asked)(b => asked ++ Json.obj("ci" -> b))).flatMap:
          case (400, js, _)
              if !plain && eventDifficulty.isDefined && (js \ "code").asOpt[String].contains("difficulty") =>
            // TASK #035: tbase does not know the event profile (removed or misspelled): this move at the normal strength
            fallbackLog(game, gctx, missingCode, eventDifficulty)
            send(withCi, fallbacks :+ missingCode, plain = true)
          case (status, js, _) if withCi && ChessmenCiContext.ciRefusal(status, js).isDefined =>
            // tbase refused the block itself: the same move again as a CI-1.3 request, and no block for the rest
            val code = ChessmenCiContext.ciRefusal(status, js) | "ci"
            gctx.ciRefused = code.some
            fallbackLog(game, gctx, s"ci-refused:$code", (js \ "error").asOpt[String])
            send(withCi = false, fallbacks :+ s"ci-refused:$code", plain)
          case other => answer(other, withCi, fallbacks)
      def answer(res: (Int, JsValue, String), withCi: Boolean, fallbacks: List[String]): Fu[Answer] = res match
        case (200, js, endpoint) =>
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
                  else "",
                  d.asOpt[JsObject] | Json.obj(),
                  (js \ "difficulty").asOpt[String],
                  endpoint,
                  (js \ "algorithmVersion").asOpt[String],
                  withCi,
                  fallbacks ++ tbaseFallbacks(game, gctx, d),
                  ChessmenAiPlayer.resignRule(js \ "resign")
                )
              )
            case _ => fufail(Exception(s"bad CI answer $js"))
        case (_, js, _) if (js \ "code").asOpt[String].contains("session") =>
          sessions.remove(game.id)
          fufail(Exception("CI session expired"))
        case (400, js, _) => fufail(ChessmenEnginePool.BadInput(s"CI 400 ${(js \ "code").asOpt[String] | ""}"))
        case (status, js, _) => fufail(Exception(s"CI $status ${(js \ "code").asOpt[String] | ""}"))
      send(withCi = ciBlock.isDefined, lilaFallback)

  /* what tbase reports in diagnostics.ci (ci-disabled, config-not-pinned), plus lila's own check of the settings version
   * (a phase 1 tbase does not take a pinned version); and a channel that does not match lila's environment */
  private def tbaseFallbacks(game: Game, g: ChessmenCiContext.Game, d: JsLookupResult): List[String] =
    val ci = (d \ "ci").asOpt[JsObject]
    val reported = ci.flatMap(c => (c \ "fallbacks").asOpt[List[String]]).getOrElse(Nil)
    val used = (d \ "configVersion").asOpt[String]
    val changed =
      if reported.contains("config-not-pinned") then Nil
      else
        (for
          pinned <- g.persona.configVersion
          now <- used
          if pinned != now
        yield "config-changed").toList
    val channel = ci.flatMap(c => (c \ "channel").asOpt[String])
    val mismatch = channel
      .filter(c => (c == "dev" || c == "prod" || c == "stage") && c != lilaEnv)
      .map(c => s"channel-mismatch:$c")
      .toList
    val all = reported ++ changed ++ mismatch
    all.foreach(r => fallbackLog(game, g, r))
    all

  /* each fallback reason once per game in the log (lila.log chessmenAi), on every move in the decision log */
  private def fallbackLog(game: Game, g: ChessmenCiContext.Game, reason: String, detail: Option[String] = None): Unit =
    if g.logged.add(reason.takeWhile(_ != ':')) then
      log.info:
        s"cmai t=${java.time.Instant.now} ev=ci-fallback game=${game.id} ply=${game.ply.value} reason=$reason" +
          detail.fold("")(d => s" detail=${d.take(160).replace(' ', '_')}")

  /* TASK #024 phase 2: the persona and context of a game: in memory, or loaded once (persona record, and after a
   * restart the decision log). Never fails: without a record the baseline is derived; without a log the context is
   * empty and the recovery says so. */
  private def context(game: Game, level: Int): Fu[ChessmenCiContext.Game] =
    val p = Promise[ChessmenCiContext.Game]()
    Option(contexts.putIfAbsent(game.id, p.future)) match
      case Some(f) => f
      case None =>
        val aiWhite = game.turnColor.white
        val gid = game.id.value
        val loaded = for
          stored <- personas.get(gid).recover { case _: Exception => none }
          persona = stored | ChessmenCiContext.derived(gid, level, aiWhite, chessmenAi.continuationOf(gid), game.clock.map(_.config))
          earlier = ChessmenCiContext.aiPliesBefore(persona.firstAiPly, game.ply.value)
          docs <-
            if earlier.isEmpty then fuccess(Nil)
            else ciLog.recoveryDocs(gid).recover { case _: Exception => Nil }
        yield
          val startMs = nowMillis
          val rec = ChessmenCiContext.recover(docs, persona.firstAiPly, game.ply.value, chessmenAi.personaSettings.maxEvalHistory)
          val g = ChessmenCiContext.Game(persona, stored.isDefined, rec.recovery, rec.missing)
          g.previous = rec.previous
          g.evals = rec.evals
          if rec.recovery != Recovery.Fresh || stored.isEmpty then
            log.info:
              s"cmai t=${java.time.Instant.now} ev=context game=$gid ply=${game.ply.value} " +
                s"persona=${if stored.isDefined then "recorded" else "derived"} recovery=${rec.recovery.key} " +
                s"aiMovesBefore=${earlier.size} logged=${earlier.size - rec.missing.size} evals=${rec.evals.size} " +
                s"losses=${rec.previous.fold(0)(_.losses.size)} ms=${nowMillis - startMs}"
            ciLog.gameContext(gid, rec.recovery.key, earlier.size, rec.missing, stored.isDefined)
          g
        p.completeWith(loaded.recover { case e: Exception =>
          log.warn(s"cmai ev=context-failed game=$gid error=${e.getClass.getSimpleName}")
          ChessmenCiContext.Game(
            ChessmenCiContext.derived(gid, level, aiWhite, chessmenAi.continuationOf(gid), game.clock.map(_.config)),
            personaRecorded = false,
            Recovery.Unavailable,
            Nil
          )
        })
        p.future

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

  private def post(query: String, body: JsObject): Fu[(Int, JsValue)] =
    postAt(query, body).map((status, js, _) => status -> js)

  /* the direct endpoint first (local network), then the public one; also says which one answered */
  private def postAt(query: String, body: JsObject): Fu[(Int, JsValue, String)] =
    call(query, _.post(body))

  private def call(
      query: String,
      send: StandaloneWSRequest => Future[StandaloneWSResponse]
  ): Fu[(Int, JsValue, String)] =
    def go(eps: List[(String, Option[String])]): Fu[(Int, JsValue, String)] = eps match
      case Nil => fufail(Exception("CI unreachable"))
      case (url, host) :: rest =>
        val req: StandaloneWSRequest = host.foldLeft(ws.url(s"$url?$query"))(_.withVirtualHost(_))
        send(req.withRequestTimeout(4.seconds))
          .map: res =>
            val which = if host.isDefined then "direct" else "public"
            (res.status, scala.util.Try(res.body[JsValue]).toOption | JsNull, which)
          .recoverWith { case _: Exception => go(rest) }
    go(endpoints)

  /* TASK #022 phase 0: the decision as it was made, into the decision log (after the move is played) */
  private def logDecision(
      game: Game,
      level: Int,
      found: ChessmenEnginePool.Result,
      answer: Answer,
      movetimeMs: Int,
      clockBefore: Option[Int],
      ciMs: Long,
      waitMs: Long,
      elapsedMs: Long,
      attempt: Int,
      ctx: ChessmenCiContext.Game,
      previous: Option[Previous], // the memory the decision was made with (ctx already holds this move)
      eval: Option[Eval],
      nodes: Option[Int], // CM-P021: the node limit of the search (master level)
      bookCheck: Option[JsObject] = None, // CM-P022b: the book move searched alone, its score and whether it played
      resign: Option[ChessmenAiPlayer.ResignCheck] = None, // CM-P031b: the resign rule's check (characters with a rule)
      chanceSearch: Option[JsObject] = None // CM-P039: the chance searches of this move (rounds, searches, engine time)
  ): Unit =
    if ciLog.enabled then
      try
        val gid = game.id.value
        val d = answer.diag
        val th = (d \ "thinking").asOpt[JsObject] | Json.obj()
        val df = (d \ "defense").asOpt[JsObject] | Json.obj()
        val configVersion = (d \ "configVersion").asOpt[String] | ""
        val fen = chess.format.Fen.write(game.chess).value
        val san = chess.format.Uci.Move(answer.move).flatMap(u => game.chess(u).toOption).map(_._2.toSanStr.value)
        val raw = found.lines.map(l => l.uci -> l).toMap
        val candidates = (d \ "candidates").asOpt[List[JsObject]].getOrElse(Nil).map: c =>
          val uci = (c \ "move").asOpt[String] | ""
          val sf = raw.get(uci)
          BSONDocument(
            "uci" -> uci,
            "cp" -> sf.flatMap(_.cp),
            "mate" -> sf.flatMap(_.mate),
            "rank" -> (c \ "rank").asOpt[Int],
            "lossCp" -> (c \ "lossCp").asOpt[Int],
            "weight" -> (c \ "p").asOpt[Double],
            "group" -> (c \ "group").asOpt[Int],
            "excludedBy" -> (c \ "excludedBy").asOpt[String].filter(_.nonEmpty),
            "expectedReply" -> sf.flatMap(_.reply),
            // TASK #027: the strategy's opening features and weight factor (queen odds), absent for standard play
            "features" -> (c \ "f").asOpt[String].filter(_.nonEmpty),
            "strategyFactor" -> (c \ "sf").asOpt[Double]
          )
        val chosen = (d \ "candidates").asOpt[List[JsObject]].getOrElse(Nil).find(c => (c \ "move").asOpt[String].contains(answer.move))
        val p = ctx.persona
        val origin = chessmenAi.continuationOf(gid) match
          case Some((original, startPly)) =>
            BSONDocument("origin" -> "substitution", "originalGame" -> original, "startPly" -> startPly)
          case None if ctx.personaRecorded && p.origin == "substitution" =>
            // after a restart the in-memory link is gone; the persona record keeps it (TASK #024 phase 2)
            BSONDocument("origin" -> "substitution", "originalGame" -> p.from, "startPly" -> p.firstAiPly)
          case None if ctx.personaRecorded =>
            BSONDocument("origin" -> p.origin, "startPly" -> p.firstAiPly) ++
              p.from.fold(BSONDocument())(f => BSONDocument("previousGame" -> f))
          case None if game.ply.value <= 1 => BSONDocument("origin" -> "new-game", "startPly" -> game.ply.value)
          case None => BSONDocument("origin" -> "unknown", "firstLoggedPly" -> game.ply.value)
        val algorithmVersion = answer.algorithmVersion.orElse((d \ "algorithmVersion").asOpt[String])
        ciLog.gameStart(
          gid,
          BSONDocument(
            "aiColor" -> game.turnColor.name,
            "level" -> level,
            // chessmen: CM-P029b, the profile actually played (member-master, not the level number's "expert")
            "profile" -> answer.played.getOrElse(ctx.persona.difficulty),
            "personality" -> chessmenAi.personalityOf(level),
            "timeControl" -> game.clock.map(_.config.show),
            "speed" -> game.clock.fold("rapid")(c => chessmenAi.speedOf(c.config)),
            "rated" -> game.rated.yes,
            "engine" -> BSONDocument(
              "name" -> pool.engineName,
              "multiPv" -> multiPv,
              "threads" -> 1,
              "hashMb" -> pool.hash,
              "processes" -> pool.size,
              "searchMs" -> BSONDocument(searchMs.toList.map((k, v) => k -> BSONInteger(v)))
            ),
            "ci" -> BSONDocument(
              "algorithmVersion" -> algorithmVersion,
              "selector" -> (d \ "selector").asOpt[String],
              "defenseAsked" -> chessmenAi.settings.defense,
              "configVersions" -> BSONArray(List(configVersion).filter(_.nonEmpty).map(BSONString(_)))
            ),
            "persona" -> ChessmenAiPlayer.personaDoc(ctx)
          ) ++ origin
        )
        if configVersion.nonEmpty then ciLog.gameConfig(gid, configVersion)
        ciLog.move(
          gid,
          game.ply.value,
          BSONDocument(
            "color" -> game.turnColor.name,
            "fen" -> fen,
            "phase" -> ChessmenCiLog.phase(fen, game.ply.value),
            "move" -> BSONDocument("uci" -> answer.move, "san" -> san),
            "ci" -> BSONDocument(
              "algorithmVersion" -> algorithmVersion,
              "configVersion" -> configVersion,
              "selector" -> (d \ "selector").asOpt[String],
              "profile" -> answer.played.getOrElse(ctx.persona.difficulty), // CM-P029b: as played, like "played"
              "personality" -> chessmenAi.personalityOf(level),
              // CM-P006: the resolved profile key asked for (ladder / event / plain) and the one tbase played
              "difficulty" -> ctx.persona.difficulty,
              "played" -> answer.played
            ),
            "engine" -> BSONDocument(
              "depth" -> found.depth,
              "movetimeMs" -> movetimeMs,
              "nodesLimit" -> nodes, // CM-P021
              "searchMs" -> found.searchMs,
              "queueMs" -> found.queueMs,
              "lines" -> found.lines.size
            ),
            "candidates" -> candidates,
            "decision" -> BSONDocument(
              "reason" -> (d \ "reason").asOpt[String],
              "rank" -> (d \ "rank").asOpt[Int],
              "lossCp" -> (d \ "lossCp").asOpt[Int],
              "probability" -> chosen.flatMap(c => (c \ "p").asOpt[Double]),
              "evalCp" -> (df \ "evalCp").asOpt[Int],
              "poolBestLossCp" -> (d \ "poolBestLossCp").asOpt[Int],
              "mistakeSkipped" -> (d \ "mistakeSkipped").asOpt[Boolean],
              "legalMoves" -> (d \ "legalMoves").asOpt[Int],
              "rolls" -> (d \ "rolls").asOpt[JsObject].map(ChessmenCiLog.bson),
              "defense" -> ChessmenCiLog.bson(df),
              // chessmen: CM-P018, conversion / back-and-forth / mate in 1 / relief generosity (only when tbase ran it)
              "conversion" -> (d \ "conversion").asOpt[JsObject].map(ChessmenCiLog.bson),
              // chessmen: CM-P022, the opening book tbase looked at (kind master / persona, persona, status, depth)
              "book" -> (d \ "book").asOpt[JsObject].map(ChessmenCiLog.bson),
              "bookMove" -> (d \ "reason").asOpt[String].map(_ == "book"),
              "bookCheck" -> bookCheck.map(ChessmenCiLog.bson),
              // chessmen: CM-P028, a character's style rules (checks, queenMate, endgameTempo: which fired)
              "style" -> (d \ "style").asOpt[JsObject].map(ChessmenCiLog.bson),
              "character" -> ctx.persona.character,
              // chessmen: CM-P037 A4, a coach's thematic opening (status hit/check/rejected/left/end, ply, move)
              "steer" -> (d \ "steer").asOpt[JsObject].map(ChessmenCiLog.bson),
              // chessmen: CM-P039, the planted-chance step (status, probes, planted puzzle, judged) and its searches
              "chance" -> (d \ "chance").asOpt[JsObject].map(ChessmenCiLog.bson),
              // chessmen: M-420, the welcome AI's read, mode and resign decision (only in its games)
              "welcome" -> (d \ "welcome").asOpt[JsObject].map(ChessmenCiLog.bson),
              "chanceSearch" -> chanceSearch.map(ChessmenCiLog.bson),
              // chessmen: CM-P031b, the resign check (rule, own moves in a row lost, opponent's clock, decision)
              "resign" -> resign.map(r => ChessmenCiLog.bson(r.json(game.ply.value))),
              "serverMs" -> (d \ "serverMs").asOpt[Double]
            ),
            "timing" -> (ChessmenCiLog.bson(th) ++ BSONDocument(
              "clockBeforeMs" -> clockBefore,
              "incrementMs" -> game.clock.map(_.config.incrementSeconds.value * 1000),
              "intendedMs" -> answer.thinkingMs,
              "waitMs" -> waitMs,
              "elapsedMs" -> elapsedMs,
              "ciMs" -> ciMs
            )),
            "attempts" -> BSONDocument("retries" -> (attempt - 1), "endpoint" -> answer.endpoint),
            "persona" -> ChessmenAiPlayer.moveDoc(ctx, previous, answer.ciSent, (d \ "ci").asOpt[JsObject], answer.fallbacks, eval, game.ply.value),
            // TASK #027: the strategy's plan as tbase made it (queen odds: mode, source, book, transition, material)
            "plan" -> (d \ "ci" \ "plan").asOpt[JsObject].map(ChessmenCiLog.bson)
          )
        )
        if ciLog.needsConfig(configVersion) then
          call("action=config", _.get())
            .map:
              case (200, js: JsObject, _) if (js \ "configVersion").asOpt[String].contains(configVersion) =>
                ciLog.config(configVersion, js)
              case (status, _, _) =>
                log.info(s"cmci ev=config-unavailable version=$configVersion status=$status")
            .recover { case e: Exception => log.info(s"cmci ev=config-unavailable version=$configVersion ${e.getMessage}") }
      catch
        case e: Exception => log.warn(s"cmci ev=build-failed game=${game.id} ply=${game.ply.value} ${e.getMessage}")

  /* TASK #024 phase 2: what tbase can play (action=config, trusted servers only), every 10 minutes. Until the first
   * answer, requests go without the ci block (fallback capabilities-unknown). A new settings version is also stored for
   * the decision log. */
  private def refreshCapabilities(): Unit =
    call("action=config", _.get())
      .map:
        case (200, js: JsObject, _) =>
          ChessmenCiContext.capabilities(js) match
            case Some(c) =>
              val before = chessmenAi.capabilities
              chessmenAi.setCapabilities(c)
              if before.forall(b => b.configVersion != c.configVersion || b.channel != c.channel || b.enabled != c.enabled) then
                log.info:
                  s"cmai t=${java.time.Instant.now} ev=ci-capabilities config=${c.configVersion} enabled=${c.enabled} " +
                    s"channel=${c.channel | "-"} env=$lilaEnv ids=${c.ids.toList.sorted.mkString(",")} " +
                    s"active=${c.active.fold("all")(_.toList.sorted.mkString(","))} accepts=${c.accepts.mkString(",")}"
              ciLog.capabilities(js)
              if ciLog.needsConfig(c.configVersion) then ciLog.config(c.configVersion, js)
            case None => log.info(s"cmai ev=ci-capabilities-unreadable")
        case (status, _, _) => log.info(s"cmai ev=ci-capabilities-unavailable status=$status")
      .recover { case e: Exception => log.info(s"cmai ev=ci-capabilities-unavailable ${e.getMessage}") }

  // the settings are read at each run (they are set after this class is built)
  summon[Scheduler].scheduleWithFixedDelay(5.seconds, 10.minutes): () =>
    if chessmenAi.personaSettings.enabled then refreshCapabilities()

object ChessmenAiPlayer:

  /* chessmen: CM-P031b. A profile's resign rule, from tbase's answer (any character with a "resign" block): resign when
   * the AI's own evaluation is at or below thresholdCp for movesInRow of its own moves in a row (this move included),
   * but never while the opponent's clock is under minOpponentClockS. */
  case class ResignRule(
      thresholdCp: Int,
      movesInRow: Int,
      minOpponentClockS: Int,
      probability: Double = 1.0,
      minMove: Int = 0, // chessmen: M-221, never up to this move number
      playOnMateIn: Int = 0 // chessmen: M-221, never while the opponent has a mate in this many moves or fewer
  )

  /* decision: "resign", "early" (M-221: move number up to minMove), "mate" (M-221: the opponent has a short mate: let
   * them give it), "clock" (lost long enough, but the opponent is short of time: play on), "roll" (the rule fired,
   * but the streak's probability roll says play on; CM-P031b note, CM-P031c) or "play". roll: the streak's draw, when
   * the rule fired; streakStartPly: the first ply of the lost streak (CM-P031c: one roll per streak). */
  case class ResignCheck(
      rule: ResignRule,
      streak: Int,
      evalCp: Option[Int],
      opponentClockMs: Option[Int],
      decision: String,
      roll: Option[Double] = None,
      streakStartPly: Option[Int] = None
  ):
    def resign = decision == "resign"
    def json(ply: Int): JsObject = Json.obj(
      "thresholdCp" -> rule.thresholdCp,
      "movesInRow" -> rule.movesInRow,
      "minOpponentClockS" -> rule.minOpponentClockS,
      "streak" -> streak,
      "evalCp" -> evalCp,
      "opponentClockMs" -> opponentClockMs,
      "moveNumber" -> (ply / 2 + 1),
      "decision" -> decision,
      "probability" -> rule.probability,
      "minMove" -> rule.minMove,
      "playOnMateIn" -> rule.playOnMateIn,
      "roll" -> roll.map(r => Math.round(r * 10000) / 10000d),
      "streakStartPly" -> streakStartPly
    )
    def logText =
      s"evalCp=${evalCp.fold("-")(_.toString)} streak=$streak/${rule.movesInRow} thresholdCp=${rule.thresholdCp} " +
        s"opponentClockMs=${opponentClockMs.fold("-")(_.toString)} minOpponentClockS=${rule.minOpponentClockS} " +
        s"probability=${rule.probability} roll=${roll.fold("-")(r => f"$r%.4f")} streakStartPly=${streakStartPly.fold("-")(_.toString)}"

  def resignRule(js: JsLookupResult): Option[ResignRule] =
    js.asOpt[JsObject]
      .filter(o => (o \ "enabled").asOpt[Boolean].forall(identity))
      .flatMap: o =>
        for
          t <- (o \ "thresholdCp").asOpt[Int]
          n <- (o \ "movesInRow").asOpt[Int]
        yield ResignRule(
          t,
          n.atLeast(1),
          (o \ "minOpponentClockS").asOpt[Int].getOrElse(0).atLeast(0),
          (o \ "probability").asOpt[Double].filter(p => p > 0 && p <= 1).getOrElse(1.0),
          (o \ "minMove").asOpt[Int].getOrElse(0).atLeast(0),
          (o \ "playOnMateIn").asOpt[Int].getOrElse(0).atLeast(0)
        )

  /* an evaluation in centipawns from the AI's side; a mate counts as +/- 100000 */
  def evalCp(e: Eval): Option[Int] = e.mate.map(m => if m > 0 then 100000 else -100000).orElse(e.cp)

  /* CM-P031c: the roll of one lost streak, in [0, 1): the same for every move of the streak (game id and the streak's
   * first ply), so it is drawn once per streak, needs no state and survives a restart. */
  def streakRoll(gameId: String, streakStartPly: Int): Double =
    val h = java.security.MessageDigest.getInstance("SHA-256").digest(s"cm-resign:$gameId:$streakStartPly".getBytes("UTF-8"))
    (java.nio.ByteBuffer.wrap(h).getLong >>> 11).toDouble / (1L << 53).toDouble

  /* evals: the AI's own evaluations (this move's included), at its plies (2 apart); ply: this move's ply;
   * rollFor: the streak's roll, from its first ply (CM-P031c) */
  def resignCheck(
      rule: ResignRule,
      evals: Vector[Eval],
      ply: Int,
      opponentClockMs: Option[Int],
      rollFor: Int => Double = _ => 0d
  ): ResignCheck =
    val byPly = evals.map(e => e.ply -> e).toMap
    val streak = Iterator
      .iterate(ply)(_ - 2)
      .takeWhile(_ >= 0)
      .map(byPly.get(_).flatMap(evalCp))
      .takeWhile(_.exists(_ <= rule.thresholdCp))
      .size
    val lost = streak >= rule.movesInRow
    val shortClock = opponentClockMs.exists(_ < rule.minOpponentClockS * 1000)
    val early = ply / 2 + 1 <= rule.minMove // chessmen: M-221
    val mateSoon = byPly.get(ply).flatMap(_.mate).exists(m => m < 0 && -m <= rule.playOnMateIn) // M-221
    val fired = lost && !shortClock && !early && !mateSoon
    val start = ply - 2 * (streak - 1)
    val roll = Option.when(fired)(rollFor(start))
    val decision =
      if !lost then "play"
      else if early then "early"
      else if mateSoon then "mate"
      else if shortClock then "clock"
      else if roll.exists(_ < rule.probability) then "resign"
      else "roll"
    ResignCheck(rule, streak, byPly.get(ply).flatMap(evalCp), opponentClockMs, decision, roll, Option.when(fired)(start))

  /* CM-P021: how one move is searched; the master level (persona difficulty member-master) has its own */
  case class Search(multiPv: Int, movetimeMs: Int, nodes: Option[Int])

  // chessmen: CM-P022b, the book move tbase asks lila to search alone (one UCI move, else none)
  private val UciMove = "^[a-h][1-8][a-h][1-8][qrbn]?$".r
  /* chessmen: CM-P039, a search tbase asked for (moves from the current position, lines, node limit) */
  case class ChanceAsk(id: String, moves: List[String], multiPv: Int, nodes: Option[Int])

  def chanceSearches(diag: JsObject): List[ChanceAsk] =
    if !(diag \ "chance" \ "status").asOpt[String].contains("search") then Nil
    else
      ((diag \ "chance" \ "searches").asOpt[List[JsObject]] | Nil)
        .flatMap: o =>
          for
            id <- (o \ "id").asOpt[String]
            moves = (o \ "moves").asOpt[List[String]] | Nil
            if moves.forall(chess.format.Uci.Move(_).isDefined) && moves.sizeIs <= 12
          yield ChanceAsk(id, moves, ((o \ "multiPv").asOpt[Int] | 2).atLeast(1).atMost(64), (o \ "nodes").asOpt[Int].map(_.atLeast(100)))
        .take(10)

  def extendPosition(position: String, moves: List[String]): String =
    if moves.isEmpty then position
    else if position.contains(" moves ") then position + moves.mkString(" ", " ", "")
    else position + moves.mkString(" moves ", " ", "")

  def chanceResult(id: String, r: ChessmenEnginePool.Result): JsObject =
    Json.obj(
      "id" -> id,
      "lines" -> r.lines.distinctBy(_.uci).map: l =>
        Json.obj(
          "move" -> l.uci,
          "score" -> l.mate.fold(Json.obj("type" -> "cp", "value" -> l.cp.getOrElse(0)))(m => Json.obj("type" -> "mate", "value" -> m)),
          "pv" -> (if l.pv.nonEmpty then l.pv else List(l.uci))
        )
    )

  /* a member's or guest's standard game from the start: not a character, an assignment, a thematic opening or queen odds */
  // CM-P051: member = the human player's user id (chance testers)
  def chanceEligible(p: chessmenAi.Persona, fromStart: Boolean, standard: Boolean, member: Option[String] = None): Boolean =
    // chessmen: M-420, the welcome AI plants its chances itself (tbase's welcome rule), also with the chance switch off
    (chessmenAi.chance.allows(member) || p.difficulty == chessmenAi.Welcome.key) && fromStart && standard && p.startFen.isEmpty && p.character.isEmpty && p.assignment.isEmpty &&
      p.steer.isEmpty && p.strategy == chessmenAi.Persona.baselineStrategy

  def chanceBlock(g: ChessmenCiContext.Game, reply: Option[String], results: List[JsObject]): JsObject =
    val st = g.chance
    val reliefChance = g.persona.relief.exists(_.chance)
    Json.obj("search" -> true, "relief" -> reliefChance, "planted" -> st.planted, "lastPly" -> st.lastPly,
      "checked" -> st.checked) ++
      g.persona.opponentRating.fold(Json.obj())(r => Json.obj("rating" -> r)) ++ // the puzzle fits the player's hidden rating
      st.open.fold(Json.obj())(o =>
        Json.obj("open" -> Json.obj("ply" -> o.ply, "move" -> o.move, "solution" -> o.solution, "index" -> o.index,
          "reply" -> reply))
      ) ++ (if results.isEmpty then Json.obj() else Json.obj("results" -> results))

  def bookCheckMove(diag: JsObject): Option[String] =
    (diag \ "book" \ "check").asOpt[String].filter(UciMove.matches)
  /* CM-P022c: the bookCheck record says what happened to the checked move: played; rejected (beyond the 50 cp rule)
   * with another book move played instead (bookPlayed); or rejected with normal play */
  def bookCheckResult(checked: String, fromBook: Boolean, playedMove: String): JsObject =
    if fromBook && playedMove == checked then Json.obj("result" -> "played")
    else if fromBook then Json.obj("result" -> "rejected", "bookPlayed" -> playedMove)
    else Json.obj("result" -> "rejected")
  def searchFor(
      persona: chessmenAi.Persona,
      speed: String,
      clockMs: Option[Int],
      multiPv: Int,
      movetimeMs: Int,
      master: chessmenAi.Master = chessmenAi.master
  ): Search =
    // chessmen: M-245, a finish game's perfect defense searches like the master level
    if persona.difficulty != chessmenAi.Master.key && persona.difficulty != chessmenAi.FinishDefense then
      Search(multiPv, movetimeMs, None)
    else
      val (nodes, ms) = master.search(speed, clockMs)
      Search(master.multiPv, ms, nodes.some)

  /* the AI's evaluation when it decides: Stockfish's best line, from the AI's side (the side to move) */
  def evalOf(found: ChessmenEnginePool.Result, ply: Int): Option[Eval] =
    found.lines.headOption.flatMap: l =>
      l.mate.filter(_ != 0) match
        case Some(m) => Eval(ply, none, m.some).some
        case None => l.cp.map(cp => Eval(ply, cp.some, none))

  /* the persona in the decision log's game document (chessmen_ci_game) */
  def personaDoc(ctx: ChessmenCiContext.Game): BSONDocument =
    val p = ctx.persona
    BSONDocument(
      "status" -> (if ctx.personaRecorded then "recorded" else "derived"),
      "playing" -> p.playing,
      "strategy" -> p.strategy,
      "algorithm" -> p.algorithm,
      "configVersion" -> p.configVersion,
      "origin" -> p.origin,
      "from" -> p.from,
      "firstAiPly" -> p.firstAiPly,
      "rematchDepth" -> p.rematchDepth,
      "event" -> p.event, // TASK #035
      "opponentRating" -> p.opponentRating, // CM-P003
      "difficulty" -> p.difficulty, // CM-P006: the resolved tbase profile key
      "ladder" -> p.ladder,
      "character" -> p.character // CM-P028
    )

  /* the persona part of one move in the decision log (chessmen_ci_move): what was asked, what tbase applied, why not */
  def moveDoc(
      ctx: ChessmenCiContext.Game,
      previous: Option[Previous],
      sent: Boolean,
      ci: Option[JsObject],
      fallbacks: List[String],
      eval: Option[Eval],
      ply: Int
  ): BSONDocument =
    val p = ctx.persona
    val evals = ctx.evals.filter(_.ply < ply)
    BSONDocument(
      "status" -> (if ctx.personaRecorded then "recorded" else "derived"),
      "playing" -> p.playing,
      "strategy" -> p.strategy,
      "algorithm" -> p.algorithm,
      "configVersion" -> p.configVersion,
      "origin" -> p.origin,
      "sent" -> sent,
      "applied" -> ci.flatMap(c => (c \ "applied").asOpt[JsObject]).map(ChessmenCiLog.bson),
      "channel" -> ci.flatMap(c => (c \ "channel").asOpt[String]),
      "fallbacks" -> fallbacks.distinct,
      "eval" -> eval.map(_.bson),
      "context" -> BSONDocument(
        "recovery" -> ctx.recovery.key,
        "missingPlies" -> ctx.missingPlies.take(40),
        "evalHistory" -> evals.size,
        "recentLosses" -> previous.fold(0)(_.losses.size),
        "opponentBand" -> p.opponentBand.fold[BSONValue](BSONString("unknown"))(BSONInteger(_)),
        "opponentRating" -> p.opponentRating, // CM-P003: internal, absent unless persona.log-rating
        "difficulty" -> p.difficulty, // CM-P006
        "ladder" -> p.ladder
      )
    )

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
  def position(game: Game, moves: Seq[String], startFen: Option[String] = None): String =
    val sans = game.sans
    if game.variant.standard && !game.fromPosition && moves.size == sans.size then
      val std = standardCastling(moves, sans)
      if std.isEmpty then "startpos" else std.mkString("startpos moves ", " ", "")
    else
      startFen.filter(_ => moves.size == sans.size) match
        case Some(f) =>
          val std = standardCastling(moves, sans)
          if std.isEmpty then s"fen $f" else std.mkString(s"fen $f moves ", " ", "")
        case None => s"fen ${chess.format.Fen.write(game.chess).value}"

  /* castles (known from the SAN) written king to the g- or c-file; every other move as it is */
  def standardCastling(moves: Seq[String], sans: Seq[chess.format.pgn.SanStr]): Seq[String] =
    moves.zip(sans).map { (uci, san) =>
      val s = san.value
      if s.startsWith("O-O") && uci.length >= 4 then
        uci.take(2) + (if s.startsWith("O-O-O") then "c" else "g") + uci.charAt(1)
      else uci
    }
