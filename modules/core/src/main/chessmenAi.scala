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
  def label(level: Int): String = s"AI Player · ${profileOf(level).capitalize}"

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

  @volatile private var capacity: () => Boolean = () => false
  def setCapacity(f: () => Boolean): Unit = capacity = f
  def canStartGame: Boolean = current.enabled && capacity()

  // lila's speed limits on the estimated game time (limit + 40 x increment)
  def speedOf(clock: _root_.chess.Clock.Config): String =
    val t = clock.estimateTotalSeconds
    if t < 180 then "bullet" else if t < 480 then "blitz" else if t < 1500 then "rapid" else "classical"
