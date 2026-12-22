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
    cai.setCharacters(List(cai.Character("e4cool", enabled = true, testers = Set("9990000101", "9990000102"))))
    assert(cai.characterFor("e4cool", "9990000101").isDefined)
    assert(cai.characterFor("e4cool", "9990000102").isDefined)
    assertEquals(cai.characterFor("e4cool", "9990000104"), None)
    assertEquals(cai.characterFor("other", "9990000101"), None)
    cai.setCharacters(List(cai.Character("e4cool", enabled = false, testers = Set("9990000101"))))
    assertEquals(cai.characterFor("e4cool", "9990000101"), None)
    cai.setCharacters(Nil)

  // chessmen: CM-P047, roaming characters in Quick Pairing and substitution
  private val roamOn = cai.Roam(
    enabled = true,
    characters = List("e4cool", "isnusun"),
    self = Map("isnusun" -> Set("9990000103"), "e4cool" -> Set("9990000101"))
  )
  private def withRoamCharacters(f: => Unit): Unit =
    cai.setCharacters(
      List(
        cai.Character("e4cool", enabled = true, strengths = cai.Character.defaultStrengths("e4cool")),
        cai.Character("isnusun", enabled = true, strengths = Map("bullet" -> 610, "blitz" -> 1000, "rapid" -> 810)),
        cai.Character("rookie", enabled = true, strengths = Map("blitz" -> 100))
      )
    )
    try f
    finally cai.setCharacters(Nil)

  test("CM-P047: candidates within the range, own speeds only, never the person behind it, only listed and on"):
    withRoamCharacters:
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1100, roamOn), List("isnusun" -> 1000))
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1150, roamOn), List("isnusun" -> 1000)) // 150: in
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1151, roamOn), Nil) // isnusun 151 below, e4cool 269 above
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1300, roamOn), List("e4cool" -> 1420))
      // isnusun has no classical strength of its own: not a classical candidate (the /ai link still plays rapid's)
      assertEquals(cai.roamCandidates("9990000104", "classical", 810, roamOn), Nil)
      assertEquals(cai.roamCandidates("9990000103", "blitz", 1000, roamOn), Nil) // the person behind isnusun
      assertEquals(cai.roamCandidates("9990000101", "blitz", 1420, roamOn), Nil) // the person behind e4cool
      assertEquals(cai.roamCandidates("9990000104", "blitz", 100, roamOn), Nil) // rookie is not in the roam list
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1000, roamOn.copy(enabled = false)), Nil)
      cai.setCharacters(List(cai.Character("isnusun", enabled = false, strengths = Map("blitz" -> 1000))))
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1000, roamOn), Nil) // its switch is off

  // chessmen: CM-P054, the switch character.<id>.enabled from the chess.men settings (lila ChessmenSettings copies the
  // character with enabled = false): that character no longer roams, the others still do, and it comes back when on
  test("CM-P054: a character switched off in the settings stops roaming, the others go on"):
    withRoamCharacters:
      val all = cai.characters.values.toList
      def switchE4cool(on: Boolean) = cai.setCharacters(all.map(c => if c.id == "e4cool" then c.copy(enabled = on) else c))
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1300, roamOn), List("e4cool" -> 1420))
      switchE4cool(false)
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1300, roamOn), Nil)
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1100, roamOn), List("isnusun" -> 1000))
      assert(!cai.characters("e4cool").allows("9990000104"))
      switchE4cool(true)
      assertEquals(cai.roamCandidates("9990000104", "blitz", 1300, roamOn), List("e4cool" -> 1420))

  test("CM-P047: the character's own AI rating replaces its seed, closest first"):
    withRoamCharacters:
      cai.setCharacterRating("character-isnusun-blitz", 1290.4)
      try
        assertEquals(cai.roamCandidates("9990000104", "blitz", 1350, roamOn), List("isnusun" -> 1290, "e4cool" -> 1420))
        assertEquals(cai.roamCandidates("9990000104", "blitz", 1000, roamOn), Nil)
      finally cai.setCharacterRating("character-isnusun-blitz", 1000)

  test("CM-P047: at most 1 in 4 of the last 10 AI games, drawn with the share"):
    val r = roamOn
    assertEquals(r.maxInWindow, 2)
    assert(cai.roamAllowed(Nil, r))
    assert(cai.roamAllowed(List(true), r))
    assert(!cai.roamAllowed(List(true, false, false, true), r))
    // only the previous 9 games count: an old character game drops out
    assert(cai.roamAllowed(List.fill(8)(false) ++ List(true, true), r))
    assert(!cai.roamAllowed(List.fill(7)(false) ++ List(true, true), r))
    val c = List("isnusun" -> 1000, "e4cool" -> 1100)
    assertEquals(cai.roamPick(c, Nil, 0.10, 0.0, r), Some("isnusun" -> 1000))
    assertEquals(cai.roamPick(c, Nil, 0.10, 0.99, r), Some("e4cool" -> 1100))
    assertEquals(cai.roamPick(c, Nil, 0.30, 0.0, r), None) // not drawn: the normal level
    assertEquals(cai.roamPick(Nil, Nil, 0.10, 0.0, r), None)
    assertEquals(cai.roamPick(c, List(true, true), 0.10, 0.0, r), None)
    assertEquals(cai.roamPick(c, Nil, 0.0, 0.0, r.copy(share = 0)), None) // share 0 = never

  test("CM-P047: only a known rating (played or seeded), not lila's default"):
    assert(!cai.knownRating(0, 1500d, 500d))
    assert(cai.knownRating(3, 1500d, 500d)) // played
    assert(cai.knownRating(0, 900d, 500d)) // seeded
    assert(cai.knownRating(0, 1500d, 200d)) // seeded at 1500
