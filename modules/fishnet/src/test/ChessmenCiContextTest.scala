package lila.fishnet

import play.api.libs.json.*
import reactivemongo.api.bson.*
import scala.concurrent.{ Await, Future }

import lila.core.chessmenAi as cai
import lila.core.chessmenAi.{ Capabilities, Persona, PersonaSettings }
import ChessmenCiContext.*

/* chessmen: TASK #024 phase 2. The per-game persona and game context: creation (new, rematch, substitution, idempotent),
 * the ci block lila sends, when it is not sent (fallbacks), recovery after a restart from the decision log, and
 * what the browser may not send. The real games are in chessmen/tests/ci_persona_test.py. */
final class ChessmenCiContextTest extends munit.FunSuite:

  given Executor = scala.concurrent.ExecutionContext.global

  private def await[A](f: Future[A]): A = Await.result(f, scala.concurrent.duration.Duration(5, "s"))

  /* an in-memory store with the same rule as ChessmenCiPersona: the first record of a game is kept */
  private final class MemStore extends cai.PersonaStore:
    val m = scala.collection.concurrent.TrieMap.empty[String, Persona]
    var creates = 0
    def create(p: Persona) =
      creates += 1
      Future.successful(m.putIfAbsent(p.gameId, p).getOrElse(p))
    def get(id: String) = Future.successful(m.get(id))
    def addChance(id: String) = Future.successful(m.updateWith(id)(_.map(p => p.copy(chances = p.chances + 1)))).map(_ => ())(using scala.concurrent.ExecutionContext.parasitic)
    def markTimeWin(id: String) = Future.successful(m.updateWith(id)(_.map(p => p.copy(timeWin = true)))).map(_ => ())(using scala.concurrent.ExecutionContext.parasitic)

  private val caps = Capabilities(
    configVersion = "cfg-649150d8c1a2",
    enabled = true,
    contracts = Set(1),
    ids = Set("standard@1", "balanced@1", "weighted@1"),
    active = None,
    channel = Some("dev"),
    accepts = Set("persona.configVersion"),
    maxEvalHistory = 80,
    maxOpeningPlies = 80
  )
  private val phase1Caps = caps.copy(channel = None, accepts = Set.empty)
  private val on = PersonaSettings(enabled = true)
  private val clock = chess.Clock(chess.Clock.LimitSeconds(300), chess.Clock.IncrementSeconds(3)).config

  private def persona(id: String = "GAME0001", band: Option[Int] = Some(3)) = Persona(
    gameId = id,
    level = 125,
    aiColor = "black",
    playing = "balanced@1",
    strategy = "standard@1",
    algorithm = "weighted@1",
    configVersion = Some("cfg-649150d8c1a2"),
    origin = "new-game",
    from = None,
    firstAiPly = 1,
    opponentBand = band,
    startFen = None,
    timeControl = Some("5+3"),
    speed = "blitz"
  )
  private def game(p: Persona = persona()) = ChessmenCiContext.Game(p, personaRecorded = true, Recovery.Fresh, Nil)

  private var store = MemStore()
  override def beforeEach(context: BeforeEach): Unit =
    store = MemStore()
    cai.setPersonaStore(store)
    cai.setPersonaSettings(on)
    cai.setCapabilities(caps)
  override def afterAll(): Unit =
    cai.setPersonaSettings(PersonaSettings())
    cai.setEvent(None)

  // ---------------------------------------------------------------- creation
  test("new game: baseline persona, settings version pinned, first AI ply by colour, band 1-5 only"):
    await(cai.newPersona("NEWGAME1", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock)))
    await(cai.newPersona("NEWGAME2", 112, aiWhite = true, "new-game", None, 0, Some(9), Some(clock)))
    val a = store.m("NEWGAME1")
    val b = store.m("NEWGAME2")
    assertEquals((a.playing, a.strategy, a.algorithm), ("balanced@1", "standard@1", "weighted@1"))
    assertEquals(a.configVersion, Some("cfg-649150d8c1a2"))
    assertEquals((a.firstAiPly, b.firstAiPly), (1, 0))
    assertEquals((a.profile, a.thinking), ("expert", "normal"))
    assertEquals(a.opponentBand, Some(3))
    assertEquals(b.opponentBand, None) // out of range: unknown, never stored as given
    assertEquals((a.speed, a.timeControl), ("blitz", Some("5+3")))

  test("creation is idempotent: a second create keeps the first record"):
    await(cai.newPersona("DUPGAME1", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock)))
    await(cai.newPersona("DUPGAME1", 141, aiWhite = true, "new-game", None, 0, Some(1), Some(clock)))
    assertEquals(store.m("DUPGAME1").level, 125)
    assertEquals(store.m.size, 1)

  test("persona off, or not a Chess Intelligence level: nothing is written"):
    cai.setPersonaSettings(PersonaSettings(enabled = false))
    await(cai.newPersona("OFFGAME1", 125, aiWhite = false, "new-game", None, 0, None, Some(clock)))
    cai.setPersonaSettings(on)
    await(cai.newPersona("FISHNET1", 8, aiWhite = false, "new-game", None, 0, None, Some(clock)))
    assertEquals(store.creates, 0)

  test("rematch keeps the AI (personality, strategy, algorithm, version, band), counts the chain, starts fresh"):
    store.m.put("FIRST001", persona("FIRST001").copy(playing = "balanced@1", configVersion = Some("cfg-111111111111")))
    await(cai.rematchPersona("FIRST001", "SECOND01", 125, aiWhite = true, 0, Some(clock)))
    await(cai.rematchPersona("SECOND01", "THIRD001", 125, aiWhite = false, 0, Some(clock)))
    val r1 = store.m("SECOND01")
    val r2 = store.m("THIRD001")
    assertEquals((r1.origin, r1.from, r1.rematchDepth), ("rematch", Some("FIRST001"), 1))
    assertEquals((r2.origin, r2.from, r2.rematchDepth), ("rematch", Some("SECOND01"), 2))
    assertEquals(r2.configVersion, Some("cfg-111111111111")) // pinned through the chain
    assertEquals((r1.firstAiPly, r2.firstAiPly), (0, 1)) // colours alternate: first AI ply follows
    assertEquals(r2.opponentBand, Some(3))
    // fresh game memory: a new game id has no context; a new Game starts empty
    val g = game(r2)
    assertEquals((g.previous, g.evals, g.ciRefused), (None, Vector.empty, None))

  test("rematch of a game without a record (before phase 2): the baseline, origin rematch"):
    await(cai.rematchPersona("OLDGAME1", "NEXTGAME", 131, aiWhite = true, 0, Some(clock)))
    val r = store.m("NEXTGAME")
    assertEquals((r.playing, r.strategy, r.algorithm, r.origin, r.rematchDepth), ("balanced@1", "standard@1", "weighted@1", "rematch", 1))
    assertEquals(r.configVersion, Some("cfg-649150d8c1a2")) // tbase's current one

  test("substitution: new persona, standard strategy, linked to the original game and first AI ply"):
    await(cai.newPersona("CONT0001", 123, aiWhite = true, "substitution", Some("ORIGINAL"), 10, Some(2), Some(clock)))
    await(cai.newPersona("CONT0002", 123, aiWhite = true, "substitution", Some("ORIGINAL"), 11, None, Some(clock)))
    val c = store.m("CONT0001")
    assertEquals((c.origin, c.from, c.strategy), ("substitution", Some("ORIGINAL"), "standard@1"))
    assertEquals((c.firstAiPly, store.m("CONT0002").firstAiPly), (10, 12))

  // chessmen: CM-P049 T1
  test("thematic game from Practice: one ladder level easier, master gives the top level, theme kept, no relief"):
    cai.setLadder(cai.Ladder(enabled = true))
    try
      // 1050 - 150 = 900: usually L3, here L2
      await(cai.newPersona("THEME001", 122, aiWhite = true, "assignment", None, 0, Some(2), Some(clock), opponentRating = Some(1050), assignment = Some("T" * 40), steer = List("e2e4", "c7c6"), theme = Some("Caro-Kann_Defense-b"), down = 1))
      val t = store.m("THEME001")
      assertEquals((t.ladder, t.easier, t.theme, t.relief, t.steer.size), (Some(2), 1, Some("Caro-Kann_Defense-b"), None, 2))
      assertEquals(t.difficulty, "member-L2")
      // the same game without down: the usual level
      await(cai.newPersona("THEME002", 122, aiWhite = true, "assignment", None, 0, Some(2), Some(clock), opponentRating = Some(1050), assignment = Some("T" * 40)))
      assertEquals((store.m("THEME002").ladder, store.m("THEME002").easier), (Some(3), 0))
      // L1 stays L1
      await(cai.newPersona("THEME003", 121, aiWhite = true, "assignment", None, 0, Some(1), Some(clock), opponentRating = Some(300), assignment = Some("T" * 40), down = 1))
      assertEquals(store.m("THEME003").ladder, Some(1))
      // a master member: the top ladder level instead of master
      await(cai.newPersona("THEME004", 124, aiWhite = true, "assignment", None, 0, Some(5), Some(clock), opponentRating = Some(2300), master = true, assignment = Some("T" * 40), down = 1))
      val m = store.m("THEME004")
      assertEquals((m.master, m.ladder, m.difficulty), (false, Some(7), "member-L7"))
      // a coach's fixed level is never changed; down only in assignment games
      await(cai.newPersona("THEME005", 122, aiWhite = true, "assignment", None, 0, Some(2), Some(clock), opponentRating = Some(1050), assignment = Some("T" * 40), pinned = true, down = 1))
      assertEquals((store.m("THEME005").ladder, store.m("THEME005").easier), (None, 0))
      await(cai.newPersona("THEME006", 122, aiWhite = true, "new-game", None, 0, Some(2), Some(clock), opponentRating = Some(1050), theme = Some("x"), down = 1))
      assertEquals((store.m("THEME006").ladder, store.m("THEME006").easier, store.m("THEME006").theme), (Some(3), 0, None))
      // CM-P049 correction: unrated is kept on the persona; a start position: no steer line
      assertEquals((store.m("THEME001").counted, store.m("THEME002").counted), (true, true))
      await(cai.newPersona("THEME007", 122, aiWhite = true, "assignment", None, 0, Some(2), Some(clock), opponentRating = Some(1050), assignment = Some("T" * 40), steer = List("e2e4"), theme = Some("t"), down = 1, counted = false))
      assertEquals(store.m("THEME007").counted, false)
      await(cai.newPersona("THEME008", 122, aiWhite = true, "assignment", None, 0, Some(2), Some(clock), startFen = Some("8/8/8/4k3/8/8/4P3/4K3 w - -"), opponentRating = Some(1050), assignment = Some("T" * 40), steer = List("e2e4"), counted = false))
      assertEquals((store.m("THEME008").steer, store.m("THEME008").startFen.isDefined, store.m("THEME008").counted), (Nil, true, false))
    finally cai.setLadder(cai.Ladder())

  // chessmen: CM-P047
  test("roaming character: in a new game and a substitution, marked roam, kept by a rematch; no relief, no book"):
    await(cai.newPersona("ROAMNEW1", 123, aiWhite = true, "new-game", None, 0, Some(3), Some(clock), character = Some("isnusun"), roam = true))
    await(cai.newPersona("ROAMSUB1", 123, aiWhite = true, "substitution", Some("ORIG0003"), 10, Some(3), Some(clock), character = Some("isnusun"), roam = true))
    // a tester's character (no roam) is never placed in a substitution
    await(cai.newPersona("ROAMSUB2", 123, aiWhite = true, "substitution", Some("ORIG0004"), 10, Some(3), Some(clock), character = Some("isnusun")))
    // never with queen odds or from a position
    await(cai.newPersona("ROAMQO01", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock), strategy = "queenOdds@1", character = Some("isnusun"), roam = true))
    val n = store.m("ROAMNEW1")
    assertEquals((n.character, n.roam, n.book, n.master, n.ladder), (Some("isnusun"), true, None, false, None))
    assertEquals(n.difficulty, "character-isnusun-blitz")
    val sub = store.m("ROAMSUB1")
    assertEquals((sub.character, sub.roam, sub.difficulty), (Some("isnusun"), true, "character-isnusun-blitz"))
    assertEquals((store.m("ROAMSUB2").character, store.m("ROAMSUB2").roam), (None, false))
    assertEquals((store.m("ROAMQO01").character, store.m("ROAMQO01").roam), (None, false))
    // relief never applies to a character game
    await(cai.newPersona("ROAMREL1", 123, aiWhite = true, "new-game", None, 0, Some(3), Some(clock), reliefLosses = Some(2), character = Some("isnusun"), roam = true))
    assertEquals(store.m("ROAMREL1").relief, None)
    await(cai.rematchPersona("ROAMNEW1", "ROAMREM1", 123, aiWhite = false, 0, Some(clock)))
    assertEquals((store.m("ROAMREM1").character, store.m("ROAMREM1").roam), (Some("isnusun"), true))

  test("playing mix: drawn per strength profile; missing or invalid mix = balanced@1"):
    val s = PersonaSettings(enabled = true, playingMix = Map(5 -> Vector("balanced@1" -> 1.0, "other@1" -> 3.0)))
    assertEquals(s.drawPlaying(5, 0.1), "balanced@1")
    assertEquals(s.drawPlaying(5, 0.9), "other@1")
    assertEquals(s.drawPlaying(2, 0.9), "balanced@1")
    assertEquals(PersonaSettings(playingMix = Map(1 -> Vector("x@1" -> 0.0))).drawPlaying(1, 0.5), "balanced@1")

  test("derived persona for a game without a record: baseline, origin from the in-memory link if any"):
    val d = derived("LEGACY01", 125, aiWhite = false, None, Some(clock))
    assertEquals((d.playing, d.origin, d.firstAiPly), ("balanced@1", "unknown", 1))
    val s = derived("LEGACY02", 125, aiWhite = true, Some("ORIGINAL" -> 11), Some(clock))
    assertEquals((s.origin, s.from, s.firstAiPly), ("substitution", Some("ORIGINAL"), 12))

  // ---------------------------------------------------------------- the block
  test("ci block: contract 1, the persona ids, the pinned version (when tbase takes it), state; no channel"):
    val g = game()
    g.evals = Vector(Eval(1, Some(20), None), Eval(3, Some(-15), None), Eval(5, None, Some(4)))
    val b = block(g, caps, on, 7, Seq("e2e4", "c7c5", "g1f3", "d7d6", "f1c4", "g8f6", "e1g1"), fromStart = true)
    assertEquals((b \ "contract").as[Int], 1)
    assertEquals((b \ "persona" \ "configVersion").as[String], "cfg-649150d8c1a2")
    assertEquals((b \ "persona" \ "playing").as[String], "balanced@1")
    assertEquals((b \ "state" \ "evalHistory").as[JsArray].value.size, 3)
    assertEquals((b \ "state" \ "evalHistory" \ 2 \ "mate").as[Int], 4)
    assertEquals((b \ "state" \ "openingMoves").as[List[String]].last, "e1g1")
    assertEquals((b \ "state" \ "opponentBand").as[Int], 3)
    assert((b \ "channel").isEmpty && (b \ "state" \ "startFen").isEmpty)
    assert(!b.toString.contains("user") && !b.toString.contains("rating"))

  test("ci block for a phase 1 tbase: no configVersion; a guest: band unknown; not from the start: no opening"):
    val b = block(game(persona(band = None)), phase1Caps, on, 7, Seq("e2e4"), fromStart = false)
    assert((b \ "persona" \ "configVersion").isEmpty)
    assertEquals((b \ "state" \ "opponentBand").as[String], "unknown")
    assertEquals((b \ "state" \ "openingMoves").as[List[String]], Nil)

  test("history limits: the first evaluation and the latest ones, plies before the request only, up to 80 moves"):
    val g = game()
    (0 until 200).foreach(i => g.addEval(Eval(1 + 2 * i, Some(i), None), 80))
    assertEquals(g.evals.size, 80)
    assertEquals(g.evals.head.ply, 1) // the start evaluation stays
    assertEquals(g.evals.last.ply, 399)
    val b = block(g, caps.copy(maxEvalHistory = 40, maxOpeningPlies = 20), on, 401, Seq.fill(120)("e2e4"), fromStart = true)
    val plies = (b \ "state" \ "evalHistory").as[List[JsObject]].map(e => (e \ "ply").as[Int])
    assertEquals(plies.size, 40) // tbase's limit is lower than lila's: tbase's
    assert(plies.forall(_ < 401) && plies == plies.sorted && plies.head == 1 && plies.last == 399)
    // never a ply at or after the request's (tbase refuses them)
    val earlier = block(g, caps, on, 301, Nil, fromStart = true)
    assert((earlier \ "state" \ "evalHistory").as[List[JsObject]].forall(e => (e \ "ply").as[Int] < 301))
    assertEquals((b \ "state" \ "openingMoves").as[List[String]].size, 20)

  // ---------------------------------------------------------------- when the block is not sent
  test("fallbacks: the block goes only to a tbase that can play the persona; every other case is named"):
    val g = game()
    assertEquals(sendDecision(on, Some(caps), g), Right(caps))
    assertEquals(sendDecision(on.copy(sendCi = false), Some(caps), g), Left("send-ci-off"))
    assertEquals(sendDecision(on.copy(enabled = false), Some(caps), g), Left("persona-off"))
    assertEquals(sendDecision(on, None, g), Left("capabilities-unknown"))
    assertEquals(sendDecision(on, Some(caps.copy(enabled = false)), g), Left("ci-switched-off-at-tbase"))
    assertEquals(sendDecision(on, Some(caps.copy(contracts = Set(2))), g), Left("contract-unsupported"))
    val odd = game(persona().copy(playing = "attacker@1"))
    assertEquals(sendDecision(on, Some(caps), odd), Left("persona-unsupported:attacker@1"))
    // known to tbase but not switched on for this channel (dev/prod isolation): not sent either
    val devOnly = caps.copy(ids = caps.ids + "attacker@1", active = Some(Set.empty), channel = Some("prod"))
    assertEquals(sendDecision(on, Some(devOnly), odd), Left("persona-unsupported:attacker@1"))
    assertEquals(sendDecision(on, Some(devOnly), g), Right(devOnly)) // the baseline is always allowed
    g.ciRefused = Some("ci-persona")
    assertEquals(sendDecision(on, Some(caps), g), Left("ci-refused:ci-persona"))

  test("a refused block is recognised (and only a refused block): the move is asked again without it"):
    assertEquals(ciRefusal(400, Json.obj("code" -> "ci-persona")), Some("ci-persona"))
    assertEquals(ciRefusal(400, Json.obj("code" -> "ci")), Some("ci"))
    assertEquals(ciRefusal(400, Json.obj("code" -> "candidates")), None)
    assertEquals(ciRefusal(401, Json.obj("code" -> "ci-state")), None)

  test("capabilities from tbase: phase 1 (no channel) and phase 2 answers"):
    val p1 = Json.obj(
      "configVersion" -> "cfg-649150d8c1a2",
      "ci" -> Json.obj(
        "contracts" -> Json.arr(1),
        "strategies" -> Json.arr("standard@1"),
        "personalities" -> Json.arr("balanced@1"),
        "algorithms" -> Json.arr("weighted@1"),
        "enabled" -> true,
        "maxEvalHistory" -> 80,
        "maxOpeningPlies" -> 80
      )
    )
    val c1 = capabilities(p1).get
    assertEquals((c1.channel, c1.active, c1.accepts), (None, None, Set.empty[String]))
    assert(c1.allows("balanced@1") && !c1.allows("attacker@1"))
    val p2 = p1 ++ Json.obj("ci" -> ((p1 \ "ci").as[JsObject] ++ Json.obj(
      "channel" -> "prod",
      "active" -> Json.arr(),
      "accepts" -> Json.arr("persona.configVersion")
    )))
    val c2 = capabilities(p2).get
    assertEquals((c2.channel, c2.active, c2.accepts), (Some("prod"), Some(Set.empty[String]), Set("persona.configVersion")))
    assert(c2.allows("weighted@1"))
    assertEquals(capabilities(Json.obj("ok" -> true)), None)

  // ---------------------------------------------------------------- recovery after a restart
  private def logged(ply: Int, cp: Int, loss: Option[Int], move: String = "e7e5", reply: String = "g1f3") =
    BSONDocument(
      "ply" -> ply,
      "move" -> BSONDocument("uci" -> move),
      "candidates" -> BSONArray(
        BSONDocument("uci" -> move, "rank" -> 1, "cp" -> cp, "expectedReply" -> reply),
        BSONDocument("uci" -> "a7a6", "rank" -> 2, "cp" -> (cp - 50))
      ),
      "timing" -> BSONDocument("category" -> "middlegame"),
      "decision" -> BSONDocument("defense" -> loss.fold(BSONDocument())(l => BSONDocument("countedLossCp" -> l)))
    )

  test("restored: every earlier AI move logged; previous decision, losses (newest first) and evaluations rebuilt"):
    val docs = List(logged(1, 10, Some(0)), logged(3, 30, Some(120)), logged(5, -40, Some(35), "d7d5", "e4d5"))
    val r = recover(docs, firstAiPly = 1, currentPly = 7, maxEvals = 80)
    assertEquals(r.recovery, Recovery.Restored)
    assertEquals(r.missing, Nil)
    assertEquals(r.previous, Some(Previous("middlegame", Some("e4d5"), List(35, 120, 0), List("d7d5", "e7e5", "e7e5"))))
    assertEquals(r.evals.map(e => e.ply -> e.cp), Vector(1 -> Some(10), 3 -> Some(30), 5 -> Some(-40)))

  test("partial: some earlier AI moves have no record; the game goes on with what is there"):
    val r = recover(List(logged(1, 10, Some(0)), logged(5, -40, None)), 1, 9, 80)
    assertEquals(r.recovery, Recovery.Partial)
    assertEquals(r.missing, List(3, 7))
    assertEquals(r.previous.map(_.losses), Some(List(0)))

  test("unavailable: earlier AI moves, none logged (log off or expired); fresh: no earlier AI move"):
    assertEquals(recover(Nil, 1, 9, 80).recovery, Recovery.Unavailable)
    assertEquals(recover(Nil, 1, 9, 80).previous, None)
    assertEquals(recover(Nil, 1, 1, 80).recovery, Recovery.Fresh)
    assertEquals(recover(Nil, 10, 10, 80).recovery, Recovery.Fresh) // a substitution's first AI move

  test("recovery uses the recorded evaluation when there is one, and ignores records at or after the current ply"):
    val withEval = logged(3, 30, None) ++ BSONDocument("persona" -> BSONDocument("eval" -> BSONDocument("mate" -> 3)))
    val r = recover(List(logged(1, 10, None), withEval, logged(9, 99, None)), 1, 5, 80)
    assertEquals(r.evals.map(e => (e.ply, e.cp, e.mate)), Vector((1, Some(10), None), (3, None, Some(3))))
    assertEquals(r.recovery, Recovery.Restored)

  test("substitution after a restart: expected AI plies start at the first AI ply of the continuation"):
    assertEquals(aiPliesBefore(12, 18), List(12, 14, 16))
    val r = recover(List(logged(12, 0, None), logged(14, 0, None), logged(16, 0, None)), 12, 18, 80)
    assertEquals(r.recovery, Recovery.Restored)

  // ---------------------------------------------------------------- engine evaluation and logging
  test("the AI's evaluation comes from Stockfish's best line; mate 0 is not an evaluation"):
    val res = ChessmenEnginePool.Result(List(ChessmenEnginePool.Line("e2e4", Some(35), None)), 14, 100, 0)
    assertEquals(ChessmenAiPlayer.evalOf(res, 6), Some(Eval(6, Some(35), None)))
    val mate = ChessmenEnginePool.Result(List(ChessmenEnginePool.Line("h5f7", None, Some(-2))), 14, 100, 0)
    assertEquals(ChessmenAiPlayer.evalOf(mate, 6), Some(Eval(6, None, Some(-2))))
    val zero = ChessmenEnginePool.Result(List(ChessmenEnginePool.Line("h5f7", None, Some(0))), 14, 100, 0)
    assertEquals(ChessmenAiPlayer.evalOf(zero, 6), None)

  test("the decision log's persona part: status, what was sent and applied, fallbacks, context; no identity"):
    val g = game()
    g.evals = Vector(Eval(1, Some(5), None), Eval(3, Some(9), None))
    g.previous = Some(Previous("middlegame", None, List(40, 10))) // already holds this move's loss
    val d = ChessmenAiPlayer.moveDoc(
      g,
      Some(Previous("middlegame", None, List(10))), // the memory the decision was made with
      sent = true,
      Some(Json.obj("applied" -> Json.obj("playing" -> "balanced@1"), "channel" -> "dev")),
      List("config-changed", "config-changed"),
      Some(Eval(5, Some(12), None)),
      5
    )
    assertEquals(d.string("status"), Some("recorded"))
    assertEquals(d.getAsOpt[Boolean]("sent"), Some(true))
    assertEquals(d.string("channel"), Some("dev"))
    assertEquals(d.getAsOpt[List[String]]("fallbacks"), Some(List("config-changed")))
    assertEquals(d.child("context").flatMap(_.int("evalHistory")), Some(2))
    assertEquals(d.child("context").flatMap(_.int("recentLosses")), Some(1))
    assertEquals(d.child("context").flatMap(_.string("recovery")), Some("fresh"))

  // ---------------------------------------------------------------- TASK #035 event strength
  private def eventOn(fromMin: Long, toMin: Long) =
    val now = java.time.Instant.now
    cai.setEvent(Some(cai.Event("pulung-", now.plusSeconds(fromMin * 60), now.plusSeconds(toMin * 60))))

  test("event: a member's new game and its rematch play the event profile, pinned in the persona"):
    eventOn(-10, 60)
    await(cai.newPersona("EVGAME01", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock)))
    val p = store.m("EVGAME01")
    assertEquals(p.event, Some("pulung-"))
    assertEquals(p.difficulty, "pulung-expert")
    await(cai.rematchPersona("EVGAME01", "EVGAME02", 125, aiWhite = true, 0, Some(clock)))
    assertEquals(store.m("EVGAME02").event, Some("pulung-"))
    // read back from the stored record: the event stays with the game
    assertEquals(ChessmenCiPersona.read(ChessmenCiPersona.write(p) ++ BSONDocument("_id" -> p.gameId)).flatMap(_.event), Some("pulung-"))
    cai.setEvent(None)

  test("event: never guests, substitutions, queen odds or games outside the window"):
    eventOn(-10, 60)
    await(cai.newPersona("EVGUEST1", 122, aiWhite = false, "new-game", None, 0, None, Some(clock)))
    await(cai.newPersona("EVSUBST1", 123, aiWhite = false, "substitution", Some("ORIG0001"), 10, Some(3), Some(clock)))
    await(cai.newPersona("EVQUEEN1", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock), strategy = "queenOdds@1"))
    await(cai.rematchPersona("EVSUBST1", "EVSUBST2", 123, aiWhite = true, 0, Some(clock)))
    assertEquals(List("EVGUEST1", "EVSUBST1", "EVQUEEN1", "EVSUBST2").map(store.m(_).event), List(None, None, None, None))
    assertEquals(store.m("EVGUEST1").difficulty, "casual")
    eventOn(10, 60) // not started yet
    await(cai.newPersona("EVEARLY1", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock)))
    eventOn(-60, -1) // over
    await(cai.newPersona("EVLATE01", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock)))
    assertEquals(List("EVEARLY1", "EVLATE01").map(store.m(_).event), List(None, None))
    // a game created during the event keeps it after the event ends
    eventOn(-10, 60)
    await(cai.newPersona("EVKEEP01", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock)))
    cai.setEvent(None)
    assertEquals(store.m("EVKEEP01").difficulty, "pulung-expert")

  // ---------------------------------------------------------------- CM-P003 internal rating
  test("rating: kept only with log-rating, copied to a rematch, read back from the record; never otherwise"):
    await(cai.newPersona("RTOFF001", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock), opponentRating = Some(1615)))
    assertEquals(store.m("RTOFF001").opponentRating, None)
    cai.setPersonaSettings(on.copy(logRating = true))
    await(cai.newPersona("RTON0001", 125, aiWhite = false, "new-game", None, 0, Some(3), Some(clock), opponentRating = Some(1615)))
    await(cai.rematchPersona("RTON0001", "RTON0002", 125, aiWhite = true, 0, Some(clock)))
    val p = store.m("RTON0001")
    assertEquals((p.opponentRating, store.m("RTON0002").opponentRating), (Some(1615), Some(1615)))
    assertEquals(ChessmenCiPersona.read(ChessmenCiPersona.write(p) ++ BSONDocument("_id" -> p.gameId)).flatMap(_.opponentRating), Some(1615))
    await(cai.newPersona("RTGUEST1", 122, aiWhite = false, "new-game", None, 0, None, Some(clock)))
    assertEquals(store.m("RTGUEST1").opponentRating, None)
    cai.setPersonaSettings(on)

  // ---------------------------------------------------------------- CM-P021 master level
  test("master: who plays it (switch, rating from, testers) and how it searches (nodes, time, clock, lines)"):
    val m = cai.Master(enabled = true, from = 2200, testers = Set("9990000102"))
    assert(m.applies("someone", 2250) && m.applies("9990000102", 1500) && !m.applies("someone", 2199))
    assert(!m.copy(enabled = false).applies("9990000102", 2500))
    assertEquals(m.search("bullet", Some(120000)), (250000, 600))
    assertEquals(m.search("bullet", Some(10000)), (250000, 250)) // clock / 40
    assertEquals(m.search("bullet", Some(2000)), (250000, 100)) // never under min-search-ms
    assertEquals(m.search("blitz", None), (400000, 900))
    val plain = ChessmenAiPlayer.searchFor(persona(), "bullet", Some(120000), 10, 100, m)
    assertEquals(plain, ChessmenAiPlayer.Search(10, 100, None))
    val deep = ChessmenAiPlayer.searchFor(persona().copy(master = true), "bullet", Some(120000), 10, 100, m)
    assertEquals(deep, ChessmenAiPlayer.Search(4, 600, Some(250000)))
    // a master game in relief plays expert: the normal search
    val relief = persona().copy(master = true, relief = Some(cai.ReliefInfo(2, "member-master", "member-expert")))
    assertEquals(ChessmenAiPlayer.searchFor(relief, "bullet", Some(120000), 10, 100, m).nodes, None)

  test("master: a member's new game or substitution, pinned, kept by a rematch and in the record; never guests or queen odds"):
    cai.setEvent(Some(cai.Event("member-", java.time.Instant.now.minusSeconds(60), java.time.Instant.now.plusSeconds(600))))
    await(cai.newPersona("MSGAME01", 125, aiWhite = false, "new-game", None, 0, Some(5), Some(clock), master = true))
    val p = store.m("MSGAME01")
    assertEquals((p.master, p.difficulty, p.event, p.ladder), (true, "member-master", None, None))
    await(cai.rematchPersona("MSGAME01", "MSGAME02", 125, aiWhite = true, 0, Some(clock)))
    assertEquals(store.m("MSGAME02").difficulty, "member-master")
    await(cai.newPersona("MSSUBST1", 123, aiWhite = true, "substitution", Some("ORIG0002"), 10, Some(3), Some(clock), master = true))
    assertEquals(store.m("MSSUBST1").difficulty, "member-master")
    await(cai.newPersona("MSGUEST1", 125, aiWhite = false, "new-game", None, 0, None, Some(clock), master = true))
    await(cai.newPersona("MSQUEEN1", 125, aiWhite = false, "new-game", None, 0, Some(5), Some(clock), strategy = "queenOdds@1", master = true))
    assertEquals(List("MSGUEST1", "MSQUEEN1").map(store.m(_).master), List(false, false))
    await(cai.newPersona("MSNOT001", 125, aiWhite = false, "new-game", None, 0, Some(5), Some(clock)))
    assertEquals(store.m("MSNOT001").difficulty, "member-expert") // not master: the event profile as before
    cai.setEvent(None)
    val back = ChessmenCiPersona.read(ChessmenCiPersona.write(p) ++ BSONDocument("_id" -> p.gameId))
    assertEquals(back.map(_.master), Some(true))
    val notMaster = store.m("MSNOT001")
    assertEquals(ChessmenCiPersona.write(notMaster).contains("master"), false) // other records unchanged
    assertEquals(ChessmenCiPersona.read(ChessmenCiPersona.write(notMaster) ++ BSONDocument("_id" -> "MSNOT001")).map(_.master), Some(false))

  test("master: relief plays member-expert (ladder off) or the top ladder level (ladder on)"):
    cai.setRelief(cai.Relief(enabled = true))
    await(cai.newPersona("MSRELF01", 125, aiWhite = false, "new-game", None, 0, Some(5), Some(clock), reliefLosses = Some(2), master = true))
    assertEquals(store.m("MSRELF01").relief.map(_.played), Some("member-expert"))
    assertEquals(store.m("MSRELF01").relief.map(_.normal), Some("member-master"))
    cai.setLadder(cai.Ladder(enabled = true))
    await(cai.newPersona("MSRELF02", 125, aiWhite = false, "new-game", None, 0, Some(5), Some(clock), opponentRating = Some(2300), reliefLosses = Some(2), master = true))
    assertEquals((store.m("MSRELF02").relief.map(_.played), store.m("MSRELF02").ladder), (Some("member-L7"), None))
    cai.setLadder(cai.Ladder())
    cai.setRelief(cai.Relief())

  test("master: the mistakes of a game are counted back from the decision log after a restart"):
    def doc(ply: Int, reason: String) =
      BSONDocument("ply" -> ply, "move" -> BSONDocument("uci" -> "e2e4"), "decision" -> BSONDocument("reason" -> reason))
    val r = ChessmenCiContext.recover(List(doc(0, "book"), doc(2, "mistake"), doc(4, "weighted"), doc(6, "mistake")), 0, 8, 80)
    assertEquals(r.previous.map(_.mistakes), Some(2))

  test("CM-P039: chance searches, positions, results and the engine line's pv"):
    val diag = Json.obj(
      "chance" -> Json.obj(
        "status" -> "search",
        "searches" -> Json.arr(
          Json.obj("id" -> "p:d2d4", "moves" -> Json.arr("d2d4"), "multiPv" -> 2),
          Json.obj("id" -> "s:d2d4", "moves" -> Json.arr("d2d4"), "multiPv" -> 1, "nodes" -> 2000),
          Json.obj("id" -> "bad", "moves" -> Json.arr("zz99"))
        )
      )
    )
    assertEquals(
      ChessmenAiPlayer.chanceSearches(diag),
      List(
        ChessmenAiPlayer.ChanceAsk("p:d2d4", List("d2d4"), 2, None),
        ChessmenAiPlayer.ChanceAsk("s:d2d4", List("d2d4"), 1, Some(2000))
      )
    )
    assertEquals(ChessmenAiPlayer.chanceSearches(Json.obj("chance" -> Json.obj("status" -> "planted"))), Nil)
    assertEquals(ChessmenAiPlayer.extendPosition("startpos", List("e2e4")), "startpos moves e2e4")
    assertEquals(ChessmenAiPlayer.extendPosition("startpos moves e2e4", List("e7e5", "g1f3")), "startpos moves e2e4 e7e5 g1f3")
    assertEquals(
      ChessmenEnginePool.pvOf("info depth 12 multipv 1 score cp 22 nodes 1 pv e2e4 c7c5 g1f3 d7d6 bmc 0.1"),
      List("e2e4", "c7c5", "g1f3", "d7d6")
    )
    val r = ChessmenEnginePool.Result(List(ChessmenEnginePool.Line("c6d4", Some(250), None, None, List("c6d4", "f3d4"))), 12, 90, 0)
    assertEquals((ChessmenAiPlayer.chanceResult("p:d2d4", r) \ "lines" \ 0 \ "pv").as[List[String]], List("c6d4", "f3d4"))
