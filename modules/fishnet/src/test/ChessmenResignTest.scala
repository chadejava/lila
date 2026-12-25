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

  // CM-P031b note / CM-P031c: once the rule fires, resign with the rule's probability, rolled once per lost streak
  private val bullet = ChessmenAiPlayer.ResignRule(-650, 2, 20, 0.135)
  private val lostEvals = Vector(cp(12, -800), cp(14, -800))

  test("the probability is read; absent or out of range: 1 (always, as before)"):
    val js = Json.obj("resign" -> Json.obj("thresholdCp" -> -650, "movesInRow" -> 2, "minOpponentClockS" -> 20, "probability" -> 0.135))
    assertEquals(ChessmenAiPlayer.resignRule(js \ "resign"), Some(bullet))
    assertEquals(ChessmenAiPlayer.resignRule(Json.obj("resign" -> Json.obj("thresholdCp" -> -650, "movesInRow" -> 2)) \ "resign").map(_.probability), Some(1.0))
    assertEquals(ChessmenAiPlayer.resignRule(Json.obj("resign" -> Json.obj("thresholdCp" -> -650, "movesInRow" -> 2, "probability" -> 1.5)) \ "resign").map(_.probability), Some(1.0))

  test("the rule fired: resign when the roll is under the probability, else play on (roll)"):
    assertEquals(ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), _ => 0.10).decision, "resign")
    val on = ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), _ => 0.50)
    assertEquals((on.decision, on.resign, on.roll), ("roll", false, Some(0.50)))

  test("no roll when the rule did not fire (not lost long enough, or the opponent short of time)"):
    assertEquals(ChessmenAiPlayer.resignCheck(bullet, Vector(cp(14, -800)), 14, Some(60000), _ => 0.0).roll, None)
    val c = ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(19000), _ => 0.0)
    assertEquals((c.decision, c.roll), ("clock", None))

  test("the log record has the probability and the roll"):
    val j = ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), _ => 0.42).json(14)
    assertEquals(((j \ "probability").as[Double], (j \ "roll").as[Double], (j \ "decision").as[String]), (0.135, 0.42, "roll"))

  test("over many games the share of resigned streaks follows the probability"):
    val n = 20000
    val resigned = (1 to n).count: g =>
      ChessmenAiPlayer.resignCheck(bullet, lostEvals, 14, Some(60000), ChessmenAiPlayer.streakRoll(s"game$g", _)).resign
    assert(math.abs(resigned.toDouble / n - 0.135) < 0.01, s"$resigned of $n")

  test("CM-P031c: one roll per lost streak: a failed roll stays failed while the streak lasts"):
    val gid = (1 to 1000).map(g => s"g$g").find(ChessmenAiPlayer.streakRoll(_, 12) >= 0.135).get
    val roll = ChessmenAiPlayer.streakRoll(gid, _)
    val moves = (14 to 40 by 2).map: ply =>
      ChessmenAiPlayer.resignCheck(bullet, (12 to ply by 2).map(cp(_, -900)).toVector, ply, Some(60000), roll)
    assert(moves.forall(_.decision == "roll"), moves.map(_.decision).mkString(","))
    assertEquals(moves.flatMap(_.streakStartPly).distinct, Seq(12))
    assertEquals(moves.flatMap(_.roll).distinct.size, 1)

  test("CM-P031c: the eval climbs above the threshold and falls back: a new streak, a new roll"):
    val evals = Vector(cp(10, -900), cp(12, -900), cp(14, -300), cp(16, -900), cp(18, -900))
    val c = ChessmenAiPlayer.resignCheck(bullet, evals, 18, Some(60000), ChessmenAiPlayer.streakRoll("abc", _))
    assertEquals(c.streakStartPly, Some(16))
    assertEquals(c.roll, Some(ChessmenAiPlayer.streakRoll("abc", 16)))
    assertNotEquals(ChessmenAiPlayer.streakRoll("abc", 16), ChessmenAiPlayer.streakRoll("abc", 10))

  test("CM-P031c: the streak roll is fixed by game and streak, in [0, 1)"):
    assertEquals(ChessmenAiPlayer.streakRoll("AbCd1234", 20), ChessmenAiPlayer.streakRoll("AbCd1234", 20))
    val rs = (1 to 5000).map(g => ChessmenAiPlayer.streakRoll(s"x$g", 20))
    assert(rs.forall(r => r >= 0 && r < 1))
    assert(math.abs(rs.sum / rs.size - 0.5) < 0.02)

  // chessmen: M-221, the member levels' extra conditions
  private val member = ChessmenAiPlayer.ResignRule(-700, 3, 20, 1.0, minMove = 20, playOnMateIn = 5)
  private def mate(ply: Int, m: Int) = Eval(ply, None, Some(m))

  test("M-221: the new fields are read from tbase's answer"):
    val js = Json.obj(
      "resign" -> Json.obj("thresholdCp" -> -700, "movesInRow" -> 3, "minOpponentClockS" -> 20, "minMove" -> 20, "playOnMateIn" -> 5)
    )
    assertEquals(ChessmenAiPlayer.resignRule(js \ "resign"), Some(member))

  test("M-221: never up to move 20"):
    val lost = Vector(cp(34, -900), cp(36, -900), cp(38, -900))
    assertEquals(ChessmenAiPlayer.resignCheck(member, lost, 38, Some(60000)).decision, "early") // move 20
    val later = Vector(cp(36, -900), cp(38, -900), cp(40, -900))
    assertEquals(ChessmenAiPlayer.resignCheck(member, later, 40, Some(60000)).decision, "resign") // move 21

  test("M-221: the member has a mate in 5 or fewer: play on and let them give it; a longer mate: resign"):
    val soon = Vector(cp(60, -900), cp(62, -900), mate(64, -4))
    assertEquals(ChessmenAiPlayer.resignCheck(member, soon, 64, Some(60000)).decision, "mate")
    val far = Vector(cp(60, -900), cp(62, -900), mate(64, -8))
    assertEquals(ChessmenAiPlayer.resignCheck(member, far, 64, Some(60000)).decision, "resign")

  test("M-221: the member has under 20 seconds: play on"):
    val lost = Vector(cp(60, -900), cp(62, -900), cp(64, -900))
    assertEquals(ChessmenAiPlayer.resignCheck(member, lost, 64, Some(19000)).decision, "clock")
