package lila.web

import play.api.Configuration

/* chessmen: features hidden in the chess.men playground.
 *
 * Hidden means: no links in the menu, home page and footer, and the feature's URLs
 * (pages and API) are not served. Nothing is deleted: remove a feature from
 * `chessmen.hidden` in the config and restart to bring it back.
 * Decisions: docs/DECISIONS.md and CHESS_PROJECT_GUIDE.md (lila-fork notes).
 */
object Chessmen:

  /* URL path prefixes of each feature. A prefix matches itself and everything below it
   * ("/tv" matches "/tv" and "/tv/blitz", not "/tvx"). */
  val features: Map[String, List[String]] = Map(
    // events with rankings and leaderboards (guide: no public ratings or leaderboards)
    "tournaments" -> List("/tournament", "/swiss", "/simul", "/api/tournament", "/api/swiss", "/api/simul"),
    // training lives in chess.men / Chess.college
    "puzzles" -> List(
      "/training",
      "/streak",
      "/storm",
      "/racer",
      "/api/puzzle",
      "/api/streak",
      "/api/storm",
      "/api/racer"
    ),
    "learn" -> List("/learn", "/practice"),
    "study" -> List("/study", "/api/study"),
    // chessmen: fishnet worker endpoints and the "get fishnet" page: we run no fishnet workers (TASK #019)
    "fishnet" -> List("/fishnet", "/get-fishnet"),
    // chessmen: game GIF and position images need the upstream GIF server (M-125)
    "gif-export" -> List("/game/export/gif", "/export/fen.gif"),
    "broadcasts" -> List(
      "/broadcast",
      "/api/broadcast",
      "/api/stream/broadcast",
      "/embed/broadcast",
      "/fide",
      "/api/fide"
    ),
    // watching other people's games
    "watch" -> List("/tv", "/games", "/api/tv", "/embed"),
    // public identity: profiles, player lists, ratings, social graph, messages (guide §1, §9)
    "players" -> List(
      "/@",
      "/player",
      "/api/player",
      "/rel",
      "/stat",
      "/insights",
      "/tutor",
      "/recap",
      "/inbox",
      "/timeline",
      "/api/timeline",
      // identity APIs: profiles, a player's game history, head-to-head, online status,
      // other people's games (live and exported), mobile app API (privacy plan)
      "/api/user",
      "/api/users",
      "/api/games/user",
      "/api/crosstable",
      "/api/game",
      "/api/stream/game",
      "/api/stream/games",
      "/api/stream/games-by-users",
      "/api/mobile",
      "/round/minis"
    ),
    "community" -> List(
      "/team",
      "/api/team",
      "/forum",
      "/blog",
      "/blog.atom",
      "/ublog",
      "/api/blog",
      "/streamer",
      "/api/streamer",
      "/coach",
      "/video",
      "/class",
      "/event",
      "/api/event",
      "/feed",
      "/feed.atom",
      "/api/feed"
    ),
    "tools" -> List("/opening", "/import", "/api/import", "/games/search"),
    // Lichess-specific pages and services
    "lichess" -> List(
      "/patron",
      "/api/patron",
      "/swag",
      "/costs",
      "/app",
      "/app-store",
      "/mobile",
      "/faq",
      "/contact",
      "/help",
      "/features",
      "/developers",
      "/verify-title",
      "/survey",
      "/qa",
      "/dgt",
      "/ads",
      "/thanks",
      "/changelog",
      "/lag",
      "/InstantChess.com"
    ),
    // in-game chat between players (decision 2026-12-11); no URLs, only the chat box
    "chat" -> Nil
  )

  // default for the chess.men playground; override with `chessmen.hidden` in the config
  private val defaultHidden: Set[String] = features.keySet

  @volatile private var hidden: Set[String] = defaultHidden
  @volatile private var hiddenPrefixes: List[String] = prefixesOf(defaultHidden)

  private def prefixesOf(names: Set[String]) = names.toList.flatMap(features.getOrElse(_, Nil))

  def load(config: Configuration): Unit =
    config.getOptional[Seq[String]]("chessmen.hidden").foreach: names =>
      hidden = names.toSet
      hiddenPrefixes = prefixesOf(hidden)
    // M-291: feature flag for Study on Play (lila's own Study, with the chess.men access rules); off by default,
    // so production keeps Study hidden until Chacha's go. chessmen.study.chat: one switch for all study chat.
    // M-294: the chess.men setting study.enabled (ChessmenSettings) overrides this value while lila runs
    studyFromConfig = config.getOptional[Boolean]("chessmen.study.enabled").getOrElse(false)
    setStudy(studyFromConfig)
    lila.core.chessmenStudy.setChat(config.getOptional[Boolean]("chessmen.study.chat").getOrElse(true))
    // anonymous playground (lila.core.chessmen): players never see each other's identity
    lila.core.chessmen.setAnonymous(config.getOptional[Boolean]("chessmen.anonymous").getOrElse(true))
    lila.core.chessmen.setText(ChessmenText.get)
    // CM-P051: drain mode's flag file (the update scripts create it before a restart)
    lila.core.chessmen.drain.setFile(config.getOptional[String]("chessmen.drain.file"))
    // server-side game analysis off unless switched on (TASK #019)
    lila.core.chessmen.setServerAnalysis(config.getOptional[Boolean]("chessmen.server-analysis").getOrElse(false))
    // challenges and rematches never change ratings (TASK #005 phase 2a)
    lila.core.chessmen.setCasualChallenges(
      config.getOptional[Boolean]("chessmen.casual-challenges").getOrElse(true)
    )
    config.getOptional[String]("chessmen.alias-secret") match
      case Some(secret) => lila.core.chessmen.setAliasSecret(secret)
      case None => lila.log("chessmen").warn("No chessmen.alias-secret: player aliases change at restart")
    loadEnvironment(config)
    // privacy-conscious analytics (TASK #015 phase 1B): off by default, debug on dev, never collects outside prod
    ChessmenAnalytics.load(config)
    aiOn = config.getOptional[Boolean]("chessmen.ai-opponent").getOrElse(false)
    aiPlayOn = config.getOptional[Boolean]("chessmen.ai-play").getOrElse(false)
    // queen odds against the AI Player (TASK #027): off by default; production since TASK #031
    queenOddsOn = config.getOptional[Boolean]("chessmen.queen-odds").getOrElse(false)
    // CM-P049 T1: thematic play from Practice (the chess.men site's /openings): off by default
    thematicOn = config.getOptional[Boolean]("chessmen.thematic.enabled").getOrElse(false)
    // the home card's share of queen odds (TASK #027 phase 1.2): guests, returning guests (not used until guest
    // session tracking, TASK #026 phase 2B), signed-in members; each 0 to 1
    def share(k: String, d: Double) =
      math.min(1d, math.max(0d, config.getOptional[Double](s"chessmen.queen-odds-hero.$k").getOrElse(d)))
    queenOddsHero = QueenOddsHero(share("guest", 0), share("returning-guest", 0.10), share("member", 0.15))
    // "under development" placeholders on the home page (position difficulty, AI strength, play with AI):
    // hidden by default since TASK #005 phase 2b.1, set true to show them again
    homeWipOn = config.getOptional[Boolean]("chessmen.home-wip").getOrElse(false)
    support = config.getOptional[String]("chessmen.support-url").filter(_.startsWith("https://"))
    providerLogin = config.getOptional[Boolean]("chessmen.login.providers").getOrElse(false)
    raynoeLogin = config.getOptional[String]("chessmen.login.raynoe-url").filter(_.startsWith("https://"))
    // Raynoe knows each site's return address by its name; the address itself never goes in the link
    loginSite = config
      .getOptional[String]("chessmen.login.site")
      .map(_.trim)
      .filter(_.matches("[a-z]{2,20}"))
      .orElse(defaultLoginSite(environment))
    ChessmenLogin.load(
      config.getOptional[String]("chessmen.login.key-id"),
      config.getOptional[String]("chessmen.login.public-key")
    )
    ChessmenServerApi.load(
      config.getOptional[String]("chessmen.server-api.key-id"),
      config.getOptional[String]("chessmen.server-api.public-key"),
      config.getOptional[String]("chessmen.server-api.next-key-id"),
      config.getOptional[String]("chessmen.server-api.next-public-key")
    )
    // sign-in hand-over with the chess.men C# site (ChessmenHandover); site names as at Raynoe
    ChessmenHandover.load(
      self = loginSite,
      site = config
        .getOptional[String]("chessmen.handover.site-name")
        .map(_.trim)
        .filter(_.matches("[a-z]{2,20}"))
        .orElse(environment match
          case Env.Dev => Some("web")
          case Env.Stage => None
          case Env.Prod => Some("home")),
      inKid = config.getOptional[String]("chessmen.handover.site-key-id"),
      inPem = config.getOptional[String]("chessmen.handover.site-public-key"),
      outKid = config.getOptional[String]("chessmen.handover.key-id"),
      outPem = config.getOptional[String]("chessmen.handover.private-key"),
      inNextKid = config.getOptional[String]("chessmen.handover.next-site-key-id"),
      inNextPem = config.getOptional[String]("chessmen.handover.next-site-public-key")
    )
    lila.log("chessmen").info(s"Environment: ${env.key}, chess.men site: ${siteUrl.getOrElse("none")}")
    lila.log("chessmen").info(s"Hidden features: ${hidden.toList.sorted.mkString(", ")}")
    lila.log("chessmen").info(s"Computer opponent (fishnet): $aiOn")
    lila.log("chessmen").info(s"Anonymous players: ${lila.core.chessmen.anonymous}")
    lila.log("chessmen").info(s"Casual-only challenges and rematches: ${lila.core.chessmen.casualChallenges}")

  /* Environment of this playground: dev (dev.chess.men), stage, or prod (play.chess.men).
   * Config: chessmen.env = "dev" | "stage" | "prod" (default prod, the strictest).
   * Same three levels as the Chess Stream C# sites (Development, Staging, Production). */
  enum Env(val key: String, val badge: Option[String]):
    case Dev extends Env("dev", Some("DEV"))
    case Stage extends Env("stage", Some("STAGE"))
    case Prod extends Env("prod", None)

  @volatile private var environment: Env = Env.Prod
  def env: Env = environment
  def isProd: Boolean = environment == Env.Prod

  /* The chess.men C# site (home, accounts, coaching): web.chess.men on dev, chess.men in production.
   * The header logo links there, so both sites share one home. Config: chessmen.site-url = "https://...",
   * default by environment; set it to "" to keep the logo on the playground home. */
  @volatile private var site: Option[String] = Some("https://chess.men")
  def siteUrl: Option[String] = site

  private def loadEnvironment(config: Configuration): Unit =
    val key = config.getOptional[String]("chessmen.env").map(_.trim.toLowerCase)
    environment = Env.values.find(e => key.contains(e.key)).getOrElse:
      key.foreach(k => lila.log("chessmen").warn(s"Unknown chessmen.env \"$k\", using prod"))
      Env.Prod
    lila.core.chessmen.setLangCookie(if environment == Env.Prod then "cm_lang" else "cm_lang_dev") // M-139
    lila.core.chessmen.setGuestCookie(if environment == Env.Prod then "cm_guest" else "cm_guest_dev") // M-398
    val default = environment match
      case Env.Dev => Some("https://web.chess.men")
      case Env.Stage => None
      case Env.Prod => Some("https://chess.men")
    site = config
      .getOptional[String]("chessmen.site-url")
      .fold(default)(u => Some(u.trim.stripSuffix("/")))
      .filter(_.startsWith("https://"))
    lila.core.chessmenStudy.siteUrl = site // chessmen M-294

  /* Server-side computer opponent ("Play against the computer"). Needs fishnet (Stockfish);
   * until it runs, the home page shows the feature as under development.
   * Config: chessmen.ai-opponent = true */
  @volatile private var aiOn = false
  @volatile private var homeWipOn = false
  def homeWip: Boolean = homeWipOn
  def aiOpponent: Boolean = aiOn

  /* Play with Artificial Intelligence through Chess Intelligence (TASK #011): the /ai page, Stockfish in the
   * browser, the move chosen by tbase's ci.ashx. Separate from the fishnet AI above. Config: chessmen.ai-play */
  @volatile private var aiPlayOn = false
  def aiPlay: Boolean = aiPlayOn

  /* Queen odds against the AI Player (TASK #027, lila-fork/docs/QUEEN_ODDS.md): /queen-odds, a real lila game from
   * the position without the computer's queen, played by Chess Intelligence's queenOdds@1 strategy. Config
   * chessmen.queen-odds; always off when chessmen.env is prod. */
  @volatile private var queenOddsOn = false
  def queenOdds: Boolean = queenOddsOn

  /* chessmen: CM-P049 T1 (lila-fork/docs/reports/CM-P049_REPORT.md), thematic play: Practice links to the chess.men
   * site's opening page, which starts the AI game through the server API (assignment game with a theme id, a line
   * and one level easier). The list, the rules and the result are Chess Stream's. Config chessmen.thematic.enabled */
  @volatile private var thematicOn = false
  def thematic: Boolean = thematicOn

  /* Queen odds on the home card ("Can you win with an extra queen?", TASK #027 phase 1.2): a virtual position, picked
   * with these shares instead of a winning position. Config chessmen.queen-odds-hero { guest, returning-guest, member }.
   * Guests stay at 0 until guest session tracking exists (TASK #026 phase 2B): returningGuest is kept for it. */
  case class QueenOddsHero(guest: Double, returningGuest: Double, member: Double)
  @volatile private var queenOddsHero = QueenOddsHero(0, 0.10, 0.15)
  def queenOddsHeroShare(member: Boolean): Double =
    if !queenOddsOn then 0d else if member then queenOddsHero.member else queenOddsHero.guest
  def pickQueenOddsHero(member: Boolean): Boolean =
    val share = queenOddsHeroShare(member)
    share > 0 && scala.util.Random.nextDouble() < share

  /* Sign-in with Google, Lichess or Chess.com through Raynoe (docs/LOGIN_DESIGN.md in the lila-fork notes).
   * chessmen.login.providers = true shows the chess.men sign-in page instead of the password form;
   * chessmen.login.raynoe-url (Raynoe's start URL) turns its buttons on. Until then: under development. */
  @volatile private var providerLogin = false
  @volatile private var raynoeLogin: Option[String] = None
  def providerLoginPage: Boolean = providerLogin
  // the buttons work only with both the start URL and Raynoe's public key
  def raynoeLoginUrl: Option[String] = raynoeLogin.filter(_ => ChessmenLogin.configured && loginSite.isDefined)
  /* this site's name at Raynoe (Raynoe setting ChessmenSites): "dev" or "play" by chessmen.env, or chessmen.login.site */
  @volatile private var loginSite: Option[String] = None
  def raynoeSite: Option[String] = loginSite
  private def defaultLoginSite(env: Env): Option[String] = env match
    case Env.Dev => Some("dev")
    case Env.Prod => Some("play")
    case Env.Stage => None

  /* "Support chess.men" payment link (PayPal), config chessmen.support-url = "https://..." */
  @volatile private var support: Option[String] = None
  def supportUrl: Option[String] = support

  // chessmen M-294: Study on Play on or off while lila runs (config default, then the chess.men setting study.enabled)
  @volatile var studyFromConfig = false
  @volatile private var studyOn = false
  def setStudy(on: Boolean): Unit =
    if on != studyOn || hidden("study") == on then
      studyOn = on
      hidden = if on then hidden - "study" else hidden + "study"
      hiddenPrefixes = prefixesOf(hidden)
      lila.core.chessmenStudy.setEnabled(on)

  def isHidden(feature: String): Boolean = hidden(feature)
  def shown(feature: String): Boolean = !hidden(feature)

  private val langPrefix = """^/[a-z]{2,3}(?=/)""".r

  /* Coaching lessons: private studies managed by Chess Stream (docs/COACHING_DESIGN.md §3.1) stay reachable
   * while Study is hidden. Only the lesson page and what it needs; lists, search, topics, clone, embed stay hidden.
   * Who may open a lesson is checked by Study itself (private: members only). */
  private val lessonPaths = List(
    """/study/\w{8}(/\w{8})?""",
    """/study/\w{8}/\w{8}/config""",
    """/study/\w{8}(/\w{8})?\.pgn""",
    """/study/\w{8}/import-pgn""",
    """/study/glyphs/[\w-]+\.json"""
  ).map(_.r)
  def isLessonPath(path: String): Boolean = lessonPaths.exists(_.matches(path))

  /* Also checks the path without a language prefix: "/de/tv" is "/tv". */
  def isHiddenPath(path: String): Boolean =
    !isLessonPath(path) &&
      (matches(path) || langPrefix.findFirstIn(path).exists(p => matches(path.drop(p.length))))

  private def matches(path: String) =
    hiddenPrefixes.exists: p =>
      path == p || (path.startsWith(p) && path.charAt(p.length) == '/')
