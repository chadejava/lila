package lila.fishnet

import chess.format.UciDump
import chess.format.pgn.SanStr
import chess.variant.Standard

/* chessmen: TASK #011. lila's move memo writes castling as king takes rook; the local Stockfish (standard
 * mode) refuses that, so the AI player rewrites castles before the search. */
final class ChessmenCastlingTest extends munit.FunSuite:

  // short castling, long castling, en passant, a rook move after castling
  private val sans = SanStr.from(
    "e4 d5 exd5 e5 dxe6 Bxe6 Nf3 Qd6 Bc4 Nc6 O-O O-O-O Re1".split(' ').toList
  )
  private val memo = UciDump(sans, None, Standard).toOption.get

  test("lila's memo form of castling (the input Stockfish refused)"):
    assertEquals(memo(10), "e1h1")
    assertEquals(memo(11), "e8a8")

  test("castles become the standard form, other moves stay as they are"):
    val std = ChessmenAiPlayer.standardCastling(memo, sans)
    assertEquals(
      std.toList,
      List("e2e4", "d7d5", "e4d5", "e7e5", "d5e6", "c8e6", "g1f3", "d8d6", "f1c4", "b8c6", "e1g1", "e8c8", "f1e1")
    )

  test("a game without castling is unchanged"):
    val s = sans.take(10)
    assertEquals(ChessmenAiPlayer.standardCastling(memo.take(10), s), memo.take(10))
