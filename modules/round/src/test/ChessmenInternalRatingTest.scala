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

  test("CM-P023: an excluded member's game against master: the member counts, master's own rating does not"):
    val master = persona().copy(master = true)
    val ex = Set(member.id.value)
    assertEquals(decide(game(), vsAi, master.some, false, 4, 0, ex).map(_.black), Right(Side.Ai("member-master", false)))
    assertEquals(decide(game(), vsAi, master.some, false, 4, 0, ex).map(_.white), Right(Side.Member(member.id)))
    assertEquals(decide(game(), vsAi, master.some, false, 4, 0, Set.empty).map(_.black), Right(Side.Ai("member-master", true)))
    // other levels are never affected by the list
    assertEquals(decide(game(), vsAi, persona().some, false, 4, 0, ex).map(_.black), Right(Side.Ai("casual", true)))

  test("CM-P049 correction: an unrated game (thematic, or rated = false) counts for neither side"):
    val theme = persona(origin = "assignment").copy(theme = "caro-kann-w".some, easier = 1, counted = false)
    assertEquals(decideAi(game(), theme.some), Left("unrated"))
    assertEquals(decideAi(game(), persona(origin = "assignment").copy(counted = false).some), Left("unrated"))
    // a usual assignment game still counts
    assertEquals(
      decideAi(game(), persona(origin = "assignment").some),
      Right(ByColor(Side.Member(member.id), Side.Ai("casual", counts = true)))
    )

  test("relief game: the member and the AI count (M-220)"):
    assertEquals(decideAi(game(), persona(origin = "relief").some).map(_.black), Right(Side.Ai("casual", true)))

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
    // chessmen: M-220 seeds (CL Lab M-217 A4), per speed where a level has one
    assertEquals(s.seedOf("member-beginner"), 450)
    assertEquals(s.seedOf("member-expert"), 1950)
    assertEquals(s.seedOf("member-easy", "bullet"), 850) // M-230 (CL Lab M-228)
    assertEquals(s.seedOf("member-easy", "rapid"), 800)
    assertEquals(s.seedOf("member-improver-1100", "bullet"), 1215)
    assertEquals(s.seedOf("expert"), 2500)
    assertEquals(s.seedOf("pulung-advanced"), 2200)
    assertEquals(s.seedOf("unknown"), 1500)
    assertEquals(Settings().enabled, false)

  // ---- CM-P006: strength ladder
  val ladderOn = cai.Ladder(enabled = true, offset = 150)
  def pick(r: Int) = cai.ladderPick(r, ladderOn).map(_._1)

  test("ladder: the level closest to rating - 150, a tie goes to the lower level"):
    cai.Ladder.defaultTargets.indices.foreach(i => cai.setLadderMeasured(cai.Ladder.key(i + 1), 0, 350)) // unsettled
    assertEquals(pick(1650), Some(5)) // goal 1500
    assertEquals(pick(1719), Some(5)) // goal 1569
    assertEquals(pick(1500), Some(4)) // goal 1350: L4 and L5 both 150 away
    assertEquals(pick(300), Some(1))
    assertEquals(pick(2600), Some(7))
    assertEquals(cai.ladderPick(1650, ladderOn).map(_._2), Some(cai.LadderBasis(1650, 1500, 1500, "target")))
    assertEquals(cai.ladderPick(1650, cai.Ladder()), None) // off

  test("ladder: a settled level (deviation < 100) is chosen by its measured rating"):
    cai.setLadderMeasured("member-L5", 1720, 80)
    assertEquals(pick(1450), Some(4)) // goal 1300: L4 1200 (100) beats L5 measured 1720 (420)
    assertEquals(cai.ladderPick(1870, ladderOn).map(_._2), Some(cai.LadderBasis(1870, 1720, 1720, "measured")))
    cai.setLadderMeasured("member-L5", 1720, 120) // not settled: the target again
    assertEquals(cai.ladderPick(1650, ladderOn).map(_._2.source), Some("target"))
    cai.setLadderMeasured("member-L5", 0, 350)

  test("ladder: persona key, shared rating across speeds, seeds = targets"):
    assertEquals(persona().copy(ladder = 4.some, event = "member-".some).difficulty, "member-L4")
    assertEquals(aiId("member-L4", PerfKey.blitz), "member-L4:all")
    assertEquals(aiId("member-L4", PerfKey.bullet), "member-L4:all")
    assertEquals(aiId("member-casual", PerfKey.blitz), "member-casual:blitz")
    assertEquals(Settings().seedOf("member-L1"), 300)
    assertEquals(Settings().seedOf("member-L7"), 2100)
    assertEquals(
      decideAi(game(), persona().copy(ladder = 3.some).some).map(_.black),
      Right(Side.Ai("member-L3", counts = true))
    )

  // CM-P011: "no 3-loss streak" relief
  val reliefOn = cai.Relief(enabled = true)
  // results oldest first, as in the design's table (W = 1, D = 0, L = -1)
  def streak(oldestFirst: Int*) = cai.reliefLosses(oldestFirst.toList.reverse, reliefOn)

  test("relief: 2 losses in a row trigger it, a draw before them resets, a win ends it"):
    assertEquals(streak(1, -1, -1), Some(2)) // W L L
    assertEquals(streak(-1, 0, -1), None) // L D L
    assertEquals(streak(-1, -1, 0), Some(2)) // L L D: relief lasts until a win
    assertEquals(streak(-1, -1, -1), Some(3)) // L L L(relief)
    assertEquals(streak(-1, -1, 1), None) // L L W
    assertEquals(streak(-1), None)
    assertEquals(streak(), None)
    assertEquals(streak(-1, -1, 0, -1), Some(3)) // L L D L: still relief, 3 losses since the last win
    assertEquals(cai.reliefLosses(List(-1, -1), cai.Relief()), None) // switch off
    assertEquals(cai.reliefLosses(List(-1, -1, -1), cai.Relief(enabled = true, losses = 3)), Some(3))

  test("relief: which games count (finished, started, at least 4 plies)"):
    val bobby = UserId("bobby")
    def mine(g: lila.core.game.Game) =
      g.copy(players = g.players.map(p => if p.color.white then p.copy(userId = bobby.some) else p))
    assertEquals(cai.reliefOutcome(mine(game(winner = Color.White.some)), bobby, reliefOn), Some(1))
    assertEquals(cai.reliefOutcome(mine(game(winner = Color.Black.some)), bobby, reliefOn), Some(-1))
    assertEquals(cai.reliefOutcome(mine(game(status = Status.Draw, winner = none)), bobby, reliefOn), Some(0))
    assertEquals(cai.reliefOutcome(mine(game(plies = 3, winner = Color.Black.some)), bobby, reliefOn), None)
    assertEquals(cai.reliefOutcome(mine(game(status = Status.Aborted, winner = none)), bobby, reliefOn), None)
    assertEquals(cai.reliefOutcome(mine(game(status = Status.NoStart, winner = Color.Black.some)), bobby, reliefOn), None)
    assertEquals(cai.reliefOutcome(mine(game(status = Status.Started, winner = none)), bobby, reliefOn), None)
    assertEquals(cai.reliefOutcome(game(), UserId("luis"), reliefOn), None) // not their game

  test("CM-P039: a strong player's relief keeps the level and gets chances; a planted chance: the AI does not count"):
    val on = cai.Chance(enabled = true)
    val strong = cai.withRelief(persona(event = "member-".some), 2.some, none, reliefOn, 2100.some, on)
    assertEquals(strong.relief, Some(cai.ReliefInfo(2, "member-casual", "member-casual", chance = true)))
    assertEquals(strong.difficulty, "member-casual")
    val below = cai.withRelief(persona(event = "member-".some), 2.some, none, reliefOn, 1999.some, on)
    assertEquals(below.relief, Some(cai.ReliefInfo(2, "member-casual", "member-easy")))
    val switchOff = cai.withRelief(persona(event = "member-".some), 2.some, none, reliefOn, 2100.some, cai.Chance())
    assertEquals(switchOff.relief.map(_.chance), Some(false))
    val withChance = persona().copy(chances = 1)
    assertEquals(decide(game(), vsAi, withChance.some, false, 4, 0).map(_.black), Right(Side.Ai("casual", false)))
    assertEquals(decide(game(), vsAi, withChance.some, false, 4, 0).map(_.white), Right(Side.Member(member.id)))

  test("CM-P051: chances for testers only: other members and guests get none, and a normal relief"):
    val testers = cai.Chance(enabled = true, testers = Set("9990000101"))
    assert(testers.allows("9990000101".some) && !testers.allows("9990000103".some) && !testers.allows(none))
    assert(cai.Chance(enabled = true).allows(none), "no testers list: everyone, as before")
    assert(!cai.Chance(testers = Set("9990000101")).allows("9990000101".some), "switch off: nobody")
    val tester = cai.withRelief(persona(event = "member-".some), 2.some, none, reliefOn, 2100.some, testers, "9990000101".some)
    assertEquals(tester.relief.map(_.chance), Some(true))
    val other = cai.withRelief(persona(event = "member-".some), 2.some, none, reliefOn, 2100.some, testers, "9990000103".some)
    assertEquals(other.relief, Some(cai.ReliefInfo(2, "member-casual", "member-easy")))

  test("relief: 1 ladder step down (at least L1), member-beginner without the ladder"):
    val onL5 = cai.withRelief(persona().copy(ladder = 5.some), 2.some, 5.some, reliefOn)
    assertEquals(onL5.relief, Some(cai.ReliefInfo(2, "member-L5", "member-L4")))
    assertEquals(onL5.difficulty, "member-L4")
    assertEquals(cai.withRelief(persona().copy(ladder = 1.some), 2.some, 1.some, reliefOn).difficulty, "member-L1")
    // CM-P011b: without the ladder, one band lower (casual -> member-easy)
    val noLadder = cai.withRelief(persona(event = "member-".some), 3.some, none, reliefOn)
    assertEquals(noLadder.relief, Some(cai.ReliefInfo(3, "member-casual", "member-easy")))
    val subst = cai.withRelief(persona(origin = "substitution"), 2.some, none, reliefOn)
    assertEquals(subst.relief, Some(cai.ReliefInfo(2, "casual", "member-easy")))
    assertEquals(cai.reliefBand(cai.level(5, 0)), "member-advanced")
    assertEquals(cai.reliefBand(cai.level(4, 3)), "member-intermediate")
    assertEquals(cai.reliefBand(cai.level(3, 1)), "member-casual")
    assertEquals(cai.reliefBand(cai.level(2, 2)), "member-easy")
    assertEquals(cai.reliefBand(cai.level(1, 4)), "member-beginner")
    // no relief: no streak, switch off, guests, queen odds, from position, rematches (they copy the previous game)
    assertEquals(cai.withRelief(persona(), none, none, reliefOn).relief, None)
    assertEquals(cai.withRelief(persona(), 2.some, none, cai.Relief()).relief, None)
    assertEquals(cai.withRelief(persona().copy(opponentBand = none), 2.some, none, reliefOn).relief, None)
    assertEquals(cai.withRelief(persona(strategy = "queenOdds@1"), 2.some, none, reliefOn).relief, None)
    assertEquals(cai.withRelief(persona().copy(startFen = "8/8/8/8/8/8/8/K6k w - - 0 1".some), 2.some, none, reliefOn).relief, None)
    assertEquals(cai.withRelief(persona(origin = "rematch"), 2.some, none, reliefOn).relief, None)

  test("relief: the member and the AI are both rated (M-220)"):
    val p = persona().copy(relief = cai.ReliefInfo(2, "member-L5", "member-L4").some, ladder = 5.some)
    assertEquals(decideAi(game(), p.some).map(_.black), Right(Side.Ai("member-L4", counts = true)))
    assertEquals(decideAi(game(), p.some).map(_.white), Right(Side.Member(UserId("bobby"))))

  test("M-191: a member lost on time while 3 pawns ahead: not counted (time-win)"):
    val lostOnTime = game(status = Status.Outoftime, winner = Color.Black.some) // the member is white, the AI black
    def d(g: lila.core.game.Game, eval: Option[Int], cp: Int = 300) =
      decide(g, vsAi, None, false, 4, aiEval = eval, timeWinCp = cp)
    assertEquals(d(lostOnTime, Some(-350)), Left(TimeWin))
    assertEquals(d(lostOnTime, Some(-300)), Left(TimeWin))
    assert(d(lostOnTime, Some(-250)).isRight) // not far enough ahead
    assert(d(lostOnTime, none).isRight) // no evaluation known
    assert(d(lostOnTime, Some(-900), cp = 0).isRight) // the rule switched off
    assert(d(game(status = Status.Resign, winner = Color.Black.some), Some(-900)).isRight) // only on time
    assert(d(game(status = Status.Outoftime, winner = Color.White.some), 900.some).isRight) // the AI lost on time
