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
