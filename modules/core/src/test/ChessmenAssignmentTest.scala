package lila.core

import lila.core.chessmenAi as cai
import lila.core.chessmenAi.Persona

/* chessmen: CM-P037. A coach's assignment game (origin "assignment") plays a level fixed at its start: relief never
 * applies inside it, while its losses still count toward the relief streak of later normal games. */
final class ChessmenAssignmentTest extends munit.FunSuite:

  private def persona(origin: String) = Persona(
    gameId = "abcd1234",
    level = 123,
    aiColor = "black",
    playing = Persona.baselinePlaying,
    strategy = Persona.baselineStrategy,
    algorithm = Persona.baselineAlgorithm,
    configVersion = None,
    origin = origin,
    from = None,
    firstAiPly = 1,
    opponentBand = Some(3),
    startFen = None,
    timeControl = Some("5+3"),
    speed = "blitz",
    assignment = Option.when(origin == "assignment")("T" * 43)
  )

  test("an assignment game is never a relief game"):
    val r = cai.Relief(enabled = true)
    assertEquals(cai.withRelief(persona("assignment"), Some(3), None, r).relief, None)
    assertEquals(cai.withRelief(persona("assignment"), Some(3), Some(4), r).relief, None)
    assert(cai.withRelief(persona("new-game"), Some(3), None, r).relief.isDefined) // a normal game: as before

  test("its level is the one it started with"):
    assertEquals(persona("assignment").difficulty, "intermediate")
    assertEquals(persona("assignment").copy(master = true).difficulty, cai.Master.key)

  test("losses in assignment games still count toward later relief"):
    // reliefLosses reads every counted finished game, whatever its origin: two losses in a row trigger it
    assertEquals(cai.reliefLosses(List(-1, -1), cai.Relief(enabled = true)), Some(2))
    assertEquals(cai.reliefLosses(List(-1, 1, -1), cai.Relief(enabled = true)), None)
