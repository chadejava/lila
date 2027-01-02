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

  /* M-139: the language chosen on the chess.men site, a cookie on .chess.men ("en" or "id"): cm_lang in
   * production, cm_lang_dev elsewhere (set by lila.web.Chessmen from chessmen.env). LangPicker puts it first. */
  @volatile private var langCookieName = "cm_lang"
  /* M-293: in a text people read the name is chess\u00b7men (middle dot); addresses keep the period */
  private val nameWithPeriod = """(?<![\w@./:-])([Cc])hess\.men(?![\w/-]|\.\w)""".r
  def nameInText(s: String): String =
    if on then nameWithPeriod.replaceAllIn(s, m => s"${m.group(1)}hess\u00b7men") else s

  def langCookie: String = langCookieName
  def setLangCookie(name: String): Unit = langCookieName = name

  /* chessmen: M-398, a guest's id for the guest win target: a cookie on .chess.men (cm_visitor in production,
   * cm_visitor_dev elsewhere; M-420: not cm_guest, the puzzle guest profile's cookie) = a random id "." its HMAC. Nothing else is in the cookie: the guest's results are stored
   * under guestKey(id), a second HMAC, so the cookie cannot be read or changed. */
  @volatile private var guestCookieName = "cm_visitor"
  def guestCookie: String = guestCookieName
  def setGuestCookie(name: String): Unit = guestCookieName = name
  private def guestHmac(text: String): Array[Byte] = synchronized(mac.doFinal(text.getBytes("UTF-8")))
  private def b64url(b: Array[Byte]) = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(b)
  private def guestSig(id: String) = b64url(guestHmac("guest-cookie:" + id).take(16))
  def newGuestCookie: String =
    val b = new Array[Byte](16)
    java.security.SecureRandom().nextBytes(b)
    val id = b64url(b)
    s"$id.${guestSig(id)}"
  // the id of a valid cookie value, None when missing, changed or made elsewhere
  def guestIdOf(cookie: String): Option[String] = cookie.split('.') match
    case Array(id, sig) if id.length == 22 && java.security.MessageDigest.isEqual(sig.getBytes, guestSig(id).getBytes) =>
      id.some
    case _ => none
  def guestKey(id: String): String = guestHmac("guest-key:" + id).map("%02x".format(_)).mkString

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

  /* CM-P051: drain mode for a safe restart. While on, no new game starts (Quick Pairing, AI, friend, rematch,
   * assignments: HttpFilter, PoolActor, Rematcher); running games go on, and every page shows a short note
   * (key drain.note). The switch is a flag file (config chessmen.drain.file), so the update scripts and the admin
   * page (/chessmen/drain) share it and it outlives a restart: the scripts remove it once lila is back. Without
   * the config the admin page keeps it in memory. The file is looked at once per 2 seconds at most. */
  object drain:
    @volatile private var file: Option[java.nio.file.Path] = None
    @volatile private var manual = false
    @volatile private var fileOn = false
    @volatile private var checkedAt = 0L

    def setFile(path: Option[String]): Unit =
      file = path.map(_.trim).filter(_.nonEmpty).map(java.nio.file.Paths.get(_))
      checkedAt = 0L

    def filePath: Option[String] = file.map(_.toString)

    def on: Boolean = manual || file.exists: f =>
      val now = System.currentTimeMillis
      if now - checkedAt > 2000 then
        fileOn = java.nio.file.Files.exists(f)
        checkedAt = now
      fileOn

    /* the admin switch: writes or removes the flag file (or the in-memory flag without one) */
    def set(value: Boolean): Unit =
      file match
        case Some(f) =>
          if value then java.nio.file.Files.write(f, s"admin ${java.time.Instant.now}\n".getBytes("UTF-8"))
          else java.nio.file.Files.deleteIfExists(f)
          checkedAt = 0L
        case None => manual = value

    def note(language: String): String =
      val t = text(language, "drain.note")
      if t == "drain.note" then "Server update in a moment: new games start again in a few minutes. Running games go on."
      else t

  private def newMac(secret: String) =
    val m = javax.crypto.Mac.getInstance("HmacSHA256")
    m.init(javax.crypto.spec.SecretKeySpec(secret.getBytes("UTF-8"), "HmacSHA256"))
    m

  // chessmen: 200 adjectives x 100 nouns = 20,000 names per colour (Chacha, 2026-12-16)
  private val adjectives = Vector(
    "Quiet", "Blue", "Bold", "Brave", "Calm", "Clever", "Swift", "Silent", "Bright", "Gentle", "Lucky",
    "Noble", "Proud", "Rapid", "Sharp", "Steady", "Wise", "Witty", "Golden", "Silver", "Crimson", "Amber",
    "Jade", "Ivory", "Scarlet", "Violet", "Azure", "Misty", "Sunny", "Stormy", "Frosty", "Wild", "Happy",
    "Jolly", "Daring", "Eager", "Fearless", "Humble", "Keen", "Lively", "Merry", "Nimble", "Patient", "Royal",
    "Shy", "Sly", "Smooth", "Sturdy", "Tidy", "Vivid", "Warm", "Zesty", "Cosmic", "Lunar", "Solar", "Arctic",
    "Coral", "Copper", "Velvet", "Hidden", "Secret", "Mellow", "Polar", "Rustic", "Agile", "Airy", "Alert",
    "Ancient", "Atomic", "Autumn", "Balmy", "Blazing", "Blissful", "Bouncy", "Breezy", "Brisk", "Bubbly",
    "Candid", "Carefree", "Cheerful", "Chilly", "Cozy", "Crafty", "Crisp", "Curious", "Dapper", "Dazzling",
    "Dreamy", "Dusky", "Earnest", "Electric", "Elegant", "Emerald", "Epic", "Fancy", "Festive", "Fiery",
    "Fluffy", "Frank", "Fresh", "Friendly", "Frisky", "Gallant", "Giant", "Gleaming", "Glowing", "Graceful",
    "Grand", "Hardy", "Hearty", "Honest", "Hopeful", "Icy", "Jovial", "Joyful", "Kind", "Lofty", "Loyal",
    "Magic", "Majestic", "Marble", "Mighty", "Modest", "Mystic", "Neat", "Nifty", "Nordic", "Oaken", "Olive",
    "Opal", "Peaceful", "Pearly", "Peppy", "Plucky", "Plush", "Polished", "Prime", "Quick", "Quirky",
    "Radiant", "Rainy", "Regal", "Rosy", "Ruby", "Rugged", "Sandy", "Sapphire", "Serene", "Shiny", "Silky",
    "Sleek", "Snowy", "Snug", "Sparkling", "Speedy", "Spirited", "Spry", "Starry", "Stellar", "Sublime",
    "Sunlit", "Sweet", "Teal", "Tender", "Tranquil", "Trusty", "Upbeat", "Valiant", "Vibrant", "Vigilant",
    "Wandering", "Windy", "Wintry", "Wondrous", "Woolly", "Young", "Zany", "Mossy", "Hazy", "Cobalt",
    "Indigo", "Topaz", "Onyx", "Granite", "Glacial", "Tropical", "Brilliant", "Cheery", "Clear", "Fair",
    "Fleet", "Glad", "Jaunty", "Lucid", "Nautical", "Sage", "Scenic", "Sincere", "Tawny", "Verdant"
  )

  // separate nouns for white (animals) and black (nature and chess): the two aliases of a game can never be equal
  private val whiteNouns = Vector(
    "Falcon", "Fox", "Owl", "Wolf", "Bear", "Hawk", "Lynx", "Otter", "Panda", "Tiger", "Eagle", "Raven",
    "Heron", "Badger", "Beaver", "Bison", "Crane", "Dolphin", "Gecko", "Hare", "Ibex", "Jaguar", "Koala",
    "Lemur", "Lion", "Llama", "Moose", "Orca", "Panther", "Pelican", "Puma", "Robin", "Alpaca", "Antelope",
    "Armadillo", "Bobcat", "Buffalo", "Camel", "Caribou", "Cheetah", "Chipmunk", "Condor", "Cougar", "Coyote",
    "Deer", "Dingo", "Dove", "Duck", "Elk", "Elephant", "Emu", "Ferret", "Finch", "Flamingo", "Gazelle",
    "Giraffe", "Goose", "Gorilla", "Hamster", "Hedgehog", "Hippo", "Hummingbird", "Iguana", "Impala",
    "Kangaroo", "Kestrel", "Kingfisher", "Kiwi", "Lark", "Leopard", "Magpie", "Mallard", "Marmot", "Meerkat",
    "Mongoose", "Narwhal", "Ocelot", "Osprey", "Ostrich", "Parrot", "Peacock", "Penguin", "Puffin", "Quail",
    "Rabbit", "Raccoon", "Reindeer", "Rhino", "Salmon", "Seal", "Sparrow", "Squirrel", "Stork", "Swan",
    "Toucan", "Turtle", "Walrus", "Wombat", "Zebra", "Yak"
  )
  private val blackNouns = Vector(
    "Comet", "Meteor", "Glacier", "River", "Canyon", "Maple", "Cedar", "Willow", "Thunder", "Breeze", "Ember",
    "Harbor", "Summit", "Rook", "Knight", "Bishop", "Castle", "Lantern", "Anchor", "Compass", "Beacon",
    "Boulder", "Cascade", "Cloud", "Crystal", "Desert", "Forest", "Island", "Meadow", "Ocean", "Prairie",
    "Valley", "Aurora", "Avalanche", "Bamboo", "Birch", "Blossom", "Brook", "Cliff", "Clover", "Coast",
    "Cove", "Crater", "Creek", "Dawn", "Delta", "Dune", "Eclipse", "Fjord", "Flame", "Fountain", "Galaxy",
    "Garden", "Geyser", "Grove", "Horizon", "Lagoon", "Lake", "Lightning", "Marsh", "Mesa", "Mist", "Monsoon",
    "Moon", "Mountain", "Nebula", "Oasis", "Orchard", "Pebble", "Pine", "Planet", "Pond", "Quasar", "Rainbow",
    "Reef", "Ridge", "Sequoia", "Shore", "Sky", "Snowflake", "Spring", "Star", "Stone", "Storm", "Stream",
    "Sunrise", "Sunset", "Tempest", "Thicket", "Tide", "Tornado", "Tundra", "Twilight", "Volcano",
    "Waterfall", "Wave", "Pawn", "Queen", "King", "Gambit"
  )

  /* Alias of a player in a game. `playerId` is the per-game player id (GamePlayerId). */
  def alias(playerId: String, white: Boolean): String =
    val h = synchronized(mac.doFinal(playerId.getBytes("UTF-8")))
    val a = ((h(0) & 0xff) << 16 | (h(1) & 0xff) << 8 | (h(2) & 0xff)) % adjectives.size
    val nouns = if white then whiteNouns else blackNouns
    val n = ((h(3) & 0xff) << 16 | (h(4) & 0xff) << 8 | (h(5) & 0xff)) % nouns.size
    s"${adjectives(a)} ${nouns(n)}"
