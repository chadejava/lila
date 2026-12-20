package lila.core

import lila.core.chessmenAi.Persona

/* chessmen: CM-P022. The opening-book persona of an AI game: drawn A-F once for a game in standard play, kept by a
 * rematch, none for queen odds or a game from a position. tbase decides per AI level which book it plays. */
final class ChessmenPersonaBookTest extends munit.FunSuite:

  test("the draw covers A-F evenly and stays in range"):
    assertEquals((0 until 6).map(i => Persona.drawBook((i + 0.5) / 6)).toList, List("A", "B", "C", "D", "E", "F"))
    assertEquals(Persona.drawBook(0.0), "A")
    assertEquals(Persona.drawBook(0.999999), "F")
    assertEquals(Persona.drawBook(1.0), "F") // never out of range
    assertEquals(Persona.drawBook(-0.1), "A")

  test("a new standard game draws a persona; queen odds and positions get none"):
    assertEquals(Persona.bookFor(standard = true, previous = None, roll = 0.4), Some("C"))
    assertEquals(Persona.bookFor(standard = false, previous = None, roll = 0.4), None)

  test("a rematch keeps the previous persona, whatever the roll"):
    for roll <- List(0.0, 0.3, 0.99) do assertEquals(Persona.bookFor(standard = true, previous = Some("E"), roll), Some("E"))
    // a previous game without one (before CM-P022) draws one now
    assertEquals(Persona.bookFor(standard = true, previous = None, roll = 0.9), Some("F"))
    // a rematch that is not standard play (queen odds) has none, even if the previous had one
    assertEquals(Persona.bookFor(standard = false, previous = Some("E"), roll = 0.2), None)

  test("the persona is part of the record and does not change the difficulty"):
    val p = Persona(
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
      speed = "blitz"
    )
    assertEquals(p.book, None)
    assertEquals(p.copy(book = Some("B")).difficulty, p.difficulty)
