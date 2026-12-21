package lila.core

import lila.core.chessmenAi as cai
import lila.core.chessmenAi.Persona

/* chessmen: CM-P028. A CHARACTER (a clone of a real player, e4cool) plays the tbase profile character-<id>-<speed>,
 * for its testers only; it is never a relief game and has its own AI rating seeds (Lichess - 300). */
final class ChessmenCharacterTest extends munit.FunSuite:

  private def persona(speed: String, character: Option[String]) = Persona(
    gameId = "abcd1234",
    level = 125,
    aiColor = "white",
    playing = Persona.baselinePlaying,
    strategy = Persona.baselineStrategy,
    algorithm = Persona.baselineAlgorithm,
    configVersion = None,
    origin = "new-game",
    from = None,
    firstAiPly = 0,
    opponentBand = Some(3),
    startFen = None,
    timeControl = Some("3+2"),
    speed = speed,
    character = character
  )

  test("a character plays its profile for the game's speed, whatever else is set"):
    assertEquals(persona("blitz", Some("e4cool")).difficulty, "character-e4cool-blitz")
    assertEquals(persona("bullet", Some("e4cool")).copy(master = true, ladder = Some(4)).difficulty, "character-e4cool-bullet")
    assertEquals(persona("blitz", None).difficulty, "expert") // no character: as before

  test("a character game is never a relief game"):
    val r = cai.Relief(enabled = true)
    assertEquals(cai.withRelief(persona("blitz", Some("e4cool")), Some(3), None, r).relief, None)
    assert(cai.withRelief(persona("blitz", None), Some(3), None, r).relief.isDefined)

  test("strengths are Lichess - 300 and become the AI rating seeds per speed"):
    cai.setCharacters(
      List(
        cai.Character("e4cool", strengths = cai.Character.defaultStrengths("e4cool")),
        // CM-P040b: a character from config; classical has no value and takes rapid's
        cai.Character("isnusun", strengths = Map("bullet" -> 610, "blitz" -> 1000, "rapid" -> 810))
      )
    )
    assertEquals(
      cai.Character.seeds,
      Map(
        "character-e4cool-bullet" -> 1200,
        "character-e4cool-blitz" -> 1420,
        "character-e4cool-rapid" -> 1600,
        "character-e4cool-classical" -> 1700,
        "character-isnusun-bullet" -> 610,
        "character-isnusun-blitz" -> 1000,
        "character-isnusun-rapid" -> 810,
        "character-isnusun-classical" -> 810
      )
    )
    assertEquals(cai.Character.ids, List("e4cool", "isnusun"))
    cai.setCharacters(Nil)

  test("CM-P040b: character ids from config are plain lower-case names"):
    assert(cai.Character.validId("isnusun") && cai.Character.validId("e4cool"))
    assert(!cai.Character.validId("Isnusun") && !cai.Character.validId("a") && !cai.Character.validId("x-y"))

  test("testers only, and only with the switch on"):
    cai.setCharacters(List(cai.Character("e4cool", enabled = true, testers = Set("1001001001", "1001004384"))))
    assert(cai.characterFor("e4cool", "1001001001").isDefined)
    assert(cai.characterFor("e4cool", "1001004384").isDefined)
    assertEquals(cai.characterFor("e4cool", "1001000002"), None)
    assertEquals(cai.characterFor("other", "1001001001"), None)
    cai.setCharacters(List(cai.Character("e4cool", enabled = false, testers = Set("1001001001"))))
    assertEquals(cai.characterFor("e4cool", "1001001001"), None)
    cai.setCharacters(Nil)
