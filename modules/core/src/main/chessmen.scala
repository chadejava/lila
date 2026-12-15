package lila.core

/* chessmen: anonymous playground.
 *
 * Players never see each other's account, title or rating. They are shown as a random
 * alias per game ("Quiet Falcon" vs "Bold Comet"), computed from the player's per-game id
 * with a server secret (HMAC): nothing is stored, a player keeps the same alias everywhere in
 * that game, white and black never get the same alias, and without the secret an alias reveals
 * nothing (the per-game id is part of the player's private game link, so it must not be guessable).
 *
 * Config, loaded at startup by lila.web.Chessmen:
 *   chessmen.anonymous     on/off, default true
 *   chessmen.alias-secret  keeps aliases stable across restarts (random per boot if missing)
 * Plan and decisions: docs/PRIVACY_PLAN.md and docs/DECISIONS.md in the lila-fork notes.
 */
object chessmen:

  @volatile private var on = true
  @volatile private var mac: javax.crypto.Mac = newMac(java.util.UUID.randomUUID.toString)

  def anonymous: Boolean = on
  def setAnonymous(value: Boolean): Unit = on = value

  /* A game where a player picks the opponent (challenges by link, QR code, name, API, open challenges,
   * bulk pairing, rematches) is always casual: only games paired automatically change ratings
   * (TASK #005 phase 2a). Config chessmen.casual-challenges, default true. */
  @volatile private var casualPicked = true
  def casualChallenges: Boolean = casualPicked
  def setCasualChallenges(value: Boolean): Unit = casualPicked = value
  def pickedOpponent(rated: _root_.chess.Rated): _root_.chess.Rated =
    if casualPicked then _root_.chess.Rated.No else rated
  def setAliasSecret(secret: String): Unit = mac = newMac(secret)

  /* Server-side game analysis (fishnet) is off for the MVP (TASK #019): no request is queued, from the
   * button, studies or automatic triggers; browser analysis is unaffected. Config chessmen.server-analysis,
   * default false. Later: an entitlement check per user can replace this switch (Analyser.allowed). */
  /* chess.men texts for modules that cannot reach lila.web.ChessmenText (set in Chessmen.load):
   * (language, key) => text */
  @volatile private var textOf: (String, String) => String = (_, key) => key
  def text(language: String, key: String): String = textOf(language, key)
  def setText(f: (String, String) => String): Unit = textOf = f

  @volatile private var serverAnalysisOn = false
  def serverAnalysis: Boolean = serverAnalysisOn
  def setServerAnalysis(value: Boolean): Unit = serverAnalysisOn = value

  private def newMac(secret: String) =
    val m = javax.crypto.Mac.getInstance("HmacSHA256")
    m.init(javax.crypto.spec.SecretKeySpec(secret.getBytes("UTF-8"), "HmacSHA256"))
    m

  private val adjectives = Vector(
    "Quiet", "Blue", "Bold", "Brave", "Calm", "Clever", "Swift", "Silent", "Bright", "Gentle", "Lucky",
    "Noble", "Proud", "Rapid", "Sharp", "Steady", "Wise", "Witty", "Golden", "Silver", "Crimson", "Amber",
    "Jade", "Ivory", "Scarlet", "Violet", "Azure", "Misty", "Sunny", "Stormy", "Frosty", "Wild", "Happy",
    "Jolly", "Daring", "Eager", "Fearless", "Humble", "Keen", "Lively", "Merry", "Nimble", "Patient",
    "Royal", "Shy", "Sly", "Smooth", "Sturdy", "Tidy", "Vivid", "Warm", "Zesty", "Cosmic", "Lunar", "Solar",
    "Arctic", "Coral", "Copper", "Velvet", "Hidden", "Secret", "Mellow", "Polar", "Rustic"
  )

  // separate nouns for white and black: the two aliases of a game can never be equal
  private val whiteNouns = Vector(
    "Falcon", "Fox", "Owl", "Wolf", "Bear", "Hawk", "Lynx", "Otter", "Panda", "Tiger", "Eagle", "Raven",
    "Heron", "Badger", "Beaver", "Bison", "Crane", "Dolphin", "Gecko", "Hare", "Ibex", "Jaguar", "Koala",
    "Lemur", "Lion", "Llama", "Moose", "Orca", "Panther", "Pelican", "Puma", "Robin"
  )
  private val blackNouns = Vector(
    "Comet", "Meteor", "Glacier", "River", "Canyon", "Maple", "Cedar", "Willow", "Thunder", "Breeze",
    "Ember", "Harbor", "Summit", "Rook", "Knight", "Bishop", "Castle", "Lantern", "Anchor", "Compass",
    "Beacon", "Boulder", "Cascade", "Cloud", "Crystal", "Desert", "Forest", "Island", "Meadow", "Ocean",
    "Prairie", "Valley"
  )

  /* Alias of a player in a game. `playerId` is the per-game player id (GamePlayerId). */
  def alias(playerId: String, white: Boolean): String =
    val h = synchronized(mac.doFinal(playerId.getBytes("UTF-8")))
    val a = ((h(0) & 0xff) << 8 | (h(1) & 0xff)) % adjectives.size
    val nouns = if white then whiteNouns else blackNouns
    val n = ((h(2) & 0xff) << 8 | (h(3) & 0xff)) % nouns.size
    s"${adjectives(a)} ${nouns(n)}"
