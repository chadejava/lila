package lila.web

import chess.format.Fen

import lila.core.i18n.Translate

/* chessmen: practice positions ("Play this winning position").
 *
 * Integration point: for now a fixed list, one position per day. Later the positions, their
 * human difficulty and the opponent choice come from the chess.men system (product owner)
 * through the API; only `ofTheDay` and the case class need to change.
 *
 * The three measurements stay independent (Product Direction §5):
 * - evaluation: objective result of the position (here: endgame tablebase),
 * - difficulty: how hard it is for a human (None until the product owner's system exists),
 * - opponent strength: chosen when playing, not part of the position.
 *
 * Every position below was checked with the Lichess endgame tablebase API
 * (tablebase.lichess.ovh) on 2026-12-12: win for the side to move. */
object ChessmenPractice:

  enum Goal:
    // chessmen: Mate = a direct-mate composition of a curated collection (TASK #018, e.g. Sam Loyd)
    case Win, Draw, Save, Mate

  /* The engine check of an engine position (Chess Stream collection, PRACTICE_API.md "source":"engine"):
   * for the side to move, score in centipawns or mate in N moves, and the search depth. */
  case class EngineCheck(score: Option[Int], mate: Option[Int], depth: Option[Int])

  /* Texts are in the visitor's language (ChessmenText, conf/chessmen-text/). The API also sends English
   * texts; we use its codes (goal, sideToMove, topicKey) and fall back to its English only when needed. */
  case class Position(
      id: String,
      apiName: String, // the API's English topic title (fallback)
      fen: Fen.Full,
      goal: Goal,
      difficulty: Option[Int], // human difficulty, product owner's classification
      apiId: Option[Int] = None, // a position of the chess.men practice API (chess.college collection)
      objectiveText: Option[String] = None, // the API's English objective (with its move counts)
      topicKey: Option[String] = None,
      engine: Option[EngineCheck] = None, // an engine position: played out against Stockfish in the browser
      // chessmen: "Survive this losing position" (2026-12-14): the longest survival with perfect defence
      survivalMax: Option[Int] = None,
      // chessmen: a composition of a curated collection (TASK #018): its moves to mate and the collection's name
      mateIn: Option[Int] = None,
      collection: Option[String] = None
  ):
    def isPuzzle: Boolean = goal == Goal.Mate
    // a puzzle's label: the theme's name in the visitor's language when there is one (TASK #025: topic.mate-in-one),
    // else the collection's own name (e.g. "Sam Loyd")
    def collectionLabel(using Translate): Option[String] =
      topicKey.map(k => s"topic.$k").filter(ChessmenText.has).map(ChessmenText(_)).orElse(collection)
    // chessmen analytics (TASK #015): win, draw, save or survival; the topic key only when it is a plain slug
    def analyticsType: String =
      if survivalMax.isDefined then "survival" else if isPuzzle then "puzzle" else goalKey
    def analyticsTopic: Option[String] = topicKey.map(_.toLowerCase).filter(_.matches("[a-z0-9_-]{1,32}"))
    def color: chess.Color = chess.Color.fromWhite(fen.value.split(' ').lift(1).forall(_ != "b"))
    def name(using Translate): String =
      val key = topicKey.fold(s"builtin.$id")(k => s"topic.$k")
      if ChessmenText.has(key) then ChessmenText(key) else apiName
    // the move count of draw / save objectives comes from the API's text ("... for 10 moves.")
    private def moveCount: Option[String] = objectiveText.flatMap("""(\d+) moves""".r.findFirstMatchIn(_)).map(_.group(1))
    def objective(using Translate): String =
      val key = s"practice.objective.$goalKey.${color.fold("white", "black")}"
      survivalMax.fold(objectiveFor(key))(n => ChessmenText("practice.survival.objective", n.toString))
    private def objectiveFor(key: String)(using Translate): String =
      goal match
        case Goal.Win => ChessmenText(key)
        case Goal.Mate => ChessmenText(key, mateIn.fold("?")(_.toString))
        case _ => moveCount.fold(objectiveText.getOrElse(ChessmenText(key, "?")))(n => ChessmenText(key, n))
    // page and card titles per goal (Product Direction: winning, drawn and losing positions)
    def title(using Translate): String = goal match
      case Goal.Win => ChessmenText("practice.winTitle")
      case Goal.Draw => ChessmenText("practice.holdTitle")
      case Goal.Save => ChessmenText("practice.saveTitle")
      case Goal.Mate => ChessmenText("practice.mateTitle")
    def kind(using Translate): String = ChessmenText(s"practice.kind.$goalKey")
    def evaluation(using Translate): String = ChessmenText(s"practice.eval.$goalKey")
    // wording (Chacha 2026-12-12): never name chess.college or the tablebase, say "endgames collection"
    def evaluationSource(using Translate): String =
      ChessmenText(if engine.isDefined then "practice.evalSource.engine" else "practice.evalSource")
    // the engine number, e.g. "+5.8 (depth 23)" or "mate in 13 (depth 78)"; shown on request (Chacha 2026-12-13)
    def engineNumber(using Translate): Option[String] =
      engine.flatMap: e =>
        val value = e.mate
          .map(m => ChessmenText("practice.engineMate", m.toString))
          .orElse(e.score.map(cp => f"${if cp >= 0 then "+" else ""}${cp / 100.0}%.1f"))
        value.map(v => e.depth.fold(v)(d => s"$v (${ChessmenText("practice.engineDepth", d.toString)})"))
    def goalKey: String = goal match
      case Goal.Win => "win"
      case Goal.Draw => "draw"
      case Goal.Save => "save"
      case Goal.Mate => "mate"
    def board: Fen.Board = Fen.Board(fen.value.takeWhile(_ != ' '))
    // API positions: our practice page, played against the chess.college tablebase (ChessmenPracticeApi).
    // Built-in positions: the analysis board "practice with computer", Stockfish in the browser.
    def playUrl: String = apiId.fold(s"/analysis/${fen.value.replace(" ", "_")}#practice")(id => s"/position/$id")
    def aiPlayer(using Translate): String =
      ChessmenText(
        if engine.isDefined then "practice.ai.engine" else if apiId.isDefined then "practice.ai.api" else "practice.ai.builtin"
      )

  private def win(id: String, name: String, fen: String) =
    Position(id, name, Fen.Full(fen), Goal.Win, None)

  val winning: Vector[Position] = Vector(
    win("lucena", "Rook and pawn: the Lucena position", "1K1k4/1P6/8/8/8/8/r7/2R5 w - - 0 1"),
    win("kqk", "Queen against a lone king", "8/8/8/4k3/8/8/8/3QK3 w - - 0 1"),
    win("krk", "Rook against a lone king", "8/8/8/4k3/8/8/8/R3K3 w - - 0 1"),
    win("kbnk", "Bishop and knight against a lone king", "8/8/8/4k3/8/8/8/2BNK3 w - - 0 1"),
    win("kpk", "King and pawn: take the opposition", "4k3/8/4K3/4P3/8/8/8/8 w - - 0 1"),
    win("kbbk", "Two bishops against a lone king", "8/8/8/4k3/8/8/8/2B1KB2 w - - 0 1"),
    win("kqkp", "Queen against a pawn on the seventh rank", "8/8/8/8/1k6/8/1p6/4K2Q w - - 0 1")
  )

  /* A position of the API answer ("position" object of PRACTICE_API.md). None if it cannot be read. */
  def fromApi(js: play.api.libs.json.JsObject): Option[Position] =
    for
      id <- (js \ "id").asOpt[Int]
      fen <- (js \ "fen").asOpt[String]
      if fen.nonEmpty
    yield Position(
      id = s"api-$id",
      apiName = (js \ "topic").asOpt[String].filter(_.nonEmpty).getOrElse("Endgame"),
      fen = Fen.Full(fen),
      goal = goalOf((js \ "goal").asOpt[String]),
      difficulty = (js \ "difficulty").asOpt[Int],
      apiId = id.some,
      objectiveText = (js \ "objective").asOpt[String].filter(_.nonEmpty),
      survivalMax = (js \ "survival" \ "maxMoves").asOpt[Int].filter(_ > 0),
      topicKey = (js \ "topicKey").asOpt[String].filter(_.nonEmpty),
      mateIn = (js \ "mateIn").asOpt[Int].filter(_ > 0),
      collection = (js \ "collection" \ "name").asOpt[String].filter(_.nonEmpty),
      engine = Option
        .when((js \ "source").asOpt[String].contains("engine")):
          EngineCheck(
            score = (js \ "engine" \ "score").asOpt[Int],
            mate = (js \ "engine" \ "mate").asOpt[Int],
            depth = (js \ "engine" \ "depth").asOpt[Int]
          )
    )

  /* chessmen: queen odds on the home card (TASK #027 phase 1.2), a virtual position: the normal start without the
   * computer's queen, the visitor's colour picked at random and the board seen from that side. Play opens the queen
   * odds page with that colour chosen; nothing starts until the visitor picks a clock there. */
  case class QueenOddsHero(visitorWhite: Boolean):
    def color: chess.Color = chess.Color.fromWhite(visitorWhite)
    def fen: String = lila.core.chessmenAi.queenOdds.fenFor(aiWhite = !visitorWhite)
    def board: Fen.Board = Fen.Board(fen.takeWhile(_ != ' '))
    def colorKey: String = if visitorWhite then "white" else "black"
    def playUrl: String = s"/queen-odds?color=$colorKey&from=hero"

  object QueenOddsHero:
    def random: QueenOddsHero = QueenOddsHero(scala.util.Random.nextBoolean())

  private def goalOf(key: Option[String]): Goal = key match
    case Some("draw") => Goal.Draw
    case Some("save") => Goal.Save
    case Some("mate") => Goal.Mate
    case _ => Goal.Win

  def ofTheDay(date: java.time.LocalDate = java.time.LocalDate.now): Position =
    winning((date.toEpochDay % winning.size).toInt)
