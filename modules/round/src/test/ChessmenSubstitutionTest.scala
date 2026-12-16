package lila.round

import chess.variant.Standard
import chess.{ ByColor, Clock, Color, Game as ChessGame, Ply, Rated, Status }

import lila.core.chessmenAi as cai
import lila.core.game.{ IdGenerator, OnStart, Player, Source, newGame }
import lila.core.id.GamePlayerId

// chessmen: the rules that decide whether an AI Player may take over an abandoned game (TASK #020).
// "Substitution disabled" and "no engine capacity" are tested here and not on dev: switching them on the dev
// server would affect every dev user. The real games are in chessmen/tests/substitution_test.py.
class ChessmenSubstitutionTest extends munit.FunSuite:

  given Executor = scala.concurrent.ExecutionContext.global
  given IdGenerator = null // not used by the rules
  val sub = ChessmenSubstitution(null, OnStart(_ => funit))

  val on = cai.Substitution(enabled = true)
  var capacity = true

  override def beforeEach(context: BeforeEach): Unit =
    cai.setSubstitution(on)
    cai.setSettings(cai.Settings(enabled = true))
    cai.setCapacity(() => capacity)
    capacity = true

  override def afterAll(): Unit =
    cai.setSubstitution(cai.Substitution())
    cai.setSettings(cai.Settings())
    cai.setCapacity(() => false)

  // a Quick Pairing game after `plies` half-moves, both players chose person or AI unless told otherwise
  def game(
      plies: Int = 10,
      source: Source = Source.Lobby,
      status: Status = Status.Started,
      aiBlack: Boolean = false,
      mixed: (Boolean, Boolean) = (true, true)
  ) =
    val chessGame = ChessGame(
      position = Standard.initialPosition,
      sans = Vector.empty,
      clock = Clock(Clock.LimitSeconds(300), Clock.IncrementSeconds(3)).some,
      ply = Ply(plies),
      startedAtPly = Ply(0)
    )
    val g = newGame(
      chessGame,
      ByColor(c => Player(GamePlayerId(if c.white then "wwww" else "bbbb"), c, aiLevel = (aiBlack && c.black).option(1))),
      rated = Rated.No,
      source = source,
      pgnImport = none
    ).sloppy.copy(status = status)
    cai.setMixed(g.id.value, mixed._1, mixed._2)
    g

  def reason(g: lila.core.game.Game, gone: Color = Color.White) = sub.rejection(g, gone)

  test("eligible: Quick Pairing, 5 moves each, both mixed, AI available"):
    assertEquals(reason(game()), None)
    assertEquals(reason(game(source = Source.Pool), Color.Black), None)

  test("substitution disabled"):
    cai.setSubstitution(on.copy(enabled = false))
    assertEquals(reason(game()), Some("disabled"))

  test("no engine capacity"):
    capacity = false
    assertEquals(reason(game()), Some("no-ai-capacity"))

  test("AI Player switched off (chessmen.ai-fallback disabled)"):
    cai.setSettings(cai.Settings(enabled = false))
    assertEquals(reason(game()), Some("no-ai-capacity"))

  test("fewer than 5 moves each"):
    assertEquals(reason(game(plies = 9)), Some("plies-9-below-10"))

  test("friend challenge"):
    assertEquals(reason(game(source = Source.Friend)), Some("source-friend"))

  test("opponent already an AI Player"):
    assertEquals(reason(game(aiBlack = true)), Some("ai-game"))

  test("game already ended"):
    assertEquals(reason(game(status = Status.Resign)), Some("not-playable"))

  test("remaining player chose People only"):
    // White leaves: Black remains and chose People only
    assertEquals(reason(game(mixed = (true, false))), Some("remaining-player-people-only"))
    // the departed player's choice does not matter
    assertEquals(reason(game(mixed = (false, true))), None)

  test("game not paired by Quick Pairing in this lila process (after a restart)"):
    assertEquals(reason(game(mixed = (false, false))), Some("not-in-mixed-registry"))
