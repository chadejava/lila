package lila.web
package ui

import play.api.libs.json.{ JsObject, Json }

import lila.core.i18n.Translate
import lila.ui.*
import lila.ui.ScalatagsTemplate.{ *, given }
import lila.ui.ChessHelper.chessgroundMini
import lila.core.i18n.I18nKey as trans

/* chessmen: UX redesign phase 1 (docs/UX_PHASE1.md in the lila-fork notes).
 * Server-rendered parts of the chess.men layout: outline icons, footer, home page sections.
 * The interactive play card is rendered by ui/lobby (view/main.ts, view/table.ts). */
object ChessmenUi:

  /* Outline icons from Lucide (https://lucide.dev, ISC license), see COPYING.md.
   * Same set as ui/lobby/src/view/chessmenIcons.ts. */
  private val paths: Map[String, String] = Map(
    "chevron-down" -> """<path d="m6 9 6 6 6-6"/>""",
    "user" -> """<path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/>""",
    "settings" -> """<path d="M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915"/><circle cx="12" cy="12" r="3"/>""",
    "bell" -> """<path d="M10.268 21a2 2 0 0 0 3.464 0"/><path d="M3.262 15.326A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.673C19.41 13.956 18 12.499 18 8A6 6 0 0 0 6 8c0 4.499-1.411 5.956-2.738 7.326"/>""",
    "swords" -> """<path d="m13 19 6-6"/><path d="M14.5 17.5 3.586 6.586A2 2 0 0 1 3 5.172V3h2.172a2 2 0 0 1 1.414.586L17.5 14.5"/><path d="m14.828 6.172 2.586-2.586A2 2 0 0 1 18.828 3H21v2.172a2 2 0 0 1-.586 1.414l-2.586 2.586"/><path d="m16 16 4 4"/><path d="m19 21 2-2"/><path d="m5 14 4 4"/><path d="m5 21-2-2"/><path d="M7.5 16.5 4 20"/>""",
    "zap" -> """<path d="M15.914 4a1.5 1.5 0 0 0-2.474-1.561l-9 9A1.5 1.5 0 0 0 5.5 14h4.002a.5.5 0 0 1 .471.666L8.086 20a1.5 1.5 0 0 0 2.475 1.56l9-9A1.5 1.5 0 0 0 18.5 10h-3.997a.5.5 0 0 1-.472-.667z"/>""",
    "flame" -> """<path d="M12 3q1 4 4 6.5t3 5.5a1 1 0 0 1-14 0 5 5 0 0 1 1-3 1 1 0 0 0 5 0c0-2-1.5-3-1.5-5q0-2 2.5-4"/>""",
    "timer" -> """<line x1="10" x2="14" y1="2" y2="2"/><line x1="12" x2="15" y1="14" y2="11"/><circle cx="12" cy="14" r="8"/>""",
    "hourglass" -> """<path d="M5 22h14"/><path d="M5 2h14"/><path d="M17 22v-4.172a2 2 0 0 0-.586-1.414L12 12l-4.414 4.414A2 2 0 0 0 7 17.828V22"/><path d="M7 2v4.172a2 2 0 0 0 .586 1.414L12 12l4.414-4.414A2 2 0 0 0 17 6.172V2"/>""",
    "link" -> """<path d="m11 6 1.5-1.5a5 5 0 0 1 8.415 3.51A5 5 0 0 1 19.5 11.5L18 13"/><path d="m13 18-1.5 1.5a5 5 0 0 1-8.415-3.51A5 5 0 0 1 4.5 12.5L6 11"/><path d="m9 15 6-6"/>""",
    "bot" -> """<path d="M12 8V4H8"/><rect width="16" height="12" x="4" y="8" rx="2"/><path d="M2 14h2"/><path d="M20 14h2"/><path d="M15 13v2"/><path d="M9 13v2"/>""",
    "graduation-cap" -> """<path d="M21.42 10.922a1 1 0 0 0-.019-1.838L12.83 5.18a2 2 0 0 0-1.66 0L2.6 9.08a1 1 0 0 0 0 1.832l8.57 3.908a2 2 0 0 0 1.66 0z"/><path d="M22 10v6"/><path d="M6 12.5V16a6 3 0 0 0 12 0v-3.5"/>""",
    "trophy" -> """<path d="M10 14.66V17a1 1 0 0 1-1 1 2 2 0 0 0-2 2v2"/><path d="M14 14.66V17a1 1 0 0 0 1 1 2 2 0 0 1 2 2v2"/><path d="M17.916 10H19.5A2.5 2.5 0 0 0 22 7.5V5a1 1 0 0 0-1-1h-3"/><path d="M4 22h16"/><path d="M6 9a6 6 0 0 0 12 0V3a1 1 0 0 0-1-1H7a1 1 0 0 0-1 1z"/><path d="M6.084 10H4.5A2.5 2.5 0 0 1 2 7.5V5a1 1 0 0 1 1-1h3"/>""",
    "life-buoy" -> """<circle cx="12" cy="12" r="10"/><path d="m4.93 4.93 4.24 4.24"/><path d="m14.83 9.17 4.24-4.24"/><path d="m14.83 14.83 4.24 4.24"/><path d="m9.17 14.83-4.24 4.24"/><circle cx="12" cy="12" r="4"/>""",
    "scale" -> """<path d="M12 3v18"/><path d="m19 8 3 8a5 5 0 0 1-6 0zV7"/><path d="M3 7h1a17 17 0 0 0 8-2 17 17 0 0 0 8 2h1"/><path d="m5 8 3 8a5 5 0 0 1-6 0zV7"/><path d="M7 21h10"/>""",
    "wrench" -> """<path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.106-3.105c.32-.322.863-.22.983.218a6 6 0 0 1-8.259 7.057l-7.91 7.91a1 1 0 0 1-2.999-3l7.91-7.91a6 6 0 0 1 7.057-8.259c.438.12.54.662.219.984z"/>""",
    "clock" -> """<circle cx="12" cy="12" r="10"/><path d="M12 6v6l4 2"/>""",
    "play" -> """<path d="M5 5a2 2 0 0 1 3.008-1.728l11.997 6.998a2 2 0 0 1 .003 3.458l-12 7A2 2 0 0 1 5 19z"/>""",
    "heart-handshake" -> """<path d="M19.414 14.414C21 12.828 22 11.5 22 9.5a5.5 5.5 0 0 0-9.591-3.676.6.6 0 0 1-.818.001A5.5 5.5 0 0 0 2 9.5c0 2.3 1.5 4 3 5.5l5.535 5.362a2 2 0 0 0 2.879.052 2.12 2.12 0 0 0-.004-3 2.124 2.124 0 1 0 3-3 2.124 2.124 0 0 0 3.004 0 2 2 0 0 0 0-2.828l-1.881-1.882a2.41 2.41 0 0 0-3.409 0l-1.71 1.71a2 2 0 0 1-2.828 0 2 2 0 0 1 0-2.828l2.823-2.762"/>""",
    "shield-check" -> """<path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"/><path d="m9 12 2 2 4-4"/>"""
  )

  def iconSvg(name: String): String =
    s"""<svg class="cm-icon" viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" focusable="false">${paths
        .getOrElse(name, "")}</svg>"""

  def icon(name: String): Frag = raw(iconSvg(name))

  val logoSrc = "/assets/logo/lichess-favicon.svg"

  /* The chess.men logo icon (chessmen/logo/chessmen-icon.svg), inline so it follows the site theme:
   * colour = var(--cm-highlight): soft emerald #65C6A4 in dark mode, deep emerald #277A62 in light mode. */
  def logoIcon(cls: String): Frag = raw:
    s"""<svg class="cm-logo $cls" viewBox="0 0 100 100" aria-hidden="true" focusable="false">""" +
      """<g fill="currentColor"><rect x="14" y="14" width="32" height="32" rx="4"/>""" +
      """<rect x="54" y="54" width="32" height="32" rx="4"/><circle cx="70" cy="30" r="8"/></g>""" +
      """<g fill="none" stroke="currentColor" stroke-width="3"><rect x="54" y="14" width="32" height="32" rx="4"/>""" +
      """<rect x="14" y="54" width="32" height="32" rx="4"/></g></svg>"""

  /* "chess" + ".men" in the brand colour (any "name.tld" site name works the same way) */
  def wordmark(siteName: String): Frag =
    siteName.indexOf('.') match
      case i if i > 0 => frag(siteName.take(i), span(cls := "cm-wordmark-tld")(siteName.drop(i)))
      case _ => frag(siteName)

  /* Site footer: every page except game pages, zen mode and embeds (views/base/page.scala). */
  def footer(siteName: String)(using Translate) =
    st.footer(cls := "cm-footer")(
      div(cls := "cm-footer__in")(
        div(cls := "cm-footer__brand")(
          // the wordmark is one flex item: no gap between "chess" and ".men"
          a(cls := "cm-footer__logo", href := "/")(logoIcon("cm-footer__icon"), span(wordmark(siteName))),
          p(
            "Powered by the open-source ",
            a(href := "https://github.com/lichess-org/lila", rel := "noopener")("Lichess project"),
            "."
          )
        ),
        st.nav(cls := "cm-footer__links", aria.label := "Footer")(
          a(href := "/about")(trans.site.about()),
          a(href := "/privacy")(trans.site.privacy()),
          a(href := "/terms-of-service")(trans.site.termsOfService()),
          a(href := "/source")(trans.site.sourceCode()),
          a(href := "/support")("Support chess.men")
        ),
        p(cls := "cm-footer__license")(
          "Free software under the ",
          a(href := "/source")("GNU Affero General Public License"),
          ". Not affiliated with lichess.org."
        )
      )
    )

  def hero =
    st.section(cls := "cm-hero")(
      h1(cls := "cm-hero__title")("Play the board, not your opponent."),
      p(cls := "cm-hero__sub")("Leave your chess identity behind.")
    )

  private val presets = List(
    ("1+0", trans.site.bullet, "zap"),
    ("3+2", trans.site.blitz, "flame"),
    ("10+0", trans.site.rapid, "timer"),
    ("30+0", trans.site.classical, "hourglass")
  )

  /* ---------- "Under development" placeholders with a count-up ----------
   * Features that are planned but not built are shown as such (Product Direction §13), with
   * the time since they were put on the list; ui/lobby/src/view/countup.ts keeps it ticking. */
  // since: when the feature was put on the list (Product Direction received 2026-12-12 07:05 EST)
  case class Wip(label: String, since: java.time.Instant)

  val wip: Map[String, Wip] = Map(
    "difficulty" -> Wip("Position difficulty", java.time.Instant.parse("2026-12-12T12:05:00Z")),
    "opponents" -> Wip("AI Playing Strength", java.time.Instant.parse("2026-12-12T12:05:00Z")),
    "ai" -> Wip("Play with Artificial Intelligence", java.time.Instant.parse("2026-12-12T12:05:00Z")),
    "support" -> Wip("Support chess.men payment link", java.time.Instant.parse("2026-12-12T13:20:00Z")),
    "login" -> Wip("Sign-in with Google, Lichess and Chess.com", java.time.Instant.parse("2026-12-12T16:45:00Z")),
    "monthly" -> Wip("Monthly support (PayPal subscriptions)", java.time.Instant.parse("2026-12-12T13:20:00Z"))
  )

  def countupText(since: java.time.Instant): String =
    val s = math.max(0L, java.time.Duration.between(since, java.time.Instant.now).getSeconds)
    f"${s / 86400}%d d ${s % 86400 / 3600}%02d:${s % 3600 / 60}%02d:${s % 60}%02d"

  def underDevelopment(key: String): Frag =
    wip.get(key).fold(frag()): w =>
      span(cls := "cm-wip")(
        span(cls := "cm-wip__icon")(icon("clock")),
        span("Under development "),
        span(cls := "cm-countup", attr("data-since") := w.since.toString, title := s"Since ${w.since}")(
          countupText(w.since)
        )
      )

  /* ---------- Sign-in page (docs/LOGIN_DESIGN.md): Google, Lichess, Chess.com through Raynoe ----------
   * No passwords and no sign-up form. The buttons go to lila's start route (built with the Raynoe part);
   * until then they are shown as under development. */
  private val providers = List("google" -> "Google", "lichess" -> "Lichess", "chesscom" -> "Chess.com")

  /* Provider logos, used only to name the provider on its sign-in button (see COPYING.md):
   * Google's "G" (Google sign-in branding), the Lichess knight (upstream lila public/logo/lichess.svg, may be used
   * to refer to lichess.org), the Chess.com pawn (from the Chess.com logo used on Chacha's sites; temporary until
   * an official square icon is added). */
  private def providerLogo(key: String): Frag = key match
    case "google" =>
      raw(
        """<svg class="cm-login__logo-img" viewBox="0 0 48 48" aria-hidden="true">""" +
          """<path fill="#EA4335" d="M24 9.5c3.54 0 6.71 1.22 9.21 3.6l6.85-6.85C35.9 2.38 30.47 0 24 0 14.62 0 6.51 5.38 2.56 13.22l7.98 6.19C12.43 13.72 17.74 9.5 24 9.5z"/>""" +
          """<path fill="#4285F4" d="M46.98 24.55c0-1.57-.15-3.09-.38-4.55H24v9.02h12.94c-.58 2.96-2.26 5.48-4.78 7.18l7.73 6c4.51-4.18 7.09-10.36 7.09-17.65z"/>""" +
          """<path fill="#FBBC05" d="M10.53 28.59c-.48-1.45-.76-2.99-.76-4.59s.27-3.14.76-4.59l-7.98-6.19C.92 16.46 0 20.12 0 24c0 3.88.92 7.54 2.56 10.78l7.97-6.19z"/>""" +
          """<path fill="#34A853" d="M24 48c6.48 0 11.93-2.13 15.89-5.81l-7.73-6c-2.15 1.45-4.92 2.3-8.16 2.3-6.26 0-11.57-4.22-13.47-9.91l-7.98 6.19C6.51 42.62 14.62 48 24 48z"/></svg>"""
      )
    case "lichess" =>
      raw(
        """<svg class="cm-login__logo-img" viewBox="0 0 50 50" aria-hidden="true"><path fill="currentColor" stroke="currentColor" stroke-linejoin="round" d="M38.956.5c-3.53.418-6.452.902-9.286 2.984C5.534 1.786-.692 18.533.68 29.364 3.493 50.214 31.918 55.785 41.329 41.7c-7.444 7.696-19.276 8.752-28.323 3.084S-.506 27.392 4.683 17.567C9.873 7.742 18.996 4.535 29.03 6.405c2.43-1.418 5.225-3.22 7.655-3.187l-1.694 4.86 12.752 21.37c-.439 5.654-5.459 6.112-5.459 6.112-.574-1.47-1.634-2.942-4.842-6.036-3.207-3.094-17.465-10.177-15.788-16.207-2.001 6.967 10.311 14.152 14.04 17.663 3.73 3.51 5.426 6.04 5.795 6.756 0 0 9.392-2.504 7.838-8.927L37.4 7.171z"/></svg>"""
      )
    case _ => img(cls := "cm-login__logo-img", src := "/assets/images/chessmen/provider-chesscom-pawn.png", alt := "")

  private val loginQuestions: List[(String, Frag)] = List(
    "Why do you need my chess account?" -> frag(
      "We use your playing strength to find you opponents of similar strength, and to choose practice ",
      "positions and AI Players that suit you. We never show your chess account or its rating to anyone on ",
      "chess.men. If you sign in with Google, we will ask you for your playing strength instead."
    ),
    "What do you receive from Google, Lichess or Chess.com?" -> frag(
      "Your email address, to recognise you, and for Lichess and Chess.com your playing strength. Never your password."
    ),
    "Will you play or post on my Lichess or Chess.com account?" -> frag(
      "No. chess.men only reads. It never plays, posts or changes anything on your account there."
    ),
    "Who sees my email address?" -> frag(
      "Nobody on chess.men. Your opponents only see a random name for each game."
    ),
    "Why is there no chess.men password?" -> frag(
      "So there is no password to forget or to steal. Google, Lichess or Chess.com protects your sign-in."
    ),
    "Can I sign in with another provider later?" -> frag(
      "Yes. With the same email address you get the same chess.men account."
    ),
    "What is my username?" -> frag(
      "chess.men gives you a number, for example 1001001001. You never have to choose a name, and other ",
      "players never see it."
    ),
    "Do I need an account to play?" -> frag(
      "No. You can play and practise as a guest. An account keeps your progress and lets us pair you by strength."
    ),
    "I use Chess.com. Anything to know?" -> frag(
      "Please allow Chess.com to share your email address. Without it we cannot sign you in."
    )
  )

  private def loginError(code: String): String = code match
    case "cancelled" => "Sign-in was cancelled. You can try again, or keep playing as a guest."
    case "no-email" =>
      "We could not get a verified email address from that account. With Chess.com, please allow sharing your email."
    case _ => "Sign-in did not work this time. Please try again."

  def loginPage(available: Boolean, error: Option[String] = None)(using Translate) =
    Page("Sign in to chess.men"):
      main(cls := "cm-login")(
        div(cls := "cm-login__card cm-card")(
          logoIcon("cm-login__logo"),
          h1(cls := "cm-login__title")("Sign in to chess.men"),
          p(cls := "cm-login__lead")("Use an account you already have. No new password."),
          error.map(e => p(cls := "cm-login__error", role := "alert")(loginError(e))),
          div(cls := "cm-login__buttons")(
            providers.map: (key, name) =>
              if available then
                a(cls := s"cm-login__provider cm-login__provider--$key", href := s"/auth/chessmen/start?provider=$key")(
                  providerLogo(key),
                  span(s"Continue with $name")
                )
              else
                button(cls := s"cm-login__provider cm-login__provider--$key", tpe := "button", st.disabled)(
                  providerLogo(key),
                  span(s"Continue with $name")
                )
          ),
          (!available).option(p(cls := "cm-login__wip")(underDevelopment("login"))),
          p(cls := "cm-login__guest")("Or ", a(href := "/")("keep playing as a guest"), ".")
        ),
        st.section(cls := "cm-login__faq", aria.label := "Questions about signing in")(
          h2("Questions"),
          loginQuestions.map: (q, answer) =>
            details(cls := "cm-login__q")(summary(q), p(answer))
        ),
        p(cls := "cm-login__legal")(
          a(href := "/privacy")(trans.site.privacy()),
          " · ",
          a(href := "/terms-of-service")(trans.site.termsOfService())
        )
      )

  /* ---------- Support chess.men ---------- */

  /* Contribution box under the /support page text (CMS key "support"), design by the UX
   * architect. Not a donation: chess.men is not a non-profit (Chacha, 2026-12-12). No account or
   * badge is linked to it. One-time amounts go through Main.supportPaypal to the PayPal.me link
   * (config chessmen.support-url); monthly needs PayPal subscriptions: under development. */
  def supportBox(url: Option[String]) =
    st.section(cls := "cm-support", aria.label := "Contribute")(
      div(cls := "cm-support__head")(
        span(cls := "cm-support__icon")(icon("heart-handshake")),
        h2("Every move matters."),
        p(cls := "cm-support__accent")("Every contribution helps."),
        p(cls := "cm-support__sub")("Help an independent chess playground grow.")
      ),
      url match
        case None => p(cls := "cm-support__wip")(underDevelopment("support"))
        case Some(_) =>
          form(cls := "cm-support__form", action := "/support-paypal", method := "get")(
            div(cls := "cm-support__freq", role := "group", aria.label := "Frequency")(
              span(cls := "cm-support__seg cm-support__seg--on", aria("current") := "true")("One-time"),
              span(cls := "cm-support__seg cm-support__seg--off", aria("disabled") := "true")(
                "Monthly",
                underDevelopment("monthly")
              )
            ),
            st.fieldset(cls := "cm-support__amounts")(
              legend(cls := "cm-support__legend")("Amount (USD)"),
              List(3, 5, 10, 25).map: a =>
                label(cls := "cm-support__amount")(
                  input(
                    tpe := "radio",
                    name := "amount",
                    value := a.toString,
                    (a == 10).option(st.checked)
                  ),
                  span(s"$$$a")
                )
            ),
            input(
              cls := "cm-support__custom",
              tpe := "number",
              name := "custom",
              min := "1",
              max := "10000",
              step := "1",
              placeholder := "Custom amount (USD)",
              aria.label := "Custom amount in US dollars"
            ),
            button(cls := "button cm-support__submit", tpe := "submit")("Support chess.men"),
            p(cls := "cm-support__note")(
              "Voluntary support. No competitive privileges. You pay on PayPal; no chess.men account needed."
            )
          )
      ,
      p(cls := "cm-support__foot")(
        "Can't contribute financially? Playing, sharing and providing feedback also help us grow."
      )
    )

  /* ---------- Practice (primary experience) ---------- */

  def practiceFlagship(pos: lila.web.ChessmenPractice.Position) =
    st.section(id := "practice", cls := "cm-card cm-flagship", aria("labelledby") := "cm-flagship-title")(
      a(cls := "cm-flagship__board", href := pos.playUrl, aria.label := s"Play this position: ${pos.name}")(
        chessgroundMini(pos.board, pos.color)(div)
      ),
      div(cls := "cm-flagship__body")(
        p(cls := "cm-eyebrow")(
          "Winning position of the day",
          // a new position every minute (ui/lobby/src/view/practiceRefresh.ts); paused while the card is hovered
          pos.apiId.map: id =>
            span(
              cls := "cm-refresh",
              attr("data-id") := id.toString,
              title := "A new position every 60 seconds. Point at the card to pause.",
              aria("label") := "A new position every 60 seconds"
            )("60s")
        ),
        h2(id := "cm-flagship-title")("Play this winning position"),
        p(cls := "cm-flagship__lead")("You have the advantage. Can you convert it into a win?"),
        p(cls := "cm-flagship__objective")(
          strong(cls := "cm-flagship__goal")(pos.objective),
          " ",
          span(cls := "cm-flagship__name")(pos.name)
        ),
        dl(cls := "cm-measures")(
          div(
            dt("Starting evaluation"),
            dd(strong(pos.evaluation), span(cls := "cm-measures__note")(s" (${pos.evaluationSource})"))
          ),
          div(
            dt("Position difficulty"),
            dd(pos.difficulty.fold(underDevelopment("difficulty"))(d => strong(d.toString)))
          ),
          div(
            dt("AI Player"),
            dd(
              strong(pos.aiPlayer),
              pos.apiId.isEmpty.option(span(cls := "cm-measures__note")(" (runs in your browser)")),
              div(cls := "cm-measures__more")("Choice of AI Playing Strength: ", underDevelopment("opponents"))
            )
          )
        ),
        div(cls := "cm-flagship__actions")(
          a(cls := "button cm-button-lg", href := pos.playUrl)(icon("play"), "Play this position"),
          span(cls := "cm-flagship__hint"):
            if pos.apiId.isDefined then "Every move you make is played: no hints, play it out."
            else "A new position every day. You can keep playing after a mistake."
        )
      )
    )

  // built 2026-12-12 (were "under development"): a random drawn / losing position from the collection
  def practiceMore =
    st.section(cls := "cm-more-practice", aria.label := "More practice")(
      linkCard(
        "life-buoy",
        "Save this losing position",
        "You are worse. Defend as long as you can.",
        "/position/next?goal=save"
      ),
      linkCard(
        "scale",
        "Hold this drawn position",
        "Equal chances, tricky defence. Hold the draw.",
        "/position/next?goal=draw"
      )
    )

  private def linkCard(iconName: String, title: String, text: String, url: String) =
    a(cls := "cm-option cm-option--link", href := url)(
      span(cls := "cm-option__icon")(icon(iconName)),
      span(cls := "cm-option__text")(
        span(cls := "cm-option__title")(title),
        span(cls := "cm-option__sub")(text)
      )
    )

  private def wipCard(iconName: String, title: String, text: String, key: String) =
    div(cls := "cm-wip-card", aria("disabled") := "true")(
      span(cls := "cm-option__icon")(icon(iconName)),
      span(cls := "cm-option__text")(
        span(cls := "cm-option__title")(title),
        span(cls := "cm-option__sub")(text),
        underDevelopment(key)
      )
    )

  /* ---------- Practice page (/position/:id): played against the chess.men practice API ----------
   * The board is driven by ui/bits/src/bits.chessmenPractice.ts; moves go to lila (/position/move),
   * which forwards them to the API. Visitors play it out: no hints, no evaluation during the game. */
  def practicePage(pos: lila.web.ChessmenPractice.Position, apiPosition: JsObject) =
    Page(pos.title)
      .js(
        PageModule(
          "bits.chessmenPractice",
          Json.obj("position" -> apiPosition, "moveUrl" -> "/position/move")
        )
      ):
        main(cls := "cm-practice-page")(
          div(cls := "cm-practice-page__board")(div(cls := "cg-wrap is2d cm-practice-board")),
          div(cls := "cm-practice-page__side")(
            p(cls := "cm-eyebrow")(pos.kind),
            h1(cls := "cm-practice-page__title")(pos.title),
            p(cls := "cm-flagship__objective")(strong(pos.objective), " ", span(pos.name)),
            dl(cls := "cm-measures")(
              div(
                dt("Starting evaluation"),
                dd(strong(pos.evaluation), span(cls := "cm-measures__note")(s" (${pos.evaluationSource})"))
              ),
              div(
                dt("Position difficulty"),
                dd(pos.difficulty.fold(underDevelopment("difficulty"))(d => strong(d.toString)))
              ),
              div(
                dt("AI Player"),
                dd(
                  strong(pos.aiPlayer),
                  div(cls := "cm-measures__more")("Choice of AI Playing Strength: ", underDevelopment("opponents"))
                )
              )
            ),
            p(cls := "cm-practice-page__status", role := "status", aria("live") := "polite")("Your move."),
            st.section(cls := "cm-practice-page__moves", aria.label := "Moves")(
              h2(cls := "cm-practice-page__moves-title")("Moves"),
              ol(cls := "cm-practice-page__movelist")
            ),
            div(cls := "cm-practice-page__actions")(
              button(cls := "button button-metal cm-practice-restart", tpe := "button")("Restart"),
              a(cls := "button cm-practice-next", href := s"/position/next?goal=${pos.goalKey}&exclude=${~pos.apiId}")(
                "Next position"
              )
            ),
            p(cls := "cm-flagship__hint")("Every move you make is played: no hints, play it out.")
          )
        )

  /* ---------- Play a game ---------- */

  /* The play card. `content` is the lobby app placeholder, or a message when the player
   * cannot start a game (current game, playban). */
  def playCard(content: Frag) =
    st.section(id := "play", cls := "cm-card cm-play", aria("labelledby") := "cm-play-title")(
      div(cls := "cm-card__head")(
        h2(id := "cm-play-title")("Play a game"),
        p("Find an opponent of similar playing strength.")
      ),
      content
    )

  /* Placeholder of the lobby app, same layout as ui/lobby/src/view/main.ts to avoid a jump. */
  def appPlaceholder(using Translate) =
    div(cls := "lobby__app cm-app")(
      div(cls := "cm-presets")(
        presets.map: (clock, speed, iconName) =>
          button(cls := "cm-preset", tpe := "button", st.disabled)(
            span(cls := "cm-icon-wrap")(icon(iconName)),
            span(cls := "cm-preset__name")(speed()),
            span(cls := "cm-preset__clock")(clock)
          )
      ),
      p(cls := "cm-searching"),
      button(cls := "cm-more-toggle", tpe := "button", st.disabled)(
        span("More time controls"),
        span(cls := "cm-icon-wrap")(icon("chevron-down"))
      )
    )

  /* Challenge a friend, play against the computer. Rendered again by ui/lobby/src/view/table.ts. */
  def secondaryPlaceholder(aiOpponent: Boolean)(using Translate) =
    div(cls := "lobby__table cm-secondary")(
      optionCard("link", trans.site.challengeAFriend(), "Share a link or scan a QR code."),
      if aiOpponent then optionCard("bot", "Play with Artificial Intelligence", "Choose an AI Playing Strength and play.")
      else wipCard("bot", "Play with Artificial Intelligence", "Choose an AI Playing Strength and play.", "ai")
    )

  private def optionCard(iconName: String, title: Frag, text: String) =
    button(cls := "cm-option", tpe := "button", st.disabled)(
      span(cls := "cm-option__icon")(icon(iconName)),
      span(cls := "cm-option__text")(
        span(cls := "cm-option__title")(title),
        span(cls := "cm-option__sub")(text)
      )
    )

  /* ---------- Tools ---------- */

  def toolsCard(using Translate) =
    st.section(cls := "cm-card cm-tools", aria("labelledby") := "cm-tools-title")(
      span(cls := "cm-option__icon")(icon("wrench")),
      div(cls := "cm-tools__body")(
        h2(id := "cm-tools-title")("Chess tools"),
        div(cls := "cm-tools__links")(
          a(href := "/analysis")(trans.site.analysis()),
          a(href := "/editor")(trans.site.boardEditor())
        )
      )
    )

  /* ---------- Our philosophy (UX architect, 2026-12-12; docs/UX_TERMINOLOGY.md) ---------- */

  val philosophy =
    st.section(cls := "cm-philosophy", aria("labelledby") := "cm-philosophy-title")(
      h2(id := "cm-philosophy-title", cls := "cm-eyebrow")("Our philosophy"),
      // Chacha 2026-12-12
      p(cls := "cm-philosophy__lead")(
        "We believe chess should be about the game, not your identity, rating, or reputation. ",
        "Play the board, not your opponent."
      ),
      p(cls := "cm-philosophy__accent")(
        "We use Artificial Intelligence not to prove how strong machines can be, but to help humans become stronger."
      ),
      div(cls := "cm-philosophy__mottos")(
        p("Train your brain, not your engine.")
      )
    )

  // must match the anonymous playground (lila.core.chessmen, docs/PRIVACY_PLAN.md)
  def privacyNote =
    div(cls := "cm-privacy")(
      span(cls := "cm-privacy__icon")(icon("shield-check")),
      p(
        "Your opponent sees a random name for each game, never your username or rating. ",
        "Games in progress cannot be watched; finished games can be replayed by anyone with the link, ",
        "under the same random names. ",
        a(href := "/about")("About chess.men")
      )
    )
