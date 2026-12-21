package lila.fishnet

import play.api.libs.json.*
import reactivemongo.api.bson.*

import lila.core.chessmenAi.{ Capabilities, Persona, PersonaSettings }

/* chessmen: the compact game context lila keeps for each AI game and sends to tbase in the ci block (TASK #024 phase 2,
 * lila-fork/docs/CHESS_INTELLIGENCE.md "Persona and game context"). tbase stays stateless: everything a decision may
 * use comes with the request.
 *
 * In memory per game (ChessmenAiPlayer): the persona, the AI's own evaluations by ply, the previous decision (its kind,
 * the reply its line expected, the recent losses for the mistake cooldown). Opening moves, start position and clocks
 * come from the game itself. After a lila restart the context is rebuilt once per game from the decision log
 * (chessmen_ci_move), never on every move; what the log does not have is reported as a partial recovery and the game
 * goes on with what is there. Pure functions here; the database and HTTP parts are in ChessmenAiPlayer. */
object ChessmenCiContext:

  /* one AI evaluation: the best Stockfish line when the AI decided, from the AI's side (cp, or mate in n) */
  case class Eval(ply: Int, cp: Option[Int], mate: Option[Int]):
    def json: JsObject = mate.fold(Json.obj("ply" -> ply, "cp" -> cp.getOrElse(0)))(m => Json.obj("ply" -> ply, "mate" -> m))
    def bson: BSONDocument = BSONDocument("ply" -> ply, "cp" -> cp, "mate" -> mate)

  /* the AI's last decision: its kind (CI category) and the reply its line expected; the counted losses, newest first */
  // chessmen: CM-P018, moves = the AI's own last moves (UCI, newest first) for tbase's back-and-forth rule
  case class Previous(
      category: String,
      expectedReply: Option[String],
      losses: List[Int] = Nil,
      moves: List[String] = Nil,
      mistakes: Int = 0 // CM-P021: the AI's deliberate mistakes in this game so far
  )

  /* chessmen: CM-P052, tbase's "fast" premove for the AI's move at `ply`: after reply x, play y (cp = the score of the
   * line it came from, from the AI's side) without a search */
  case class Premove(ply: Int, x: String, y: String, cp: Int)

  /* how the context of a game was obtained */
  enum Recovery(val key: String):
    case Fresh extends Recovery("fresh") // kept in memory since the game's first AI move
    case Restored extends Recovery("restored") // rebuilt from the decision log, every earlier AI move found
    case Partial extends Recovery("partial") // rebuilt, some earlier AI moves had no record
    case Unavailable extends Recovery("unavailable") // earlier AI moves, none recorded (log off, or expired)

  /* chessmen: CM-P039 */
  case class ChanceOpen(ply: Int, move: String, solution: List[String], index: Int)
  // checked: the AI moves of this game where chance searches ran (CM-P040b, the level's maxCheckedMovesPerGame);
  // kept in memory only, so a lila restart starts the count again
  case class ChanceState(planted: Int, lastPly: Int, open: Option[ChanceOpen], checked: Int = 0)

  final class Game(
      val persona: Persona,
      val personaRecorded: Boolean, // false: no record (a game from before phase 2): the baseline, derived
      val recovery: Recovery,
      val missingPlies: List[Int]
  ):
    @volatile var previous: Option[Previous] = None
    @volatile var premove: Option[Premove] = None // chessmen: CM-P052
    @volatile var evals: Vector[Eval] = Vector.empty
    // chessmen: CM-P039, the game's planted chances: how many (from the persona after a restart), the last one's ply and
    // the one still open (the player is on its solution); tbase decides, lila keeps the state and sends it back
    @volatile var chance: ChanceState = ChanceState(persona.chances, -1, None)
    // set when tbase refused a ci block for this game: later moves go without it (logged once)
    @volatile var ciRefused: Option[String] = None
    // fallback reasons already written to the log for this game (each is logged once, recorded on every move)
    val logged = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()

    def addEval(e: Eval, max: Int): Unit = evals = keepFirstAndLast(evals.filter(_.ply < e.ply) :+ e, max)

  /* At most `max` evaluations: the first one (the start evaluation, for strategies that compare with it) and the most
   * recent ones, in ply order. */
  def keepFirstAndLast(all: Vector[Eval], max: Int): Vector[Eval] =
    if max <= 0 then Vector.empty
    else if all.size <= max then all
    else if max == 1 then all.takeRight(1)
    else all.head +: all.takeRight(max - 1)

  /* the plies at which the AI was to move, from its first AI ply up to (not including) the current ply */
  def aiPliesBefore(firstAiPly: Int, current: Int): List[Int] =
    (firstAiPly until current by 2).toList

  /* A persona for a game without a record (created before phase 2, or a record that could not be read): the
   * baseline, the strength and thinking personality of aiLevel, origin as far as lila knows it. Not stored. */
  def derived(gameId: String, level: Int, aiWhite: Boolean, continuation: Option[(String, Int)], clock: Option[chess.Clock.Config]): Persona =
    val start = continuation.fold(0)(_._2)
    Persona(
      gameId = gameId,
      level = level,
      aiColor = if aiWhite then "white" else "black",
      playing = Persona.baselinePlaying,
      strategy = Persona.baselineStrategy,
      algorithm = Persona.baselineAlgorithm,
      configVersion = none,
      origin = continuation.fold("unknown")(_ => "substitution"),
      from = continuation.map(_._1),
      firstAiPly = lila.core.chessmenAi.firstAiPly(start, aiWhite),
      opponentBand = none,
      startFen = none,
      timeControl = clock.map(_.show),
      speed = clock.fold("rapid")(lila.core.chessmenAi.speedOf)
    )

  /* What lila rebuilds from the decision log of a game: the logged AI moves (projection of chessmen_ci_move), oldest
   * first. Only moves before the current ply count. */
  case class Recovered(recovery: Recovery, missing: List[Int], previous: Option[Previous], evals: Vector[Eval])

  def recover(docs: List[BSONDocument], firstAiPly: Int, currentPly: Int, maxEvals: Int): Recovered =
    val expected = aiPliesBefore(firstAiPly, currentPly)
    val byPly = docs.flatMap(d => d.int("ply").map(_ -> d)).filter(_._1 < currentPly).sortBy(_._1)
    val have = byPly.map(_._1).toSet
    val missing = expected.filterNot(have)
    val recovery =
      if expected.isEmpty then Recovery.Fresh
      else if byPly.isEmpty then Recovery.Unavailable
      else if missing.isEmpty then Recovery.Restored
      else Recovery.Partial
    val evals = byPly.flatMap((ply, d) => evalOf(d).map(_.copy(ply = ply))).toVector
    val previous = byPly.lastOption.map: (_, d) =>
      val chosen = d.getAsOpt[BSONDocument]("move").flatMap(_.string("uci"))
      val cands = d.getAsOpt[List[BSONDocument]]("candidates").getOrElse(Nil)
      Previous(
        category = d.getAsOpt[BSONDocument]("timing").flatMap(_.string("category")) | "",
        expectedReply = cands.find(c => c.string("uci") == chosen).flatMap(_.string("expectedReply")),
        losses = byPly.reverse
          .flatMap((_, d) => d.getAsOpt[BSONDocument]("decision").flatMap(_.child("defense")).flatMap(_.int("countedLossCp")))
          .take(6),
        moves = byPly.reverse
          .flatMap((_, d) => d.getAsOpt[BSONDocument]("move").flatMap(_.string("uci")))
          .take(3),
        // chessmen: CM-P039, a planted chance counts as one of the deliberate mistakes
        mistakes = byPly.count((_, d) =>
          d.getAsOpt[BSONDocument]("decision").flatMap(_.string("reason")).exists(r => r == "mistake" || r == "chance")
        )
      )
    Recovered(recovery, missing, previous, keepFirstAndLast(evals, maxEvals))

  /* the evaluation of a logged decision: the recorded one (phase 2), else the best (rank 1) candidate's score */
  def evalOf(d: BSONDocument): Option[Eval] =
    d.child("persona").flatMap(_.child("eval")) match
      case Some(e) if e.int("cp").isDefined || e.int("mate").isDefined => Eval(0, e.int("cp"), e.int("mate")).some
      case _ =>
        val cands = d.getAsOpt[List[BSONDocument]]("candidates").getOrElse(Nil)
        cands.find(_.int("rank").contains(1)).orElse(cands.headOption).flatMap: c =>
          if c.int("mate").isDefined || c.int("cp").isDefined then Eval(0, c.int("cp"), c.int("mate")).some else none

  /* Whether this request carries the ci block, and if not why (a fallback reason, logged): the block goes only to a
   * tbase that said it reads it and can play every id of the persona on lila's channel. */
  def sendDecision(s: PersonaSettings, caps: Option[Capabilities], g: Game): Either[String, Capabilities] =
    if !s.enabled then Left("persona-off")
    else if !s.sendCi then Left("send-ci-off")
    else
      g.ciRefused match
        case Some(code) => Left(s"ci-refused:$code")
        case None =>
          caps match
            case None => Left("capabilities-unknown")
            case Some(c) if !c.enabled => Left("ci-switched-off-at-tbase")
            case Some(c) if !c.contracts(1) => Left("contract-unsupported")
            case Some(c) =>
              List(g.persona.playing, g.persona.strategy, g.persona.algorithm).find(id => !c.allows(id)) match
                case Some(id) => Left(s"persona-unsupported:$id")
                case None => Right(c)

  /* The ci block (contract 1). Never a channel (tbase takes it from the caller's address), never an identity. */
  def block(
      g: Game,
      caps: Capabilities,
      s: PersonaSettings,
      ply: Int,
      gameMoves: Seq[String], // the game's moves from its start, UCI, castling king to g/c (empty: not known)
      fromStart: Boolean // gameMoves covers the game from its first move
  ): JsObject =
    val p = g.persona
    val maxEvals = math.min(s.maxEvalHistory, caps.maxEvalHistory)
    val maxOpening = math.min(s.openingPlies, caps.maxOpeningPlies)
    val persona = Json.obj("playing" -> p.playing, "strategy" -> p.strategy, "algorithm" -> p.algorithm) ++
      p.configVersion
        .filter(_ => caps.accepts("persona.configVersion"))
        .fold(Json.obj())(v => Json.obj("configVersion" -> v))
    val evals = keepFirstAndLast(g.evals.filter(e => e.ply >= 0 && e.ply < ply), maxEvals)
    val state = Json.obj(
      "evalHistory" -> evals.map(_.json),
      "openingMoves" -> (if fromStart then gameMoves.take(maxOpening).toList else List.empty[String]),
      "opponentBand" -> p.opponentBand.fold[JsValue](JsString("unknown"))(JsNumber(_))
    ) ++ p.startFen.fold(Json.obj())(f => Json.obj("startFen" -> f))
    Json.obj("contract" -> 1, "persona" -> persona, "state" -> state)

  /* tbase refused the ci block itself (not the move): the request is sent again without it */
  def ciRefusal(status: Int, js: JsValue): Option[String] =
    if status != 400 then none
    else (js \ "code").asOpt[String].filter(c => c == "ci" || c.startsWith("ci-"))

  /* Capabilities from ci.ashx?action=config (phase 1 tbase: no channel, active or accepts; then every known id) */
  def capabilities(js: JsValue): Option[Capabilities] =
    for
      version <- (js \ "configVersion").asOpt[String]
      ci <- (js \ "ci").asOpt[JsObject]
    yield
      def strs(k: String) = (ci \ k).asOpt[List[String]].getOrElse(Nil).toSet
      Capabilities(
        configVersion = version,
        enabled = (ci \ "enabled").asOpt[Boolean] | false,
        contracts = (ci \ "contracts").asOpt[List[Int]].getOrElse(Nil).toSet,
        ids = strs("strategies") ++ strs("personalities") ++ strs("algorithms"),
        active = (ci \ "active").asOpt[List[String]].map(_.toSet),
        channel = (ci \ "channel").asOpt[String],
        accepts = strs("accepts"),
        maxEvalHistory = (ci \ "maxEvalHistory").asOpt[Int] | 0,
        maxOpeningPlies = (ci \ "maxOpeningPlies").asOpt[Int] | 0
      )
