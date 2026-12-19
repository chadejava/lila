package lila.round

import chess.rating.glicko.Glicko
import chess.variant.{ FromPosition, Standard, Variant }
import chess.{ ByColor, Clock, Color, Game as ChessGame, Outcome, Ply, Rated, Status }

import lila.core.chessmenAi as cai
import lila.core.game.{ Player, Source, newGame }
import lila.core.id.GamePlayerId

import ChessmenInternalRating.*

// chessmen: CM-P004, which casual games update the hidden rating, and how (lila's Glicko-2)
class ChessmenInternalRatingTest extends munit.FunSuite:

  val member = Who(UserId("bobby"), bot = false, lame = false)
  val other = Who(UserId("luis"), bot = false, lame = false)
  val aiLevel = cai.level(2, 2) // casual, normal thinking

  def game(
      plies: Int = 20,
      status: Status = Status.Resign,
      rated: Rated = Rated.No,
      aiBlack: Boolean = true,
      level: Int = aiLevel,
      variant: Variant = Standard,
      winner: Option[Color] = Color.White.some
  ) =
    val chessGame = ChessGame(
      position = variant.initialPosition,
      sans = Vector.empty,
      clock = Clock(Clock.LimitSeconds(300), Clock.IncrementSeconds(3)).some,
      ply = Ply(plies),
      startedAtPly = Ply(0)
    )
    val g = newGame(
      chessGame,
      ByColor(c =>
        Player(GamePlayerId(if c.white then "wwww" else "bbbb"), c, aiLevel = (aiBlack && c.black).option(level))
      ),
      rated = rated,
      source = Source.Pool,
      pgnImport = none
    ).sloppy
    g.copy(status = status, players = g.players.map(p => p.copy(isWinner = winner.map(_ == p.color))))

  def persona(origin: String = "new-game", strategy: String = cai.Persona.baselineStrategy, event: Option[String] = None) =
    cai.Persona(
      gameId = "g",
      level = aiLevel,
      aiColor = "black",
      playing = cai.Persona.baselinePlaying,
      strategy = strategy,
      algorithm = cai.Persona.baselineAlgorithm,
      configVersion = None,
      origin = origin,
      from = None,
      firstAiPly = 1,
      opponentBand = 3.some,
      startFen = None,
      timeControl = "5+3".some,
      speed = "blitz",
      event = event
    )

  val vsAi = ByColor(member.some, none[Who])
  def decideAi(g: lila.core.game.Game, p: Option[cai.Persona] = None, technical: Boolean = false) =
    decide(g, vsAi, p, technical, minPlies = 4)

  test("AI game: member and AI profile (event prefix included) are rated"):
    assertEquals(
      decideAi(game(), persona(event = "member-".some).some),
      Right(ByColor(Side.Member(member.id), Side.Ai("member-casual", counts = true)))
    )
    // no persona record: the profile from aiLevel
    assertEquals(decideAi(game()).map(_.black), Right(Side.Ai("casual", counts = true)))

  test("CM-P006: under 10 half-moves the member counts, the AI does not"):
    assertEquals(decide(game(plies = 9), vsAi, None, false, 4, 10).map(_.black), Right(Side.Ai("casual", false)))
    assertEquals(decide(game(plies = 10), vsAi, None, false, 4, 10).map(_.black), Right(Side.Ai("casual", true)))
    assertEquals(decide(game(plies = 9), vsAi, None, false, 4, 10).map(_.white), Right(Side.Member(member.id)))
    assertEquals(Settings().aiMinPlies, 10)

  test("relief game: the member counts, the AI does not"):
    assertEquals(decideAi(game(), persona(origin = "relief").some).map(_.black), Right(Side.Ai("casual", false)))

  test("friend game between two members (casual) is rated"):
    assertEquals(
      decide(game(aiBlack = false), ByColor(member.some, other.some), None, false, 4),
      Right(ByColor(Side.Member(member.id), Side.Member(other.id)))
    )

  test("not counted: rated, short, aborted, odd endings, variants, guests, technical, Queen Odds"):
    assertEquals(decideAi(game(rated = Rated.Yes)), Left("rated"))
    assertEquals(decideAi(game(plies = 3)), Left("short"))
    assert(decideAi(game(plies = 4)).isRight)
    assertEquals(decideAi(game(status = Status.Aborted)), Left("not-finished"))
    assertEquals(decideAi(game(status = Status.Cheat)), Left("status-cheat"))
    assertEquals(decideAi(game(variant = FromPosition)), Left("from-position"))
    assertEquals(decideAi(game(), technical = true), Left("technical"))
    assertEquals(decideAi(game(), persona(strategy = cai.queenOdds.strategy).some), Left("strategy"))
    assertEquals(decide(game(), ByColor(none, none), None, false, 4), Left("guest"))
    assertEquals(decide(game(aiBlack = false), ByColor(member.some, none), None, false, 4), Left("guest"))
    assertEquals(decide(game(aiBlack = false), ByColor(member.some, other.copy(bot = true).some), None, false, 4), Left("bot"))
    assertEquals(decide(game(aiBlack = false), ByColor(member.some, other.copy(lame = true).some), None, false, 4), Left("marked"))
    assertEquals(decideAi(game(level = 5)), Left("not-ci")) // lila's own AI level

  test("Glicko-2: a 1600 member beating a 1450 seed goes up, the AI goes down by about as much"):
    val before = ByColor(
      chess.rating.glicko.Player(Glicko(1600, 120, 0.06), 30, None),
      seedPlayer(1450)
    )
    val after = compute(PerfKey.blitz, before, Outcome(Color.White.some), Standard).get
    assert(after.white.rating > 1600, after.white)
    assert(after.black.rating < 1450, after.black)
    // the new AI (RD 350) moves much more than the established member (RD 120)
    assert(1450 - after.black.rating > after.white.rating - 1600)
    assert(after.black.deviation < 350)

  test("Glicko-2: a draw against a much stronger AI raises the member"):
    val before = ByColor(seedPlayer(1450), seedPlayer(2500))
    val after = compute(PerfKey.rapid, before, Outcome(None), Standard).get
    assert(after.white.rating > 1450 && after.black.rating < 2500)

  test("AI rating limits: never below 400, never more than 700 in one game"):
    assertEquals(aiNext(Glicko(400, 350, 0.09), Glicko(300, 340, 0.09)).rating, 400d)
    assertEquals(aiNext(Glicko(1450, 350, 0.09), Glicko(2500, 340, 0.09)).rating, 2150d)

  test("seeds: approved values, event profiles fall back to the plain profile"):
    val s = Settings()
    assertEquals(s.seedOf("member-beginner"), 400)
    assertEquals(s.seedOf("member-expert"), 1450)
    assertEquals(s.seedOf("expert"), 2500)
    assertEquals(s.seedOf("pulung-advanced"), 2200)
    assertEquals(s.seedOf("unknown"), 1500)
    assertEquals(Settings().enabled, false)
