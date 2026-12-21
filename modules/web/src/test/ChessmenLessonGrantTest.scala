package lila.web

// chessmen: CM-P037 A3, the in-memory grant of a students-only lesson (one player, one lesson)
class ChessmenLessonGrantTest extends munit.FunSuite:

  test("a grant is for that player and that lesson only"):
    ChessmenLessonGrant.add("9990000102", "LsnA3test1", "t" * 43)
    assertEquals(ChessmenLessonGrant.ticket("9990000102", "LsnA3test1"), Some("t" * 43))
    assertEquals(ChessmenLessonGrant.ticket("9990000101", "LsnA3test1"), None)
    assertEquals(ChessmenLessonGrant.ticket("9990000102", "LsnA3test2"), None)

  test("a new ticket replaces the old one"):
    ChessmenLessonGrant.add("9990000102", "LsnA3test3", "a" * 43)
    ChessmenLessonGrant.add("9990000102", "LsnA3test3", "b" * 43)
    assertEquals(ChessmenLessonGrant.ticket("9990000102", "LsnA3test3"), Some("b" * 43))

  test("a lesson pass that is not signed is refused"):
    assert(ChessmenHandover.checkLesson("x.y").isLeft)
    assert(ChessmenHandover.checkLesson("").isLeft)
