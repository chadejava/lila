package lila.core

/* chessmen: Chess Intelligence opponents in Quick Pairing (TASK #011 phase 2, lila-fork/docs/CHESS_INTELLIGENCE.md).
 *
 * A search that finds no person within its fallback window gets an AI Player instead: a normal lila game
 * with an AI player whose aiLevel encodes the difficulty profile and the time-management personality,
 *   aiLevel = 100 + 10 x personality + profile      (profile 1-5, personality 0-4: 101 to 145)
 * so a rematch (which copies aiLevel) keeps both, and no other storage is needed. lila's own AI levels are
 * 1-8, so a level from 100 is always ours. During the game it looks like any anonymous opponent; after the
 * game it is shown as an AI Player. lila never rates AI games.
 *
 * Settings are loaded by lila.fishnet.Env (config chessmen.ai-fallback, which owns the engine pool); the
 * lobby (guests) and the pools (members) read them on every check. Off unless configured.
 */
object chessmenAi:

  val profiles = Vector("beginner", "casual", "intermediate", "advanced", "expert")
  val personalities = Vector("impulsive", "fast", "normal", "thoughtful", "deliberate")

  def level(profile: Int, personality: Int): Int = 100 + 10 * personality + profile
  def is(level: Int): Boolean = level >= 101 && level <= 145 && level % 10 >= 1 && level % 10 <= 5
  def isCi(aiLevel: Option[Int]): Boolean = aiLevel.exists(is)
  def profileOf(level: Int): String = profiles((level % 10) - 1)
  def personalityOf(level: Int): String = personalities(math.min(4, math.max(0, (level - 100) / 10)))

  /* A CI opponent is an anonymous player like any other, with its per-game alias. With
   * chessmen.ai-fallback.reveal it becomes "AI Player · <strength>" once the game is over; off by default:
   * it keeps the name it played under (Chacha 2026-12-15). */
  def revealed(gameOver: Boolean): Boolean = gameOver && current.reveal
  def hidden(aiLevel: Option[Int], gameOver: Boolean): Boolean = isCi(aiLevel) && !revealed(gameOver)
  def label(level: Int): String = labelIn(level, "en")

  /* CM-P050: "Artificial Intelligence · <strength>" in a language (keys ai.label.strength and ai.strength.<profile> in
   * conf/chessmen-text); the English text, as before, while the texts are not loaded (tests) */
  def labelIn(level: Int, language: String): String =
    val strength = textOr(language, s"ai.strength.${profileOf(level)}", profileOf(level).capitalize)
    textOr(language, "ai.label.strength", "Artificial Intelligence · {0}").replace("{0}", strength)

  /* lila's own AI levels 1-8 (not a Chess Intelligence opponent): "Artificial Intelligence · Level <level>" */
  def levelLabel(level: Int, language: String = "en"): String =
    textOr(language, "ai.label.level", "Artificial Intelligence · Level {0}").replace("{0}", level.toString)

  private def textOr(language: String, key: String, english: String): String =
    val text = lila.core.chessmen.text(language, key)
    if text == key then english else text

  case class Settings(
      enabled: Boolean = false,
      // show the "person or AI Player" note and the People only switch before a search (hidden: Chacha
      // 2026-12-15); hidden, every search may end with an AI Player and a saved People only is ignored
      notice: Boolean = false,
      // after the game, show a CI opponent as "AI Player · <strength>" instead of its alias (off: Chacha 2026-12-15)
      reveal: Boolean = false,
      // CI-1.3 adaptive defence and mistake cooldown (TASK #011 phase 2.2): ask CI for it and send the AI's
      // recent losses; off = CI-1.2 choice
      defense: Boolean = false,
      // seconds [min, max] per speed; one deadline is drawn per search
      windows: Map[String, (Int, Int)] = Map(
        "bullet" -> (10, 20),
        "blitz" -> (20, 35),
        "rapid" -> (35, 50),
        "classical" -> (50, 70)
      ),
      // lowest hidden rating of each profile after the first (900 = casual from 900, ...)
      bands: Vector[Int] = Vector(900, 1300, 1700, 2100),
      guestProfile: Int = 2,
      // drawing weights of the timing personalities (impulsive .. deliberate)
      personalityWeights: Vector[Double] = Vector(5, 15, 60, 15, 5)
  ):
    def window(speed: String): Option[(Int, Int)] = windows.get(speed)
    def profileForRating(rating: Int): Int = 1 + bands.count(rating >= _)
    def drawDeadlineSeconds(speed: String): Option[Int] =
      window(speed).map: (lo, hi) =>
        lo + java.util.concurrent.ThreadLocalRandom.current().nextInt(math.max(0, hi - lo) + 1)
    def drawPersonality: Int =
      val total = personalityWeights.sum
      var x = java.util.concurrent.ThreadLocalRandom.current().nextDouble() * total
      val i = personalityWeights.indexWhere { w =>
        x -= w
        x < 0
      }
      if i < 0 then 2 else i

  @volatile private var current = Settings()
  def settings: Settings = current
  def setSettings(s: Settings): Unit = current = s

  /* Set by the engine pool: true when another AI game can start now (engine up, queue short, game limit). */
  /* AI Player substitution (TASK #020 phase 1, lila-fork/docs/reports/TASK_020_AI_SUBSTITUTION_INVESTIGATION.md):
   * in a Quick Pairing game, when a player has been offline longer than the grace period of the speed, the
   * game ends as "Claim victory" does (lila.round.Finisher.rageQuit) and the remaining player continues the
   * same position in a linked casual game against an AI Player. Config chessmen.ai-substitution, off unless set. */
  case class Substitution(
      enabled: Boolean = false,
      // seconds of absence (from the moment lila marks the player offline) before the AI Player takes over
      graceSeconds: Map[String, Int] = Map("bullet" -> 10, "blitz" -> 20, "rapid" -> 40, "classical" -> 75),
      // half-moves played before a takeover is possible (5 moves each)
      minPlies: Int = 10
  ):
    def graceMillis(speed: String): Long = graceSeconds.getOrElse(speed, 75).toLong * 1000

  @volatile private var substitutionSettings = Substitution()
  def substitution: Substitution = substitutionSettings
  def setSubstitution(s: Substitution): Unit = substitutionSettings = s

  /* Which players of a Quick Pairing game chose mixed matchmaking (person or AI Player), set when the game is
   * paired. Kept in memory: after a restart nobody is marked, so no substitution happens (the normal claim
   * stays), which is the safe side. People only players are never given an AI continuation. */
  private val mixedGames = scala.collection.concurrent.TrieMap.empty[String, (Boolean, Boolean, Long)]
  def setMixed(gameId: String, white: Boolean, black: Boolean): Unit =
    val now = System.currentTimeMillis
    if mixedGames.size > 20000 then
      mixedGames.filterInPlace((_, v) => now - v._3 < 6 * 3600 * 1000L)
    if white || black then mixedGames.put(gameId, (white, black, now))
  def isMixedKnown(gameId: String): Boolean = mixedGames.contains(gameId)
  def allowsAi(gameId: String, white: Boolean): Boolean =
    mixedGames.get(gameId).exists(m => if white then m._1 else m._2)

  /* TASK #022 phase 0: AI continuations for the CI decision log: continuation id -> (original game id, first
   * ply, time). In memory: after a restart a continuation still running is logged as "unknown" origin. */
  private val continuations = scala.collection.concurrent.TrieMap.empty[String, (String, Int, Long)]
  def markContinuation(gameId: String, original: String, startPly: Int): Unit =
    val now = System.currentTimeMillis
    if continuations.size > 5000 then continuations.filterInPlace((_, v) => now - v._3 < 6 * 3600 * 1000L)
    continuations.put(gameId, (original, startPly, now))
  def continuationOf(gameId: String): Option[(String, Int)] = continuations.get(gameId).map(c => c._1 -> c._2)

  /* TASK #024 phase 2 (lila-fork/docs/reports/TASK_024_PHASE0_CI_ARCHITECTURE.md 5.6 and 13a): the AI's persona for one
   * game, chosen once when the game is created and kept in its own collection (chessmen_ci_persona, one record per AI
   * game, never changed afterwards). aiLevel stays as it was (strength and thinking personality), so old games,
   * rematches and every existing reader keep working; a game without a record plays the CI-1.3 baseline.
   * No player identity, account number or rating is stored: the opponent's strength is a band 1-5 or unknown. */
  case class Persona(
      gameId: String,
      level: Int, // aiLevel: strength profile and thinking personality
      aiColor: String, // "white" or "black"
      playing: String, // playing personality, key@version
      strategy: String,
      algorithm: String,
      configVersion: Option[String], // tbase's settings version when the game was created (None = not known then)
      origin: String, // "new-game", "rematch" or "substitution"
      from: Option[String], // rematch: the previous game; substitution: the original game of the two people
      firstAiPly: Int, // the first ply at which the AI is to move
      opponentBand: Option[Int], // the opponent's strength band 1-5; None = unknown (guests)
      startFen: Option[String], // None = the standard start position
      timeControl: Option[String],
      speed: String,
      rematchDepth: Int = 0, // 1 = first rematch, 2 = rematch of a rematch, ...
      event: Option[String] = None, // TASK #035: the event profile prefix this game plays with (pinned), None = normal
      // CM-P003: the human's hidden rating for this speed at game start (internal only, persona.log-rating); no identity
      opponentRating: Option[Int] = None,
      // CM-P006: the member's strength-ladder level 1-7 (tbase profile member-L<n>), pinned; None = no ladder
      ladder: Option[Int] = None,
      ladderBasis: Option[LadderBasis] = None,
      // chessmen: M-140, a rating step (tbase profile key from chessmen.ai-fallback.steps), pinned; it replaces the
      // ladder level and the event profile for members in the steps' rating range
      step: Option[String] = None,
      // CM-P011: a relief game (after a losing streak): the streak, the difficulty it would have had, the one it plays
      relief: Option[ReliefInfo] = None,
      // CM-P021: the master level (tbase profile member-master), pinned; it replaces the ladder and the event profile
      master: Boolean = false,
      // chessmen: CM-P022, the opening-book persona A-F, drawn once per game (standard start only) and kept by a
      // rematch; tbase decides per AI level whether it plays that persona's book, book O or none (personaBooks.enabled)
      book: Option[String] = None,
      // chessmen: CM-P028, a CHARACTER (a clone of a real player's style and strength, e.g. e4cool), pinned; it
      // replaces the ladder, master, the event profile and relief; a rematch keeps it
      character: Option[String] = None,
      // chessmen: CM-P037, the attempt ticket of a coach's assignment game (origin "assignment"): the level is fixed at
      // the start and relief never applies; a rematch does not copy it (lila-fork/docs/reports/CM-P037_A1_REPORT.md)
      assignment: Option[String] = None,
      // chessmen: CM-P037 A4, a coach's thematic opening: its line (UCI from the start, at most 40 plies); tbase plays
      // it on the AI's turns while the game follows it (CM-P037_A4_REPORT.md); Nil = none
      steer: List[String] = Nil,
      // chessmen: CM-P039, chances tbase planted in this game (counted by lila as they happen; the AI's rating is then
      // not updated)
      chances: Int = 0,
      // chessmen: CM-P047, the character came by roaming (Quick Pairing or substitution), not from a tester's /ai link
      roam: Boolean = false,
      // chessmen: CM-P049 T1, a student's thematic game from Practice: the site's theme id, and how many levels below
      // the member's usual level the AI plays (1: like relief, but the AI's rating still counts)
      theme: Option[String] = None,
      easier: Int = 0,
      // chessmen: CM-P049 correction, false = an unrated game: not in the internal rating (member nor AI)
      counted: Boolean = true,
      // chessmen: M-165, the chess.men play link (its short name) this game came from: the after-game panel only
      playLink: Option[String] = None,
      // chessmen: M-191, the chess.men site's level plan for a member's Quick Pairing game (style, easier or normal
      // and why); a rematch copies it
      plan: Option[Plan] = None,
      // chessmen: M-191, "won on the board, lost on time": the hidden ratings did not change (set when the game ends)
      timeWin: Boolean = false
  ):
    def profile: String = profileOf(level)
    def thinking: String = personalityOf(level)
    // the difficulty sent to tbase: the ladder level, the event's hidden profile (e.g. pulung-expert) or the normal one
    def difficulty: String = relief.fold(normalDifficulty)(_.played)
    def normalDifficulty: String =
      character.fold(
        if master then Master.key else step.getOrElse(ladder.fold(event.fold(profile)(_ + profile))(Ladder.key))
      )(Character.key(_, speed))

  object Persona:
    // chessmen: CM-P022, the persona opening books (CM-P017 A-F; O is chosen by tbase for 500-1000 levels)
    val books = Vector("A", "B", "C", "D", "E", "F")
    def drawBook(roll: Double): String = books(math.min(books.size - 1, math.max(0, (roll * books.size).toInt)))
    // a new game in standard play draws a persona; a rematch keeps the previous one (draws one if it had none)
    def bookFor(standard: Boolean, previous: Option[String], roll: Double): Option[String] =
      Option.when(standard)(previous.getOrElse(drawBook(roll)))
    val baselinePlaying = "balanced@1"
    val baselineStrategy = "standard@1"
    val baselineAlgorithm = "weighted@1"
    val schema = 1

  /* the persona store (lila.fishnet.ChessmenCiPersona): idempotent create, cached get */
  trait PersonaStore:
    def create(p: Persona): Fu[Persona] // the record that is kept (the first one, when it already existed)
    def get(gameId: String): Fu[Option[Persona]]
    def addChance(gameId: String): Funit // chessmen: CM-P039, one more planted chance in this game
    // chessmen: M-191, the member lost on time while clearly ahead at the AI's last evaluation
    def markTimeWin(gameId: String): Funit

  /* what tbase's ci.ashx?action=config says it can play (TASK #024 phase 1/2), fetched by lila.fishnet.ChessmenAiPlayer */
  case class Capabilities(
      configVersion: String,
      enabled: Boolean, // tbase reads ci blocks at all (its emergency switch)
      contracts: Set[Int],
      ids: Set[String], // strategies, personalities and algorithms the tbase build knows
      active: Option[Set[String]], // switched on for lila's channel (None = every known id: no channels configured)
      channel: Option[String], // lila's channel as tbase sees it (None = tbase before phase 2)
      accepts: Set[String], // optional request fields ("persona.configVersion")
      maxEvalHistory: Int,
      maxOpeningPlies: Int
  ):
    def allows(id: String): Boolean =
      ids(id) && active.forall(a => a(id) || Set(Persona.baselinePlaying, Persona.baselineStrategy, Persona.baselineAlgorithm)(id))

  case class PersonaSettings(
      enabled: Boolean = false, // write persona records and send the ci block (config chessmen.ai-fallback.persona)
      sendCi: Boolean = true, // false = emergency switch: records are kept, requests go out without the ci block
      maxEvalHistory: Int = 80,
      openingPlies: Int = 80,
      logRating: Boolean = false, // CM-P003: keep the human's hidden rating in the persona record (dev only)
      // the playing personality mix per strength profile (1-5): (key@version, weight); missing = balanced@1 only
      playingMix: Map[Int, Vector[(String, Double)]] = Map.empty
  ):
    def drawPlaying(profile: Int, roll: Double): String =
      playingMix.get(profile).filter(m => m.nonEmpty && m.forall(_._2 >= 0) && m.map(_._2).sum > 0) match
        case None => Persona.baselinePlaying
        case Some(mix) =>
          var x = roll * mix.map(_._2).sum
          mix.find { (_, w) =>
            x -= w
            x < 0
          }.fold(mix.last._1)(_._1)

  /* TASK #035 (lila-fork/docs/reports/TASK_035_PULUNG2_EVENT_STRENGTH.md): a temporary event strength. Between `from`
   * and `to` a new Quick Pairing game of a member against the AI Player, and a rematch of one, gets `prefix` in its
   * persona (fixed for the whole game, whatever happens to the setting later): tbase then plays the hidden profile
   * prefix + strength (pulung-expert ...), whose numbers live in tbase's settings. Guests, AI substitutions, queen
   * odds and /ai never. Config chessmen.ai-fallback.event; off unless configured; needs persona records. */
  case class Event(prefix: String, from: java.time.Instant, to: java.time.Instant):
    def active(now: java.time.Instant): Boolean = !now.isBefore(from) && now.isBefore(to)
  @volatile private var eventV: Option[Event] = None
  def event: Option[Event] = eventV
  def setEvent(e: Option[Event]): Unit = eventV = e
  def eventNow: Option[String] = eventV.filter(_.active(java.time.Instant.now)).map(_.prefix)

  /* CM-P006 (lila-fork/docs/reports/CM-P006_STRENGTH_LADDER_DESIGN.md): the member strength ladder. A member's new
   * Quick Pairing game against the AI Player, or an AI substitution for a member, plays the level whose rating is
   * closest to (the member's hidden rating for the speed) - offset. A level's rating is its target until its own
   * hidden rating (CM-P004, shared across speeds) is settled (deviation below settledDeviation), then the measured
   * one. Config chessmen.ai-fallback.ladder; off unless configured; needs persona records. Guests never. */
  case class Ladder(
      enabled: Boolean = false,
      offset: Int = 150,
      targets: Vector[Int] = Ladder.defaultTargets,
      settledDeviation: Double = 100
  )
  object Ladder:
    val defaultTargets = Vector(300, 600, 900, 1200, 1500, 1800, 2100)
    def key(n: Int): String = s"member-L$n"
    def levelOf(key: String): Option[Int] = key.stripPrefix("member-L").toIntOption.filter(_ => key.startsWith("member-L"))
  /* chessmen: M-140, rating steps. A member whose hidden rating for the speed is in [from, to) plays, in a new Quick
   * Pairing game, an AI substitution or an assignment game in standard play, the step whose rating is closest to
   * (rating - offset), as the ladder does (CM-P006): a step's rating is its target until its own hidden rating (shared
   * across speeds) is settled, then the measured one. It replaces the ladder level and the event profile; master and
   * characters come first. Relief plays the step below, or `reliefBelow` below the first step; a rematch keeps the
   * step. Members outside the range are not affected. The profile keys and targets are config only:
   * chessmen.ai-fallback.steps { enabled, from, to, offset, levels = [{ key, target }], relief-below,
   * settled-deviation }. Off unless configured; needs persona records. Guests never. */
  case class Steps(
      enabled: Boolean = false,
      from: Int = 0,
      to: Int = 0,
      offset: Int = 120,
      levels: Vector[(String, Int)] = Vector.empty,
      reliefBelow: Option[String] = None,
      settledDeviation: Double = 100
  ):
    def has(key: String): Boolean = levels.exists(_._1 == key)
    def below(key: String): Option[String] = levels.indexWhere(_._1 == key) match
      case 0 => reliefBelow
      case i if i > 0 => levels(i - 1)._1.some
      case _ => none
  @volatile private var stepsV = Steps()
  def steps: Steps = stepsV
  def setSteps(st: Steps): Unit = stepsV = st
  def stepPick(rating: Int, st: Steps = stepsV): Option[String] =
    if !st.enabled || st.levels.isEmpty || rating < st.from || rating >= st.to then None
    else
      val goal = rating - st.offset
      val rated = st.levels.zipWithIndex.map { case ((key, target), i) =>
        val r = ladderMeasuredV.get(key).filter(_._2 < st.settledDeviation).fold(target)(_._1.round.toInt)
        (key, r, i)
      }
      rated.minBy((_, r, i) => (math.abs(r - goal), i))._1.some // a tie: the lower step
  /* CM-P021 (lila-fork/docs/reports/CM-P021_MASTER_DESIGN.md): the master level above expert (tbase profile
   * member-master, about 2400, with its opening book). A member's new Quick Pairing game against the AI Player, or an AI
   * substitution for a member, in standard play, plays it when the member's hidden rating for the speed is at least
   * `from`, or always for the `testers` accounts. It replaces the ladder level and the event profile; a rematch keeps it;
   * relief plays member-expert (ladder off) or the top ladder level. Its search is deeper than the other levels': at
   * most `nodes` (the same strength on any server) and `searchMs` per speed, at most the AI's clock / clockDivisor, at
   * least minSearchMs, with `multiPv` lines. Config chessmen.ai-fallback.master; off unless configured. Guests never. */
  case class Master(
      enabled: Boolean = false,
      from: Int = 2200,
      testers: Set[String] = Set.empty,
      multiPv: Int = 4,
      nodes: Map[String, Int] = Master.defaultNodes,
      searchMs: Map[String, Int] = Master.defaultSearchMs,
      clockDivisor: Int = 40,
      minSearchMs: Int = 100,
      // CM-P023: members whose games against master leave master's own AI rating unchanged (their own rating counts)
      aiRatingExcluded: Set[String] = Set.empty,
      // chessmen: M-146, the share of a member's new games and substitutions (rating from `from`, not a tester) that
      // play master; the others play the member's usual level (step or band). Never master twice in a row, and a relief
      // game always plays the level below master. 1 = always master (as before).
      mix: Double = 1.0
  ):
    def applies(userId: String, rating: Int): Boolean = enabled && (rating >= from || testers(userId))
    def mixes(member: Option[String]): Boolean = mix < 1 && member.forall(m => !testers(m.toLowerCase))
    // the chance after a game without master, so that the long-run share is `mix` (p / (1 + p) = mix)
    def mixChance: Double = if mix >= 1 then 1.0 else if mix <= 0 then 0.0 else math.min(1.0, mix / (1 - mix))
    /* (nodes, movetime ms) of one search; clockMs: the AI's clock before the move (None = no clock) */
    def search(speed: String, clockMs: Option[Int]): (Int, Int) =
      val cap = searchMs.getOrElse(speed, 600)
      val byClock = clockMs.fold(cap)(c => c / math.max(1, clockDivisor))
      (nodes.getOrElse(speed, 250000), math.max(minSearchMs, math.min(cap, byClock)))
  // chessmen: M-245, "Perfect defense" in a finish game (tbase profile with perfectDefense; searched like master)
  val FinishDefense = "finish-defense"
  object Master:
    val key = "member-master"
    val defaultNodes = Map("bullet" -> 250000, "blitz" -> 400000, "rapid" -> 600000, "classical" -> 800000)
    val defaultSearchMs = Map("bullet" -> 600, "blitz" -> 900, "rapid" -> 1300, "classical" -> 1600)
  /* CM-P028 (lila-fork/docs/reports/CM-P028_CHARACTER_E4COOL.md): a CHARACTER is a clone of a real player's style and
   * strength (tbase profiles character-<id>-<speed>, with the player's own opening book and style rules). Testers only,
   * started from /ai?character=<id>, at any speed: never in Quick Pairing, matchmaking, substitution or relief. The
   * member's internal rating counts it like any AI game; the character has its own AI rating per speed.
   * Config chessmen.ai-fallback.character.<id> { enabled, testers, strengths { bullet, blitz, rapid, classical } };
   * off unless configured. CM-P040b: the list is the config's ids (no fixed list in code); strengths are the
   * character's Lichess - 300 per speed (from its CL Lab package), a speed without one takes the nearest speed's. */
  case class Character(
      id: String,
      enabled: Boolean = false,
      testers: Set[String] = Set.empty,
      strengths: Map[String, Int] = Map.empty
  ):
    def allows(userId: String): Boolean = enabled && testers(userId)
    def strength(speed: String): Option[Int] =
      (speed :: Character.fallback.getOrElse(speed, Nil)).flatMap(strengths.get).headOption
  object Character:
    val IdRegex = "^[a-z0-9]{2,24}$".r
    def validId(id: String): Boolean = IdRegex.matches(id)
    def ids: List[String] = charactersV.keys.toList.sorted
    def key(id: String, speed: String): String = s"character-$id-$speed"
    // the speed order when a character has no strength for a speed (as CL Lab's install_character.py)
    val fallback: Map[String, List[String]] = Map(
      "classical" -> List("rapid", "blitz", "bullet"),
      "rapid" -> List("blitz", "classical", "bullet"),
      "blitz" -> List("rapid", "bullet", "classical"),
      "bullet" -> List("blitz", "rapid", "classical")
    )
    // the clocks of the test page (minutes, increment): bullet, blitz, rapid and classical
    val clocks: List[(Int, Int)] = List(1 -> 0, 2 -> 1, 3 -> 0, 3 -> 2, 5 -> 0, 5 -> 3, 10 -> 0, 10 -> 5, 15 -> 10, 30 -> 0, 30 -> 20)
    // CM-P028: e4cool's Lichess strengths (CM-P019) mapped Lichess - 300, used when its config names none
    val defaultStrengths: Map[String, Map[String, Int]] =
      Map("e4cool" -> Map("bullet" -> 1200, "blitz" -> 1420, "rapid" -> 1600, "classical" -> 1700))
    val speeds = List("bullet", "blitz", "rapid", "classical")
    // the AI rating seeds of every configured character, per speed
    def seeds: Map[String, Int] =
      charactersV.values.toList.flatMap(c => speeds.flatMap(s => c.strength(s).map(key(c.id, s) -> _))).toMap
  @volatile private var charactersV: Map[String, Character] = Map.empty
  def characters: Map[String, Character] = charactersV
  def setCharacters(cs: List[Character]): Unit = charactersV = cs.map(c => c.id -> c).toMap
  /* the character a member may play now (switch on, tester), None otherwise */
  def characterFor(id: String, userId: String): Option[Character] = charactersV.get(id).filter(_.allows(userId))

  /* chessmen: CM-P047 (lila-fork/docs/reports/CM-P047_REPORT.md): ROAMING characters. In a member's Quick Pairing AI
   * game or AI substitution (standard play, never in relief), a character of `characters` may be the opponent when its
   * own AI rating for the speed (chessmen_ai_rating, else its seed) is within `range` of the member's hidden rating,
   * it has its own strength for that speed (no fallback speed), it is switched on, and the member is not the person
   * behind it (`self`: id -> member numbers). At most `share` x `window` of the member's last `window` AI games
   * (this one included) are character games; within that a character is drawn with probability `share`. lila only
   * picks: the character plays its tbase profile; the game shows the usual anonymous alias.
   * Config chessmen.character.roam { enabled, share, window, range, characters, self }; off unless configured. */
  case class Roam(
      enabled: Boolean = false,
      share: Double = 0.25,
      window: Int = 10,
      range: Int = 150,
      characters: List[String] = Nil,
      self: Map[String, Set[String]] = Map.empty
  ):
    // character games allowed in a window, the new game included
    def maxInWindow: Int = math.floor(share * window + 1e-9).toInt
  @volatile private var roamV = Roam()
  def roam: Roam = roamV
  def setRoam(r: Roam): Unit = roamV = r
  // the characters' own AI ratings ("character-<id>-<speed>" -> rating), kept up to date by lila.round.ChessmenInternalRating
  @volatile private var characterRatingsV: Map[String, Double] = Map.empty
  def characterRatings: Map[String, Double] = characterRatingsV
  def setCharacterRating(key: String, rating: Double): Unit = characterRatingsV = characterRatingsV.updated(key, rating)
  /* the characters a member may meet now at this speed: (id, the character's rating), closest first */
  def roamCandidates(userId: String, speed: String, rating: Int, r: Roam = roamV): List[(String, Int)] =
    if !r.enabled then Nil
    else
      r.characters.distinct
        .flatMap: id =>
          charactersV
            .get(id)
            .filter(c => c.enabled && !r.self.get(id).exists(_(userId)))
            .flatMap(_.strengths.get(speed)) // its own strength for this speed only
            .map(seed => id -> characterRatingsV.get(Character.key(id, speed)).fold(seed)(_.round.toInt))
        .filter((_, cr) => math.abs(cr - rating) <= r.range)
        .sortBy((id, cr) => (math.abs(cr - rating), id))
  /* the share rule: recent = the member's previous AI games, newest first (true = a character game) */
  def roamAllowed(recent: List[Boolean], r: Roam = roamV): Boolean =
    r.enabled && r.window > 0 && recent.take(r.window - 1).count(identity) + 1 <= r.maxInWindow
  /* the pure choice: Some((id, rating)) when this game gets a character */
  def roamPick(
      candidates: List[(String, Int)],
      recent: List[Boolean],
      roll: Double,
      pickRoll: Double,
      r: Roam = roamV
  ): Option[(String, Int)] =
    Option
      .when(candidates.nonEmpty && roamAllowed(recent, r) && roll < r.share)(
        candidates(math.min(candidates.size - 1, (pickRoll * candidates.size).toInt))
      )
  /* a known hidden rating: played, or seeded by chess.men (not lila's default 1500 with the largest deviation) */
  def knownRating(nb: Int, rating: Double, deviation: Double): Boolean =
    nb > 0 || rating != 1500d || deviation < 500d
  /* a member's character for a new Quick Pairing AI game or substitution, None when not (relief, off, rating not
   * known yet, none in range, share used up, not drawn, or a read error) */
  def roamFor(
      repo: lila.core.game.GameRepo,
      user: lila.core.userId.UserId,
      speed: String,
      rating: Option[Int], // None: not known yet (no character for a member chess.men has not seeded)
      reliefLosses: Option[Int]
  )(using Executor): Future[Option[(String, Int)]] =
    val r = roamV
    val candidates =
      rating.filter(_ => reliefLosses.isEmpty).fold(Nil)(roamCandidates(user.value, speed, _, r))
    if candidates.isEmpty then Future.successful(none)
    else
      repo
        .chessmenRecentFinished(user, java.time.Instant.now.minusSeconds(90L * 24 * 3600), 4 * r.window)
        .flatMap: games =>
          Future.traverse(games.filter(g => isCi(g.aiLevel)).take(r.window - 1)): g =>
            personaOf(g.id.value).map(_.exists(_.character.isDefined)).recover { case _: Exception => false }
        .map: recent =>
          val rnd = java.util.concurrent.ThreadLocalRandom.current()
          roamPick(candidates, recent, rnd.nextDouble(), rnd.nextDouble(), r)
        .recover { case _: Exception => none }

  @volatile private var masterV = Master()
  def master: Master = masterV
  def setMaster(m: Master): Unit = masterV = m
  // chessmen: M-146, whether a member's last new game or substitution against the AI played master (in memory: after a
  // restart unknown, which counts as master, so the next game is never master twice in a row)
  private val lastMasterGame = scala.collection.concurrent.TrieMap.empty[String, (Boolean, Long)]
  def lastWasMaster(member: String): Boolean = lastMasterGame.get(member.toLowerCase).forall(_._1)
  private def noteMaster(member: Option[String], played: Boolean): Unit = member.foreach: m =>
    val now = System.currentTimeMillis
    if lastMasterGame.size > 50000 then lastMasterGame.filterInPlace((_, v) => now - v._2 < 7 * 24 * 3600 * 1000L)
    lastMasterGame.put(m.toLowerCase, played -> now)
  /* M-146: does this game play master? `drawn` is a random number in [0, 1) */
  def masterMixKeeps(member: Option[String], relief: Boolean, drawn: Double, m: Master = masterV): Boolean =
    !m.mixes(member) || relief || (!member.exists(lastWasMaster) && drawn < m.mixChance)

  // how a level was chosen: the member's rating, the goal (rating - offset), the level's rating then and its source
  case class LadderBasis(rating: Int, goal: Int, levelRating: Int, source: String) // source: "target" | "measured"
  @volatile private var ladderV = Ladder()
  def ladder: Ladder = ladderV
  def setLadder(l: Ladder): Unit = ladderV = l
  // the levels' own hidden ratings (key -> (rating, deviation)), kept up to date by lila.round.ChessmenInternalRating
  @volatile private var ladderMeasuredV: Map[String, (Double, Double)] = Map.empty
  def ladderMeasured: Map[String, (Double, Double)] = ladderMeasuredV
  def setLadderMeasured(key: String, rating: Double, deviation: Double): Unit =
    ladderMeasuredV = ladderMeasuredV.updated(key, rating -> deviation)
  /* CM-P011 (lila-fork/docs/reports/CM-P011_RELIEF_DESIGN.md): "no 3-loss streak" relief. After `losses` losses in a
   * row (a draw resets the count) in a member's counted games of the last `windowHours`, with no win after them, the
   * member's next AI game (Quick Pairing fallback or substitution, standard play) plays `steps` ladder levels lower
   * (at least L1), or member-beginner when the ladder is off, until the member's first win. Computed from the games
   * each time (nothing stored). Counted: finished games (not aborted, not unstarted) of at least `minPlies` plies.
   * Honest: clock, result and ratings untouched; the AI's rating is not updated in relief games (CM-P004).
   * Config chessmen.ai-fallback.relief; off unless configured; needs persona records. Guests never. */
  case class Relief(enabled: Boolean = false, losses: Int = 2, windowHours: Int = 24, steps: Int = 1, minPlies: Int = 4)
  // losses since the last win; chessmen: CM-P039, chance = a strong player's relief: the level is kept (played = normal)
  // and tbase guarantees planted chances instead
  case class ReliefInfo(losses: Int, normal: String, played: String, chance: Boolean = false)
  @volatile private var reliefV = Relief()
  def relief: Relief = reliefV
  def setRelief(r: Relief): Unit = reliefV = r

  /* chessmen: CM-P039 (lila-fork/docs/reports/CM-P039_PLANTED_CHANCE_DESIGN.md): planted chances. lila sends tbase the
   * chance block (selection.chance) in a member's standard game and runs the searches tbase asks for; tbase decides per
   * level whether and when a chance is planted (its chance.enabled and the profile's chance block). A relief game of a
   * member whose hidden rating for the speed is at least `reliefFrom` keeps the level and gets chances instead of a
   * weaker AI (ReliefInfo.chance). At most `maxRounds` search rounds per AI move. Off unless configured.
   * Config chessmen.ai-fallback.chance { enabled, relief-from, max-rounds, testers }.
   * CM-P051: testers = the members (chess.men numbers) who get chances; empty = every member and guest, as before;
   * with testers, nobody else (no guest either) gets chances or the strong player's relief with chances. */
  case class Chance(enabled: Boolean = false, reliefFrom: Int = 2000, maxRounds: Int = 3, testers: Set[String] = Set.empty):
    def allows(member: Option[String]): Boolean =
      enabled && (testers.isEmpty || member.exists(m => testers(m.toLowerCase)))
  @volatile private var chanceV = Chance()
  def chance: Chance = chanceV
  def setChance(c: Chance): Unit = chanceV = c

  /* chessmen: M-191 (lila-fork/docs/reports/M-191_REPORT.md), easier games per member. The chess.men site decides
   * (its play styles Relaxed / Balanced / Challenge, kept with the live play settings): lila only asks it once per new
   * Quick Pairing game, with the member, the speed, the hidden rating, today's relief state (2 losses in a row, until a
   * win) and the plan records of the member's last games, and plays what it answers: the normal level or one lower.
   * No answer in time (or the switch off): today's rule alone. Plan: why = "normal" | "plan" | "losses"; group and
   * slot = the place in the site's groups of 3 games (0 for a relief game, which stays outside the groups);
   * lower = the game really played a lower level (false when there was none).
   * timeWinCp: a member who loses on time while ahead by at least this much at the AI's last evaluation keeps their
   * hidden rating (and the AI level its rating); 0 = off. Live switches ai.style.enabled and ai.timewin.cp. */
  /* chessmen: M-219, why = "target": the site's win target picked the level itself (pick = a tbase profile key such as
   * member-casual or member-master); relief, the master mix and the play styles' easier game do not apply then */
  case class Plan(style: String, why: String, group: Int, slot: Int, lower: Boolean = false, pick: Option[String] = None):
    def easier: Boolean = why != "normal" && why != "target"
  // chessmen: M-221, resignMembers: the member levels may resign by their tbase rule (live switch ai.resign.members)
  case class Style(enabled: Boolean = false, timeWinCp: Int = 0, resignMembers: Boolean = true)
  @volatile private var styleV = Style()
  def style: Style = styleV
  def setStyle(s: Style): Unit = styleV = s
  // the question to the site: plan records newest first (group, slot, the plan's own easier game), last = the newest
  // counted result (1 win, 0 draw, -1 loss; a game lost on time while winning does not count)
  case class LevelAsk(
      member: String,
      speed: String,
      rating: Option[Int],
      losses: Option[Int],
      last: Option[Int],
      history: List[(Int, Int, Boolean)],
      games: List[LevelGame] = Nil // chessmen: M-219
  )
  /* chessmen: M-219, a recent counted result against the AI (new game or rematch, last 30 days, newest first): speed,
   * result (1 win, 0 draw, -1 loss; lost on time while clearly ahead = 1), the profile key played, end (epoch s) */
  case class LevelGame(speed: String, result: Int, key: String, at: Long)
  @volatile private var levelAsker: Option[LevelAsk => Future[Option[Plan]]] = None
  def setLevelAsker(f: LevelAsk => Future[Option[Plan]]): Unit = levelAsker = f.some

  /* chessmen: M-398, the guest win target (part A). The chess.men site keeps the rule (target %, credit, levels from
   * Rookie up) and answers the level and the guest's new state (an opaque JSON text); lila keeps that state under the
   * guest key (GuestStore, fishnet module) with the guest's games not counted yet. No answer = today's guest level. */
  case class GuestAnswer(pick: String, state: String)
  @volatile private var guestAsker: Option[(String, String, List[LevelGame]) => Future[Option[GuestAnswer]]] = None
  def setGuestAsker(f: (String, String, List[LevelGame]) => Future[Option[GuestAnswer]]): Unit = guestAsker = f.some
  def askGuest(speed: String, state: String, games: List[LevelGame]): Future[Option[GuestAnswer]] =
    guestAsker.fold(Future.successful(none[GuestAnswer]))(_(speed, state, games))
  trait GuestStore:
    def level(key: String, speed: String): Future[Option[String]]
    def started(key: String, gameId: String): Future[Unit]
    def guestOf(gameId: String): Future[Option[String]] // chessmen: M-420, the guest key of a guest's game (rematch)
  @volatile private var guestStoreV: Option[GuestStore] = None
  def setGuestStore(s: GuestStore): Unit = guestStoreV = s.some
  def guestLevel(key: String, speed: String)(using Executor): Future[Option[String]] =
    guestStoreV.fold(Future.successful(none[String]))(_.level(key, speed).recover { case _: Exception => none })
  def guestStarted(key: String, gameId: String)(using Executor): Funit =
    guestStoreV.fold(Future.unit)(_.started(key, gameId).recover { case _: Exception => () })
  // the lobby's search socket (sri) -> guest key, from the hook request (the game starts later, without a request)
  private val guestSris = scala.collection.concurrent.TrieMap.empty[String, (String, Long)]
  def rememberGuest(sri: String, key: String): Unit =
    val now = System.currentTimeMillis
    if guestSris.size > 20000 then guestSris.filterInPlace((_, v) => now - v._2 < 3600 * 1000)
    guestSris.put(sri, key -> now)
  def guestOfSri(sri: String): Option[String] = guestSris.get(sri).map(_._1)

  /* chessmen: M-420 (lila-fork/docs/reports/M-420_REPORT.md), the welcome AI for visitors ("the elegant win"): the
   * chess.men site's guest rule answers this key as the guest's level until the guest has won a game (switch
   * ai.guest.target on the site); tbase's profile of that name plays it and may resign (diagnostics.welcome.resign). */
  object Welcome:
    val key = "member-welcome"

  /* chessmen: M-420, a guest's rematch in the guest rule: the site's level for the guest again (the previous game is
   * finished, so it counts), and the rematch is the guest's next game. None: not a guest game, or no answer. */
  def guestRematch(previous: String, gameId: String, speed: String)(using Executor): Future[Option[String]] =
    guestStoreV.fold(Future.successful(none[String])): s =>
      s.guestOf(previous)
        .flatMap:
          case Some(key) =>
            for
              pick <- guestLevel(key, speed)
              _ <- guestStarted(key, gameId)
            yield pick
          case None => Future.successful(none[String])
        .recover { case _: Exception => none }

  /* the AI's last evaluation (centipawns from the AI's side) per running game, for the time-loss rule; in memory
   * (a restart forgets it: the game then counts as before) */
  private val aiEvals = scala.collection.concurrent.TrieMap.empty[String, (Int, Long)]
  def noteAiEval(gameId: String, cp: Int): Unit =
    val now = System.currentTimeMillis
    if aiEvals.size > 5000 then aiEvals.filterInPlace((_, v) => now - v._2 < 6 * 3600 * 1000)
    aiEvals.put(gameId, cp -> now)
  def takeAiEval(gameId: String): Option[Int] = aiEvals.remove(gameId).map(_._1)
  def markTimeWin(gameId: String)(using Executor): Funit =
    personaStore.fold(Future.unit)(_.markTimeWin(gameId).recover { case _: Exception => () })

  /* a member's new Quick Pairing game: (today's relief losses, the site's plan); never fails, no answer = no plan */
  def levelFor(
      repo: lila.core.game.GameRepo,
      user: lila.core.userId.UserId,
      speed: String,
      rating: Option[Int]
  )(using Executor): Future[(Option[Int], Option[Plan])] =
    val r = reliefV
    val st = styleV
    if !r.enabled && !st.enabled then Future.successful(none -> none)
    else
      val now = java.time.Instant.now
      repo
        .chessmenRecentFinished(user, now.minusSeconds(30 * 24 * 3600L), 30) // chessmen: M-219, 30 days (was 7)
        .flatMap: gs =>
          Future.traverse(gs): g =>
            if g.aiLevel.exists(is) then personaOf(g.id.value).map(g -> _).recover { case _: Exception => g -> none }
            else Future.successful(g -> none)
        .flatMap: games =>
          val counted = games.filterNot(_._2.exists(_.timeWin)) // lost on time while winning: not a loss
          val since = now.minusSeconds(r.windowHours * 3600L)
          val losses =
            reliefLosses(counted.filter(_._1.createdAt.isAfter(since)).flatMap((g, _) => reliefOutcome(g, user, r)), r)
          levelAsker.filter(_ => st.enabled) match
            case None => Future.successful(losses -> none)
            case Some(ask) =>
              val history = games
                .flatMap(_._2)
                .filter(_.origin == "new-game")
                .flatMap(_.plan)
                .filter(_.group > 0)
                .take(3)
                .map(p => (p.group, p.slot, p.why == "plan"))
              val last = games.headOption.flatMap((g, p) => if p.exists(_.timeWin) then none else reliefOutcome(g, user, r))
              // chessmen: M-219, the results for the site's win target
              val results = games.flatMap: (g, p) =>
                // M-220: play links and characters do not count
                p.filter(x =>
                  (x.origin == "new-game" || x.origin == "rematch") && x.playLink.isEmpty && x.character.isEmpty
                )
                  .flatMap: x =>
                    (if x.timeWin then 1.some else reliefOutcome(g, user, r))
                      .map(res => LevelGame(x.speed, res, x.difficulty, g.movedAt.getEpochSecond))
              ask(LevelAsk(user.value, speed, rating, losses, last, history, results))
                .map(plan => losses -> plan)
                .recover { case _: Exception => losses -> none }
        .recover { case _: Exception => none -> none }

  /* a counted game's result for the member: 1 win, 0 draw, -1 loss; None = not counted */
  def reliefOutcome(g: lila.core.game.Game, user: lila.core.userId.UserId, r: Relief = reliefV): Option[Int] =
    import _root_.chess.Status
    g.player(user)
      .filter(_ =>
        g.finished && g.status != Status.NoStart && g.status != Status.UnknownFinish && g.playedPlies.value >= r.minPlies
      )
      .map(p => g.winnerColor.fold(0)(w => if w == p.color then 1 else -1))

  /* the member's counted results of the window, newest first -> Some(losses since the last win) when relief is on */
  def reliefLosses(newestFirst: List[Int], r: Relief = reliefV): Option[Int] =
    val sinceWin = newestFirst.takeWhile(_ != 1)
    val (_, triggered) = sinceWin.reverse.foldLeft(0 -> false):
      case ((run, true), _) => run -> true
      case ((run, false), o) => if o == -1 then (run + 1, run + 1 >= r.losses) else (0, false)
    Option.when(r.enabled && triggered)(sinceWin.count(_ == -1))

  /* the relief state of a member now, from their recent games (None: no relief, relief off, or a read error) */
  def reliefFor(repo: lila.core.game.GameRepo, user: lila.core.userId.UserId)(using Executor): Future[Option[Int]] =
    val r = reliefV
    if !r.enabled then Future.successful(none)
    else
      repo
        .chessmenRecentFinished(user, java.time.Instant.now.minusSeconds(r.windowHours * 3600L), 30)
        .map(gs => reliefLosses(gs.flatMap(reliefOutcome(_, user, r)), r))
        .recover { case _: Exception => none }

  def ladderPick(rating: Int, l: Ladder = ladderV): Option[(Int, LadderBasis)] =
    if !l.enabled || l.targets.isEmpty then None
    else
      val goal = rating - l.offset
      val levels = l.targets.zipWithIndex.map: (target, i) =>
        val n = i + 1
        ladderMeasuredV.get(Ladder.key(n)).filter(_._2 < l.settledDeviation) match
          case Some((r, _)) => (n, r.round.toInt, "measured")
          case None => (n, target, "target")
      val (n, lr, source) = levels.minBy((n, lr, _) => (math.abs(lr - goal), n)) // a tie: the lower level
      Some(n -> LadderBasis(rating, goal, lr, source))

  @volatile private var personaSettingsV = PersonaSettings()
  def personaSettings: PersonaSettings = personaSettingsV
  def setPersonaSettings(s: PersonaSettings): Unit = personaSettingsV = s

  @volatile private var personaStore: Option[PersonaStore] = None
  def setPersonaStore(s: PersonaStore): Unit = personaStore = s.some
  // CM-P004: the internal rating reads the persona (difficulty key, origin, strategy) when an AI game ends
  def personaOf(gameId: String): Future[Option[Persona]] =
    personaStore.fold(Future.successful(none[Persona]))(_.get(gameId))

  /* CM-P004: games the AI resigned for a technical failure (set by lila.fishnet.ChessmenAiPlayer), so the
   * internal rating does not count them. Cleared when the AI player sees the game end; old entries expire. */
  private val technicalEnds = scala.collection.concurrent.TrieMap.empty[String, Long]
  def markTechnical(gameId: String): Unit =
    val now = System.currentTimeMillis
    technicalEnds.filterInPlace((_, at) => now - at < 3600 * 1000)
    technicalEnds.put(gameId, now)
  def isTechnical(gameId: String): Boolean = technicalEnds.contains(gameId)
  def clearTechnical(gameId: String): Unit = technicalEnds.remove(gameId)

  @volatile private var capabilitiesV: Option[Capabilities] = None
  def capabilities: Option[Capabilities] = capabilitiesV
  def setCapabilities(c: Capabilities): Unit = capabilitiesV = c.some

  def strengthBand(rating: Int): Int = current.profileForRating(rating)

  /* the first ply at which the AI is to move, from the ply the game (or continuation) starts at */
  def firstAiPly(startPly: Int, aiWhite: Boolean): Int =
    if (startPly % 2 == 0) == aiWhite then startPly else startPly + 1

  /* A new persona for a new AI game or an AI substitution: the strength and thinking personality are in `level`
   * (drawn by the caller as before), the playing personality is drawn here from the mix of the strength profile, the
   * strategy is standard, the algorithm the weighted selector, the settings version tbase's current one. Never fails
   * the game: a store error is logged and the game plays the baseline. */
  def newPersona(
      gameId: String,
      level: Int,
      aiWhite: Boolean,
      origin: String,
      from: Option[String],
      startPly: Int,
      opponentBand: Option[Int],
      clock: Option[_root_.chess.Clock.Config],
      strategy: String = Persona.baselineStrategy,
      startFen: Option[String] = None,
      opponentRating: Option[Int] = None,
      reliefLosses: Option[Int] = None, // CM-P011: the member's losses since the last win when relief is on (caller)
      master: Boolean = false, // CM-P021: the caller found the member plays the master level (Master.applies)
      character: Option[String] = None, // CM-P028: a tester's character game (the caller checked characterFor)
      assignment: Option[String] = None, // CM-P037: the attempt ticket of a coach's assignment game
      fixedBook: Option[String] = None, // CM-P037: the assignment's opening-book persona (A-F), else drawn
      pinned: Boolean = false, // CM-P037: the coach fixed the level: no ladder pick
      steer: List[String] = Nil, // CM-P037 A4: the thematic opening's line
      roam: Boolean = false, // CM-P047: `character` was picked by roamFor (also allowed in a substitution)
      theme: Option[String] = None, // CM-P049 T1: the site's theme id (an assignment game from Practice)
      down: Int = 0, // CM-P049 T1: levels below the usual one (ladder level - down; master: the top ladder level)
      counted: Boolean = true, // CM-P049 correction: false = unrated (not in the internal rating)
      member: Option[String] = None, // CM-P051: the member (user id), for the chance testers in relief
      playLink: Option[String] = None, // chessmen: M-165, the chess.men play link's short name
      plan: Option[Plan] = None, // chessmen: M-191, the site's level plan (Quick Pairing): "plan" = one level lower
      profileKey: Option[String] = None, // chessmen: M-245, a finish game's own tbase profile (FinishDefense)
      guest: Boolean = false // chessmen: M-398, a guest's Quick Pairing game with the guest win target's pick
  )(using Executor): Funit =
    val s = personaSettings
    if !s.enabled || !is(level) then Future.unit
    else
      val roll = java.util.concurrent.ThreadLocalRandom.current().nextDouble()
      // CM-P028: a character only in a member's new game in standard play; it replaces master, ladder and event
      // CM-P047: a roaming character also in a substitution
      // chessmen: M-272, a coach's assignment game with a fixed character (e.g. rookie), the coach's choice
      val ch = character.filter(_ =>
        (origin == "new-game" || (roam && origin == "substitution") || (origin == "assignment" && pinned)) &&
          strategy == Persona.baselineStrategy && startFen.isEmpty &&
          opponentBand.exists(b => b >= 1 && b <= 5)
      )
      // CM-P021: the master level, only for a member's new game or substitution in standard play
      // (CM-P037: or a coach's assignment game)
      // chessmen: M-219, the site's win target picked the level (a member's standard Quick Pairing game, no character)
      val target = plan
        .flatMap(_.pick)
        .filter(_ =>
          origin == "new-game" && ch.isEmpty && strategy == Persona.baselineStrategy && startFen.isEmpty &&
            (opponentBand.exists(b => b >= 1 && b <= 5) || guest) // M-398: a guest has no band
        )
      val memberGame = origin == "new-game" || origin == "substitution" || origin == "assignment"
      val masterLevel = ch.isEmpty && target.fold(master)(_ == Master.key) && memberGame &&
        strategy == Persona.baselineStrategy && startFen.isEmpty && opponentBand.exists(b => b >= 1 && b <= 5)
      // chessmen: M-146, the master mix (new games and substitutions only; relief always goes through master to the
      // level below it)
      val mixGame = masterLevel && target.isEmpty && origin != "assignment" && masterV.mixes(member)
      // chessmen: M-191, the plan's easier game goes one level lower like relief (even with relief switched off)
      val planEasier = plan.exists(_.why == "plan") && origin == "new-game"
      val reliefNow = if planEasier then reliefV.copy(enabled = true) else reliefV
      val mixRelief = mixGame && reliefNow.enabled && reliefLosses.isDefined
      val usualMaster = masterLevel && (!mixGame ||
        masterMixKeeps(member, mixRelief, java.util.concurrent.ThreadLocalRandom.current().nextDouble()))
      // CM-P049 T1: one level easier: master gives way to the top ladder level, a ladder level to the one below
      val easier = if origin == "assignment" && !pinned then math.max(0, math.min(1, down)) else 0
      val isMaster = usualMaster && easier == 0
      // CM-P006: a member's new game or substitution in standard play gets a ladder level from their hidden rating
      val usualPick = opponentRating
        .filter(_ => !usualMaster && ch.isEmpty && !pinned && target.isEmpty)
        .filter(_ =>
          memberGame && strategy == Persona.baselineStrategy &&
            startFen.isEmpty && opponentBand.exists(b => b >= 1 && b <= 5)
        )
        .flatMap(ladderPick(_))
      // chessmen: M-140, a rating step replaces the ladder level for members in the steps' range
      val usualStep = opponentRating
        .filter(_ =>
          !usualMaster && ch.isEmpty && !pinned && memberGame && strategy == Persona.baselineStrategy &&
            startFen.isEmpty && opponentBand.exists(b => b >= 1 && b <= 5)
        )
        .flatMap(stepPick(_))
      // M-219: the target's level plays as a step (its key is the difficulty); master as master
      val step = target.fold(usualStep.map(k => if easier > 0 then stepsV.below(k).getOrElse(k) else k))(k =>
        Option.when(k != Master.key)(k)
      )
      val picked =
        if easier == 0 then usualPick
        else if usualMaster then
          Option
            .when(ladderV.enabled && ladderV.targets.nonEmpty)(ladderV.targets.size)
            .map(n => n -> LadderBasis(opponentRating.getOrElse(0), opponentRating.getOrElse(0), ladderV.targets.last, "below-master"))
        else usualPick.map((n, b) => math.max(1, n - easier) -> b)
      val persona =
        withRelief(
          Persona(
            gameId = gameId,
            level = level,
            aiColor = if aiWhite then "white" else "black",
            playing = s.drawPlaying(level % 10, roll),
            strategy = strategy,
            algorithm = Persona.baselineAlgorithm,
            configVersion = capabilities.map(_.configVersion).filter(_.nonEmpty),
            origin = origin,
            from = from,
            firstAiPly = firstAiPly(startPly, aiWhite),
            opponentBand = opponentBand.filter(b => b >= 1 && b <= 5),
            startFen = startFen,
            timeControl = clock.map(_.show),
            speed = clock.fold("rapid")(speedOf),
            // TASK #035: only a member's new Quick Pairing game in standard play (never guests, substitutions, queen odds)
            event = eventNow.filter(_ =>
              !isMaster && ch.isEmpty && origin == "new-game" && strategy == Persona.baselineStrategy && startFen.isEmpty &&
                opponentBand.exists(b => b >= 1 && b <= 5)
          ),
          opponentRating = opponentRating.filter(_ => s.logRating),
          ladder = if step.isDefined then None else picked.map(_._1),
          ladderBasis = if step.isDefined then None else picked.map(_._2),
          step = step,
          master = isMaster,
          // CM-P028: a character plays its own book (tbase profile), no persona letter
          book = Persona.bookFor(
            strategy == Persona.baselineStrategy && startFen.isEmpty && ch.isEmpty,
            fixedBook.filter(Persona.books.contains), // CM-P037: the coach's choice, else drawn
            java.util.concurrent.ThreadLocalRandom.current().nextDouble()
          ),
          character = ch,
          roam = roam && ch.isDefined, // CM-P047
          theme = theme.filter(_ => origin == "assignment"), // CM-P049 T1
          easier = easier,
          counted = counted,
          assignment = assignment.filter(_ => origin == "assignment"), // CM-P037
          steer = steer.filter(_ => origin == "assignment" && startFen.isEmpty).take(40), // CM-P037 A4
          playLink = playLink // chessmen: M-165
          ),
          if target.isDefined then none // M-219: no relief on the target's level
          else if planEasier then reliefLosses.orElse(0.some)
          else reliefLosses,
          if step.isDefined then None else picked.map(_._1),
          r = reliefNow,
          rating = opponentRating,
          member = member,
          // M-146: in the mix, 2 losses always give the level below master; M-191: a plan's easier game too
          noChance = mixGame || planEasier
        ) match
          // chessmen: M-191, the plan is kept only on a member's standard Quick Pairing game (not a character)
          case p0 =>
            p0.copy(plan = plan
              .filter(_ =>
                origin == "new-game" && p0.character.isEmpty && strategy == Persona.baselineStrategy &&
                  startFen.isEmpty && (p0.opponentBand.isDefined || guest) // M-398
              )
              .map(_.copy(lower = p0.relief.exists(r => r.played != r.normal))))
      if origin == "new-game" || origin == "substitution" then noteMaster(member, persona.difficulty == Master.key)
      // chessmen: M-245, only a finish game plays a profile of its own (its step is the difficulty tbase gets)
      save(profileKey.filter(_ => origin == "finish").fold(persona)(k => persona.copy(step = k.some)))

  /* CM-P011b: without the ladder, relief plays one band lower: expert -> advanced -> intermediate -> casual ->
   * member-easy (a tbase profile between member-beginner and member-casual); beginner stays member-beginner */
  def reliefBand(level: Int): String = (level % 10) match
    case 1 => "member-beginner"
    case 2 => "member-easy"
    case p => "member-" + profiles(p - 2)

  /* CM-P011: a member's new game or substitution in standard play, while relief is on for them */
  def withRelief(
      p: Persona,
      losses: Option[Int],
      normalLevel: Option[Int],
      r: Relief = reliefV,
      rating: Option[Int] = None, // CM-P039: the member's hidden rating for the speed
      c: Chance = chanceV,
      member: Option[String] = None, // CM-P051: the member, for the chance testers
      noChance: Boolean = false // chessmen: M-146, the master mix: relief plays the level below, no chances
  ): Persona =
    val eligible = r.enabled && p.character.isEmpty && (p.origin == "new-game" || p.origin == "substitution") &&
      p.strategy == Persona.baselineStrategy && p.startFen.isEmpty && p.opponentBand.isDefined
    losses.filter(_ => eligible).fold(p): n =>
      // CM-P021: from master one step down is expert (ladder off) or the top ladder level
      val played =
        if p.master then (if ladderV.enabled && ladderV.targets.nonEmpty then Ladder.key(ladderV.targets.size) else "member-expert")
        else
          p.step.fold(normalLevel.fold(reliefBand(p.level))(l => Ladder.key(math.max(1, l - r.steps)))): k =>
            stepsV.below(k).getOrElse(reliefBand(p.level)) // chessmen: M-140, one step down
      // CM-P039: a strong player keeps the level; tbase plants chances instead
      if !noChance && c.allows(member) && rating.exists(_ >= c.reliefFrom) then
        p.copy(relief = ReliefInfo(n, p.normalDifficulty, p.normalDifficulty, chance = true).some)
      else p.copy(relief = ReliefInfo(n, p.normalDifficulty, played).some)

  /* A rematch keeps the previous AI: same strength and thinking personality (aiLevel, copied by the rematch as
   * before), same playing personality, strategy, algorithm and settings version, same opponent band. Its game memory
   * starts empty (a new game id). A previous game without a record (before phase 2) gives the baseline. */
  def rematchPersona(
      previous: String,
      gameId: String,
      level: Int,
      aiWhite: Boolean,
      startPly: Int,
      clock: Option[_root_.chess.Clock.Config],
      startFen: Option[String] = None, // a new start position (queen odds: the AI changed colour)
      memberWon: Boolean = false // CM-P011: the member won the previous game (a win ends relief)
  )(using Executor): Funit =
    if !personaSettings.enabled || !is(level) then Future.unit
    else
      personaStore
        .fold(Future.successful(none[Persona]))(_.get(previous))
        .recover { case _: Exception => none }
        // chessmen: M-420, a guest's game in the guest rule (the site's pick, no band): the site's level again
        .flatMap: prev =>
          val guestGame = startFen.isEmpty &&
            prev.exists(p => p.plan.exists(_.why == "target") && p.opponentBand.isEmpty && p.startFen.isEmpty)
          if guestGame then guestRematch(previous, gameId, clock.fold("rapid")(speedOf)).map(prev -> _)
          else Future.successful(prev -> none[String])
        .flatMap: (prev, guestPick) =>
          save:
            Persona(
              gameId = gameId,
              level = level,
              aiColor = if aiWhite then "white" else "black",
              playing = prev.fold(Persona.baselinePlaying)(_.playing),
              strategy = prev.fold(Persona.baselineStrategy)(_.strategy),
              algorithm = prev.fold(Persona.baselineAlgorithm)(_.algorithm),
              configVersion = prev.flatMap(_.configVersion).orElse(capabilities.map(_.configVersion).filter(_.nonEmpty)),
              origin = "rematch",
              from = previous.some,
              firstAiPly = firstAiPly(startPly, aiWhite),
              opponentBand = prev.flatMap(_.opponentBand),
              // queen odds: the AI changed colour, so its start position is the other queen-odds one
              startFen = startFen.orElse(
                prev
                  .flatMap(_.startFen)
                  .map(f => if queenOdds.aiWhiteOf(f).isDefined then queenOdds.fenFor(aiWhite) else f)
              ),
              timeControl = clock.map(_.show),
              speed = clock.fold("rapid")(speedOf),
              rematchDepth = prev.fold(1)(_.rematchDepth + 1),
              // TASK #035: a rematch started during the event, of a member's standard game that was not a substitution
              event = eventNow.filter(_ =>
                prev.exists(p =>
                  p.strategy == Persona.baselineStrategy && p.startFen.isEmpty && p.origin != "substitution" &&
                    p.opponentBand.isDefined && p.character.isEmpty
                )
              ),
              // CM-P003: AI games are casual, so the rating is still the one the previous game started with
              opponentRating = prev.flatMap(_.opponentRating).filter(_ => personaSettings.logRating),
              // CM-P006: a rematch keeps the level (as it keeps the strength)
              ladder = prev.flatMap(_.ladder),
              ladderBasis = prev.flatMap(_.ladderBasis),
              // chessmen: M-140, a rematch keeps the step; M-420: a guest's rematch takes the site's new level
              step = guestPick.fold(prev.flatMap(_.step))(k => Option.when(k != Master.key)(k)),
              // CM-P011: a rematch after a relief loss or draw stays relief; after the member's win it is a normal game
              // chessmen: M-191, a planned game's rematch keeps its level (and its plan record, for the statistics)
              relief = prev.flatMap(_.relief).filter(_ => prev.exists(_.plan.isDefined) || (reliefV.enabled && !memberWon)),
              plan = prev.flatMap(_.plan).map(p => guestPick.fold(p)(k => p.copy(pick = k.some))),
              // CM-P021: a rematch keeps the master level (as it keeps the strength)
              master = prev.exists(_.master),
              // chessmen: CM-P022, a rematch keeps the opening-book persona (standard play only)
              book = Persona.bookFor(
                startFen.isEmpty && prev.forall(p =>
                  p.strategy == Persona.baselineStrategy && p.startFen.isEmpty && p.character.isEmpty
                ),
                prev.flatMap(_.book),
                java.util.concurrent.ThreadLocalRandom.current().nextDouble()
              ),
              // CM-P028: a rematch keeps the character (its tbase profile follows the rematch's speed)
              character = prev.flatMap(_.character),
              roam = prev.exists(p => p.roam && p.character.isDefined) // CM-P047: the rematch of a roaming game
            )

  /* TASK #027 (lila-fork/docs/QUEEN_ODDS.md): queen odds against the AI Player on /queen-odds (dev only). The
   * computer always starts without its queen; White moves first. tbase plays the queenOdds@1 strategy (CI-QO). */
  object queenOdds:
    val strategy = "queenOdds@1"
    val aiWhiteFen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNB1KBNR w KQkq - 0 1"
    val aiBlackFen = "rnb1kbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
    def fenFor(aiWhite: Boolean): String = if aiWhite then aiWhiteFen else aiBlackFen
    private def board(fen: String) = fen.trim.takeWhile(_ != ' ')
    // the AI's colour when the FEN is a queen-odds start, None otherwise
    def aiWhiteOf(fen: String): Option[Boolean] =
      if board(fen) == board(aiWhiteFen) then true.some
      else if board(fen) == board(aiBlackFen) then false.some
      else none
    val level = 125 // expert strength, normal thinking (chessmenAi.level(5, 2))
    val clocks = Vector((2, 1), (5, 3), (10, 5))

  /* the store logs what it kept and any failure (lila.log is not available in core) */
  private def save(p: Persona)(using Executor): Funit =
    personaStore.fold(Future.unit)(_.create(p).map(_ => ()).recover { case _: Exception => () })

  @volatile private var capacity: () => Boolean = () => false
  def setCapacity(f: () => Boolean): Unit = capacity = f
  def canStartGame: Boolean = current.enabled && capacity()

  // lila's speed limits on the estimated game time (limit + 40 x increment)
  def speedOf(clock: _root_.chess.Clock.Config): String =
    val t = clock.estimateTotalSeconds
    if t < 180 then "bullet" else if t < 480 then "blitz" else if t < 1500 then "rapid" else "classical"
