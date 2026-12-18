package lila.core

import lila.core.chessmenAi as cai

/* chessmen: TASK #022 phase 1 A. Which AI Player strength a member's hidden rating gets in Quick Pairing: the
 * default bands (900/1300/1700/2100, used when chessmen.ai-fallback.bands is not set) and the experimental bands
 * [1700, 2100, 2400, 2700] (lila-fork/docs/reports/TASK_022_PHASE1_DIFFICULTY_BALANCING_INVESTIGATION.md). */
final class ChessmenAiBandsTest extends munit.FunSuite:

  private def profile(s: cai.Settings, rating: Int) = cai.profiles(s.profileForRating(rating) - 1)

  test("default bands are unchanged"):
    val s = cai.Settings()
    assertEquals(s.bands, Vector(900, 1300, 1700, 2100))
    assertEquals(
      List(400, 899, 900, 1299, 1300, 1699, 1700, 2099, 2100, 2800).map(profile(s, _)),
      List("beginner", "beginner", "casual", "casual", "intermediate", "intermediate", "advanced", "advanced",
        "expert", "expert")
    )

  test("experimental bands: boundaries"):
    val s = cai.Settings(bands = Vector(1700, 2100, 2400, 2700))
    assertEquals(
      List(400, 1300, 1699, 1700, 2099, 2100, 2399, 2400, 2699, 2700, 3000).map(profile(s, _)),
      List("beginner", "beginner", "beginner", "casual", "casual", "intermediate", "intermediate", "advanced",
        "advanced", "expert", "expert")
    )

  test("experimental bands: production examples move down"):
    val old = cai.Settings()
    val now = cai.Settings(bands = Vector(1700, 2100, 2400, 2700))
    // hidden ratings seen in PULUNG games on 2026-12-18
    assertEquals(profile(old, 1373) -> profile(now, 1373), "intermediate" -> "beginner")
    assertEquals(profile(old, 1858) -> profile(now, 1858), "advanced" -> "casual")
    assertEquals(profile(old, 2104) -> profile(now, 2104), "expert" -> "intermediate")

  test("the level encodes the chosen profile"):
    val now = cai.Settings(bands = Vector(1700, 2100, 2400, 2700))
    val level = cai.level(now.profileForRating(1858), personality = 2)
    assert(cai.is(level))
    assertEquals(cai.profileOf(level), "casual")
