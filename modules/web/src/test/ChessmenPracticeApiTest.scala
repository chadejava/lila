package lila.web

import play.api.libs.json.*

/* chessmen: TASK #024 phase 2. The browser's /ai page never decides the AI's persona, strategy, algorithm, settings
 * version or game context: a "ci" block from a browser is removed before the request reaches Chess Intelligence. */
final class ChessmenPracticeApiTest extends munit.FunSuite:

  private val browser = Json.obj(
    "sessionId" -> "s",
    "sessionToken" -> "t",
    "requestId" -> "r-1",
    "fen" -> "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1",
    "ply" -> 1,
    "difficulty" -> "advanced",
    "candidates" -> Json.arr(Json.obj("move" -> "e7e5", "score" -> Json.obj("type" -> "cp", "value" -> 20))),
    "timing" -> Json.obj("timeControl" -> "blitz", "personality" -> "normal"),
    "diagnostics" -> true,
    "mode" -> "lesson",
    "ci" -> Json.obj(
      "contract" -> 1,
      "channel" -> "dev",
      "persona" -> Json.obj("playing" -> "attacker@1", "configVersion" -> "cfg-000000000000"),
      "state" -> Json.obj("opponentBand" -> 5)
    )
  )

  test("a ci block from the browser is removed; the player's choices stay"):
    val out = ChessmenPracticeApi.browserAiBody(browser)
    assert((out \ "ci").isEmpty)
    assertEquals((out \ "difficulty").as[String], "advanced")
    assertEquals((out \ "timing").as[JsObject], (browser \ "timing").as[JsObject])
    assertEquals((out \ "candidates").as[JsArray], (browser \ "candidates").as[JsArray])

  test("never diagnostics, always practice, whatever the browser asks"):
    val out = ChessmenPracticeApi.browserAiBody(browser)
    assertEquals((out \ "diagnostics").as[Boolean], false)
    assertEquals((out \ "mode").as[String], "practice")

  test("a request without a ci block is unchanged apart from diagnostics and mode"):
    val plain = browser - "ci"
    assertEquals(ChessmenPracticeApi.browserAiBody(plain), plain ++ Json.obj("diagnostics" -> false, "mode" -> "practice"))
