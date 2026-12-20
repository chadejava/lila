package lila.fishnet

import play.api.libs.json.Json

import ChessmenCiContext.Eval

/* chessmen: CM-P031b. A character's resign rule (tbase passes the profile's "resign" block on; lila counts the AI's own
 * moves in a row at or below the threshold and resigns, unless the opponent is short of time). */
final class ChessmenResignTest extends munit.FunSuite:

  private val rule = ChessmenAiPlayer.ResignRule(-650, 2, 20)
  private def cp(ply: Int, v: Int) = Eval(ply, Some(v), None)
  private def check(evals: Vector[Eval], ply: Int, clockMs: Option[Int] = Some(60000)) =
    ChessmenAiPlayer.resignCheck(rule, evals, ply, clockMs)

  test("the rule is read from tbase's answer; switched off or incomplete: none"):
    val js = Json.obj("resign" -> Json.obj("enabled" -> true, "thresholdCp" -> -650, "movesInRow" -> 2, "minOpponentClockS" -> 20))
    assertEquals(ChessmenAiPlayer.resignRule(js \ "resign"), Some(rule))
    assertEquals(ChessmenAiPlayer.resignRule(Json.obj("resign" -> Json.obj("enabled" -> false, "thresholdCp" -> -650, "movesInRow" -> 2)) \ "resign"), None)
    assertEquals(ChessmenAiPlayer.resignRule(Json.obj("resign" -> Json.obj("movesInRow" -> 2)) \ "resign"), None)
    assertEquals(ChessmenAiPlayer.resignRule(Json.obj() \ "resign"), None)
    assertEquals(
      ChessmenAiPlayer.resignRule(Json.obj("resign" -> Json.obj("thresholdCp" -> -500, "movesInRow" -> 3)) \ "resign"),
      Some(ChessmenAiPlayer.ResignRule(-500, 3, 0))
    )

  test("lost for 2 own moves in a row: resign"):
    val c = check(Vector(cp(10, -100), cp(12, -700), cp(14, -650)), 14)
    assertEquals((c.decision, c.streak, c.evalCp), ("resign", 2, Some(-650)))

  test("only this move lost, or the run broken: play on"):
    assertEquals(check(Vector(cp(12, -300), cp(14, -900)), 14).decision, "play")
    assertEquals(check(Vector(cp(10, -900), cp(12, -200), cp(14, -900)), 14).streak, 1)
    // a missing evaluation breaks the run
    assertEquals(check(Vector(cp(10, -900), cp(14, -900)), 14).decision, "play")

  test("the opponent under minOpponentClockS: play on (clock), at the limit: resign"):
    val evals = Vector(cp(12, -800), cp(14, -800))
    assertEquals(check(evals, 14, Some(19999)).decision, "clock")
    assertEquals(check(evals, 14, Some(20000)).decision, "resign")
    assertEquals(check(evals, 14, None).decision, "resign")

  test("a mate against the AI counts as lost, a mate for it does not"):
    assertEquals(check(Vector(cp(12, -700), Eval(14, None, Some(-3))), 14).decision, "resign")
    assertEquals(check(Vector(cp(12, -700), Eval(14, None, Some(2))), 14).decision, "play")

  test("the log record has the move number and the decision"):
    val j = check(Vector(cp(38, -700), cp(40, -900)), 40).json(40)
    assertEquals((j \ "moveNumber").as[Int], 21)
    assertEquals((j \ "decision").as[String], "resign")
    assertEquals((j \ "streak").as[Int], 2)

  // CM-P031b note: once the rule fires, resign with the rule's probability (rolled on each move)
  private val bullet = ChessmenAiPlayer.ResignRule(-650, 2, 20, 0.135)
  private val lostEvals = Vector(cp(12, -800), cp(14, -800))

  test("the probability is read; absent or out of range: 1 (always, as before)"):
    val js = Json.obj("resign" -> Json.obj("thresholdCp" -> -650, "movesInRow" -> 2, "minOpponentClockS" -> 20, "probability" -> 0.135))
    assertEquals(ChessmenAiPlayer.resignRule(js \ "resign"), Some(bullet))
    assertEquals(ChessmenAiPlayer.resignRule(Json.obj("resign" -> Json.obj("thresholdCp" -> -650, "movesInRow" -> 2)) \ "resign").map(_.probability), Some(1.0))
    assertEquals(ChessmenAiPlayer.resignRule(Json.obj("resign" -> Json.obj("thresholdCp" -> -650, "movesInRow" -> 2, "probability" -> 1.5)) \ "resign").map(_.probability), Some(1.0))

  test("the rule fired: resign when the roll is under the probability, else play on (roll)"):
    assertEquals(ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), 0.10).decision, "resign")
    val on = ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), 0.50)
    assertEquals((on.decision, on.resign, on.roll), ("roll", false, Some(0.50)))

  test("no roll when the rule did not fire (not lost long enough, or the opponent short of time)"):
    assertEquals(ChessmenAiPlayer.resignCheck(bullet, Vector(cp(14, -800)), 14, Some(60000), 0.0).roll, None)
    val c = ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(19000), 0.0)
    assertEquals((c.decision, c.roll), ("clock", None))

  test("the log record has the probability and the roll"):
    val j = ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), 0.42).json(14)
    assertEquals(((j \ "probability").as[Double], (j \ "roll").as[Double], (j \ "decision").as[String]), (0.135, 0.42, "roll"))

  test("over many moves the share of resignations follows the probability"):
    val rnd = new scala.util.Random(7)
    val n = 20000
    val resigned = (1 to n).count(_ => ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), rnd.nextDouble()).resign)
    assert(math.abs(resigned.toDouble / n - 0.135) < 0.01, s"$resigned of $n")
