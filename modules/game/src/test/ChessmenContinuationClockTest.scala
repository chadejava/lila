package lila.game

import chess.{ Black, Centis, Clock, Color, Timestamp, White }

// chessmen: the AI continuation of an abandoned game (TASK #020) keeps both clocks exactly as they are at the
// takeover. Before the fix the old running timer was stored relative to the new game's createdAt
// (QA 2026-12-16, game 1VTNgals: White 4:15 became 5:01).
class ChessmenContinuationClockTest extends munit.FunSuite:

  given Conversion[Int, Clock.LimitSeconds] = Clock.LimitSeconds(_)
  given Conversion[Int, Clock.IncrementSeconds] = Clock.IncrementSeconds(_)

  // a 5+3 clock whose `running` side has been thinking for 40 seconds
  def running(side: Color): Clock =
    val c = Clock(300, 3)
    c.copy(color = side, timer = Some(Timestamp(nowMillis - 40_000)))

  // what ChessmenSubstitution does, then a round trip through the stored format of the new game
  def continuation(c: Clock): Clock =
    val created = nowInstant.minusSeconds(1)
    val next = c.stop.start
    BinaryFormat.clock(created).read(BinaryFormat.clock(created).write(next), false, false)(next.color)

  def close(a: Centis, b: Centis) = (a.centis - b.centis).abs <= 30 // 0.3 s for test timing

  for side <- List(White, Black) do
    test(s"${side.name} clock running (the ${if side.white then "departed" else "remaining"} player)"):
      val before = running(side)
      val atTakeover = before.remainingTime(side)
      val after = continuation(before)
      assert(close(after.remainingTime(side), atTakeover), s"${after.remainingTime(side)} vs $atTakeover")
      assert(close(atTakeover, Centis.ofSeconds(260)), s"$atTakeover") // 300 - 40, no increment added
      assertEquals(after.remainingTime(!side), Centis.ofSeconds(300)) // the other clock is untouched
      assert(after.isRunning, "the clock keeps running in the continuation")
      assertEquals(after.color, side)
