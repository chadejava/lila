package lila.web

import play.api.Configuration
import play.api.libs.json.*
import play.api.mvc.{ Cookie, Result }

/* chessmen: privacy-conscious analytics (TASK #015 phase 1B, lila-fork/docs/ANALYTICS.md).
 * The page loads public/javascripts/chessmen-analytics.js with a small settings block; that script holds the
 * event and parameter allowlists, the consent banner and the debug log. This object only decides the mode
 * and what the server knows (signed in, impersonation, synthetic test account).
 * Config: chessmen.analytics { mode = "off" | "debug" | "production", measurement-id = "G-..." }.
 * Default off. A non-production environment never collects: "production" there acts as "debug". */
object ChessmenAnalytics:

  enum Mode(val key: String):
    case Off extends Mode("off")
    case Debug extends Mode("debug")
    case Production extends Mode("production")

  @volatile private var configured: Mode = Mode.Off
  @volatile private var measurementId: String = ""

  def load(config: Configuration): Unit =
    configured = config.getOptional[String]("chessmen.analytics.mode").map(_.trim.toLowerCase) match
      case Some("debug") => Mode.Debug
      case Some("production") => Mode.Production
      case _ => Mode.Off
    measurementId = config
      .getOptional[String]("chessmen.analytics.measurement-id")
      .map(_.trim)
      .filter(_.matches("G-[A-Z0-9]{4,20}"))
      .getOrElse("")
    lila.log("chessmen").info(s"Analytics: ${mode.key}${collects.so(s" ($measurementId)")}")

  /* the mode in effect: production only in the production environment with a measurement id */
  def mode: Mode = configured match
    case Mode.Production if !Chessmen.isProd || measurementId.isEmpty => Mode.Debug
    case m => m

  def active: Boolean = mode != Mode.Off
  def collects: Boolean = mode == Mode.Production

  /* our synthetic test members (9990000001 ...): their events are marked and never collected */
  /* pages that never get analytics, not even the script: admin and moderator pages, sign-in and
   * its callbacks, impersonation, account settings, inbox, API and OAuth (docs/ANALYTICS.md) */
  private val neverPrefixes =
    List("/mod", "/admin", "/auth", "/impersonate", "/account", "/inbox", "/api", "/oauth", "/logout")

  def installOn(path: String): Boolean =
    !neverPrefixes.exists(p => path == p || path.startsWith(p + "/"))

  def isSynthetic(userId: String): Boolean = userId.matches("999\\d{7}")

  /* the settings block for the page script: nothing identifying, only what the allowlists need */
  def config(member: Boolean, lang: String, exclude: Option[String], text: JsObject): JsObject =
    Json.obj(
      "mode" -> mode.key,
      "id" -> (if collects then measurementId else ""),
      "env" -> Chessmen.env.key,
      "site" -> "play",
      "member" -> member,
      "lang" -> lang,
      "exclude" -> exclude.getOrElse[String](""),
      "privacyUrl" -> "/privacy",
      "text" -> text
    )

  /* a new account: a five-minute cookie that the page script turns into sign_up_completed (both sites) */
  def markSignUp(isNew: Boolean, host: String)(result: Result): Result =
    if !isNew || !active then result
    else
      result.withCookies(
        Cookie(
          "cm_a_signup",
          "1",
          maxAge = Some(300),
          path = "/",
          domain = (host == "chess.men" || host.endsWith(".chess.men")).option("chess.men"),
          secure = host != "localhost" && !host.startsWith("127."),
          httpOnly = false,
          sameSite = Some(Cookie.SameSite.Lax)
        )
      )
