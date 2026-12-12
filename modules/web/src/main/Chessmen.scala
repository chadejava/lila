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
      "/api/timeline"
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
    lila.log("chessmen").info(s"Hidden features: ${hidden.toList.sorted.mkString(", ")}")

  def isHidden(feature: String): Boolean = hidden(feature)
  def shown(feature: String): Boolean = !hidden(feature)

  private val langPrefix = """^/[a-z]{2,3}(?=/)""".r

  /* Also checks the path without a language prefix: "/de/tv" is "/tv". */
  def isHiddenPath(path: String): Boolean =
    matches(path) || langPrefix.findFirstIn(path).exists(p => matches(path.drop(p.length)))

  private def matches(path: String) =
    hiddenPrefixes.exists: p =>
      path == p || (path.startsWith(p) && path.charAt(p.length) == '/')
