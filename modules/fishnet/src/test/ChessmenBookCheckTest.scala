package lila.fishnet

import play.api.libs.json.Json

/* chessmen: CM-P022b. tbase names a book move it wants searched alone (diagnostics.book.check); lila accepts one UCI
 * move only, since it goes into the engine's searchmoves command. */
final class ChessmenBookCheckTest extends munit.FunSuite:

  private def diag(check: Option[String]) =
    Json.obj("book" -> (Json.obj("status" -> "check") ++ check.fold(Json.obj())(c => Json.obj("check" -> c))))

  test("a UCI move is taken"):
    assertEquals(ChessmenAiPlayer.bookCheckMove(diag(Some("f2f4"))), Some("f2f4"))
    assertEquals(ChessmenAiPlayer.bookCheckMove(diag(Some("e7e8q"))), Some("e7e8q"))

  test("no check, no book block: nothing to search"):
    assertEquals(ChessmenAiPlayer.bookCheckMove(diag(None)), None)
    assertEquals(ChessmenAiPlayer.bookCheckMove(Json.obj()), None)

  test("anything else is refused (never reaches the engine)"):
    List("f4", "f2f4 searchmoves", "f2f4\nquit", "i2i4", "").foreach: bad =>
      assertEquals(ChessmenAiPlayer.bookCheckMove(diag(Some(bad))), None, bad)

  // CM-P022c (prod uOQhM0VX ply 9): dxc3 was checked at 163 cp behind, Nf6 came from the book, the record said "played"
  test("the checked move rejected, another book move played: rejected, with bookPlayed"):
    assertEquals(
      ChessmenAiPlayer.bookCheckResult("d4c3", true, "g8f6"),
      Json.obj("result" -> "rejected", "bookPlayed" -> "g8f6")
    )

  test("the checked move played: played; no book answer: rejected"):
    assertEquals(ChessmenAiPlayer.bookCheckResult("f2f4", true, "f2f4"), Json.obj("result" -> "played"))
    assertEquals(ChessmenAiPlayer.bookCheckResult("f2f4", false, "e2e4"), Json.obj("result" -> "rejected"))
