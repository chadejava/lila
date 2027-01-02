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
    // same person icon as the chess.men C# site's account button
    "user-round" -> """<circle cx="12" cy="8" r="5"/><path d="M20 21a8 8 0 0 0-16 0"/>""",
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
      // chessmen: M-274, the dot in its own span, set closer to its neighbours (the text stays "chess.men")
      case i if i > 0 =>
        frag(siteName.take(i), span(cls := "cm-wordmark-tld")(span(cls := "cm-wordmark-dot")("."), siteName.drop(i + 1)))
      case _ => frag(siteName)

  // our texts are in conf/chessmen-text/<language>.json (lila.web.ChessmenText)
  private def t(key: String, args: Any*)(using Translate): String = lila.web.ChessmenText(key, args*)

  /* a text with "{0}", "{1}"... where links (or other markup) go */
  private def withFrag(text: String, inners: Frag*): Frag =
    val out = List.newBuilder[Frag]
    var rest = text
    """\{(\d)\}""".r.findFirstMatchIn(rest) match
      case None => frag(frag(text), inners.map(i => frag(" ", i)))
      case _ =>
        var m = """\{(\d)\}""".r.findFirstMatchIn(rest)
        while m.isDefined do
          val found = m.get
          out += frag(rest.take(found.start))
          out += inners.lift(found.group(1).toInt).getOrElse(frag())
          rest = rest.drop(found.end)
          m = """\{(\d)\}""".r.findFirstMatchIn(rest)
        out += frag(rest)
        frag(out.result())

  /* Site footer: every page except game pages, zen mode and embeds (views/base/page.scala). */
  private def footerLink(url: String, short: String, full: String)(using Translate) =
    a(href := url, title := full, aria.label := full)(t(s"footer.short.$short"))

  def footer(siteName: String)(using Translate) =
    st.footer(cls := "cm-footer")(
      div(cls := "cm-footer__in")(
        div(cls := "cm-footer__brand")(
          // the wordmark is one flex item: no gap between "chess" and ".men"
          // chessmen: the footer logo goes to the chess.men site home, like the header logo.
          a(cls := "cm-footer__logo", href := lila.web.Chessmen.siteUrl.fold("/")(_ + "/"))(logoIcon("cm-footer__icon"), span(wordmark(siteName)))
        ),
        st.nav(cls := "cm-footer__links", aria.label := t("footer.aria"))(
          // chessmen: M-396, short labels; the full wording is the tooltip and what screen readers say
          footerLink("/about", "about", trans.site.about.txt()),
          footerLink("/privacy", "privacy", trans.site.privacy.txt()),
          footerLink("/terms-of-service", "terms", trans.site.termsOfService.txt()),
          footerLink("/source", "source", trans.site.sourceCode.txt()),
          footerLink("/support", "support", t("footer.support")),
          // chessmen: M-393, "Contact us" is a page of the chess.men site (signed-in members write to us there)
          lila.web.Chessmen.siteUrl.map(u => footerLink(s"${u.stripSuffix("/")}/contact", "contact", t("footer.contact"))),
          // chessmen: change or withdraw the analytics consent (TASK #015 phase 1B)
          lila.web.ChessmenAnalytics.active.option(
            footerLink("#", "analytics", t("analytics.settings"))(attr("data-cm-consent-settings") := "")
          )
        ),
        // chessmen: no licence line (Chacha 2026-12-15); the AGPL source stays linked as Source Code above.
        // M-392: the same credit line as on the chess.men site; each part wraps as a whole on a phone
        p(cls := "cm-footer__license cm-footer__sister")(
          span(cls := "cm-footer__part")(
            withFrag(t("footer.builtOn"), a(href := "https://lichess.org/", rel := "noopener")("Lichess")),
            " ·"
          ),
          " ",
          span(cls := "cm-footer__part")(withFrag(t("footer.sister"), a(href := "https://chess.mom/")("chess.mom")))
        )
      )
    )

  def hero(using Translate) =
    st.section(cls := "cm-hero")(
      h1(cls := "cm-hero__title")(t("slogan")),
      p(cls := "cm-hero__sub")(t("hero.sub"))
    )

  /* The play card's four tiles, one per speed (M-149): a matchmaking game with one time control makes it the
   * tile of its speed, kept in the cm_tcs cookie (cm_tcs_dev outside prod) by ui/lobby/src/view/myTimeControls.ts
   * (same rules there). A slot that is not a pool time control of its own speed shows the default: 25+5, 10+5,
   * 5+3, 2+1, all with increment, our philosophy is to enjoy the game. */
  private val slots = List(
    ("25+5", trans.site.classical, "hourglass"),
    ("10+5", trans.site.rapid, "timer"),
    ("5+3", trans.site.blitz, "flame"),
    ("2+1", trans.site.bullet, "zap")
  )
  def tcsCookie: String = if lila.web.Chessmen.isProd then "cm_tcs" else "cm_tcs_dev"
  private def speedIndex(tc: String): Int =
    val total = tc.split('+') match
      case Array(a, b) => (a.toIntOption | 0) * 60 + (b.toIntOption | 0) * 40 // as lib/game clockToSpeed
      case _ => 0
    if total < 180 then 3 else if total < 480 then 2 else if total < 1500 then 1 else 0
  def myTcs(cookie: Option[String], valid: Set[String]): List[String] =
    val parts = cookie.so(_.split('_').toList).toVector
    slots.zipWithIndex.map: (slot, i) =>
      parts.lift(i).filter(tc => valid.contains(tc) && speedIndex(tc) == i) | slot._1

  /* ---------- "Under development" placeholders with a count-up ----------
   * Features that are planned but not built are shown as such (Product Direction §13), with
   * the time since they were put on the list; ui/lobby/src/view/countup.ts keeps it ticking. */
  // since: when the feature was put on the list (Product Direction received 2026-12-12 07:05 EST).
  // The feature name is the text "wip.<key>".
  case class Wip(since: java.time.Instant)

  val wip: Map[String, Wip] = Map(
    "difficulty" -> Wip(java.time.Instant.parse("2026-12-12T12:05:00Z")),
    "opponents" -> Wip(java.time.Instant.parse("2026-12-12T12:05:00Z")),
    "ai" -> Wip(java.time.Instant.parse("2026-12-12T12:05:00Z")),
    "support" -> Wip(java.time.Instant.parse("2026-12-12T13:20:00Z")),
    "login" -> Wip(java.time.Instant.parse("2026-12-12T16:45:00Z")),
    "monthly" -> Wip(java.time.Instant.parse("2026-12-12T13:20:00Z"))
  )

  def countupText(since: java.time.Instant): String =
    val s = math.max(0L, java.time.Duration.between(since, java.time.Instant.now).getSeconds)
    f"${s / 86400}%d d ${s % 86400 / 3600}%02d:${s % 3600 / 60}%02d:${s % 60}%02d"

  def underDevelopment(key: String)(using Translate): Frag =
    wip.get(key).fold(frag()): w =>
      span(cls := "cm-wip", title := t(s"wip.$key"))(
        span(cls := "cm-wip__icon")(icon("clock")),
        span(t("wip.underDevelopment"), " "),
        span(cls := "cm-countup", attr("data-since") := w.since.toString, title := t("wip.since", w.since))(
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
    case _ => img(cls := "cm-login__logo-img", src := "/assets/images/chessmen/provider-chesscom-v2.png", alt := "")

  // questions login.q1..q9, answers login.a1..a9
  private val loginQuestionCount = 9

  private def loginError(code: String)(using Translate): String = code match
    case "cancelled" => t("login.error.cancelled")
    case "no-email" => t("login.error.noEmail")
    case _ => t("login.error.other")

  def loginPage(available: Boolean, error: Option[String] = None)(using Translate) =
    Page(t("login.pageTitle")): // chessmen M-293: the tab title keeps chess.men, the heading has chess\u00b7men
      main(cls := "cm-login")(
        div(cls := "cm-login__card cm-card")(
          logoIcon("cm-login__logo"),
          h1(cls := "cm-login__title")(t("login.title")),
          p(cls := "cm-login__lead")(t("login.lead")),
          error.map(e => p(cls := "cm-login__error", role := "alert")(loginError(e))),
          div(cls := "cm-login__buttons")(
            providers.map: (key, name) =>
              if available then
                a(
                  cls                           := s"cm-login__provider cm-login__provider--$key",
                  href                          := s"/auth/chessmen/start?provider=$key",
                  attr("data-cm-event")  := "sign_up_started", // chessmen: analytics (docs/ANALYTICS.md)
                  attr("data-cm-params") := """{"site_section":"account"}"""
                )(
                  providerLogo(key),
                  span(t("login.continueWith", name))
                )
              else
                button(cls := s"cm-login__provider cm-login__provider--$key", tpe := "button", st.disabled)(
                  providerLogo(key),
                  span(t("login.continueWith", name))
                )
          ),
          (!available).option(p(cls := "cm-login__wip")(underDevelopment("login"))),
          p(cls := "cm-login__guest")(withFrag(t("login.guest"), a(href := "/")(t("login.guestLink"))))
        ),
        st.section(cls := "cm-login__faq", aria.label := t("login.questionsAria"))(
          h2(t("login.questions")),
          (1 to loginQuestionCount).map: i =>
            details(cls := "cm-login__q")(summary(t(s"login.q$i")), p(t(s"login.a$i")))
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
  def supportBox(url: Option[String])(using Translate) =
    st.section(cls := "cm-support", aria.label := t("support.aria"))(
      div(cls := "cm-support__head")(
        span(cls := "cm-support__icon")(icon("heart-handshake")),
        h2(t("support.title")),
        p(cls := "cm-support__accent")(t("support.accent")),
        p(cls := "cm-support__sub")(t("support.sub"))
      ),
      url match
        case None => p(cls := "cm-support__wip")(underDevelopment("support"))
        case Some(_) =>
          // M-288: one-time only; "Monthly" comes back when PayPal subscriptions are set up
          form(cls := "cm-support__form", action := "/support-paypal", method := "get")(
            st.fieldset(cls := "cm-support__amounts")(
              legend(cls := "cm-support__legend")(t("support.amount")),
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
              placeholder := t("support.custom"),
              aria.label := t("support.customAria")
            ),
            button(cls := "button cm-support__submit", tpe := "submit")(t("support.submit")),
            p(cls := "cm-support__note")(t("support.note"))
          )
      ,
      p(cls := "cm-support__foot")(t("support.foot"))
    )

  /* M-288: under the support page's text, outside the payment box */
  def supportSpecial(using Translate) =
    st.section(cls := "cm-support-special")(
      h2(t("support.special.title")),
      p(t("support.special.text"))
    )

  /* ---------- Practice (primary experience) ---------- */

  /* Home page, left column (desktop) or "Practice" tab (phones): one position, its goal, Play, and the two
   * other kinds of practice. TASK #005 phase 2b.1: compact, so Play and the time controls fit the first screen;
   * the "under development" measurements only with chessmen.home-wip. The position changes every minute
   * (ui/lobby/src/view/practiceRefresh.ts), which also updates the board link and the Play button. */
  def practiceFlagship(pos: lila.web.ChessmenPractice.Position)(using Translate) =
    st.section(
      id := "practice",
      cls := "cm-card cm-flagship cm-panel",
      role := "tabpanel",
      aria("labelledby") := "cm-flagship-title"
    )(
      div(cls := "cm-flagship__head")(
        h2(id := "cm-flagship-title")(t("practice.canYouWin")),
        // a new position every minute; paused while the card is hovered; the countdown is a button:
        // click for a new position at once
        pos.apiId.map: id =>
          button(
            tpe := "button",
            cls := "cm-refresh",
            attr("data-id") := id.toString,
            attr("data-now") := t("practice.refreshNow"),
            title := t("practice.refreshTitle"),
            aria("label") := t("practice.refreshAria")
          )("60s")
      ),
      div(cls := "cm-flagship__main")(
        a(
          cls := "cm-flagship__board",
          href := pos.playUrl,
          aria.label := t("practice.playAria", pos.name),
          attr("data-cm-event") := "featured_position_selected",
          attr("data-cm-params") := s"""{"practice_type":"${pos.analyticsType}","entry_point":"home"}"""
        )(
          chessgroundMini(pos.board, pos.color)(div)
        ),
        div(cls := "cm-flagship__body")(
          // chessmen: a curated collection's puzzle (TASK #018) carries a small label; practiceRefresh.ts shows or
          // hides it when the card changes position
          p(
            cls := "cm-flagship__collection",
            (!pos.isPuzzle).option(attr("hidden") := "hidden")
          )(span(cls := "cm-collection-label")(pos.collectionLabel.filter(_ => pos.isPuzzle).getOrElse(""))),
          p(cls := "cm-flagship__objective")(
            strong(cls := "cm-flagship__goal")(pos.objective),
            br,
            span(cls := "cm-flagship__name")(pos.name)
          ),
          lila.web.Chessmen.homeWip.option(
            dl(cls := "cm-measures")(
              div(
                dt(t("practice.difficulty")),
                dd(pos.difficulty.fold(underDevelopment("difficulty"))(d => strong(d.toString)))
              ),
              div(
                dt(t("practice.aiPlayer")),
                dd(strong(pos.aiPlayer), " ", underDevelopment("opponents"))
              )
            )
          ),
          a(
            cls := "button cm-button-lg cm-flagship__play",
            href := pos.playUrl,
            // chessmen: analytics (TASK #015 phase 1B, chessmen-analytics.js reads data-cm-event on click)
            attr("data-cm-event") := "featured_position_selected",
            attr("data-cm-params") := s"""{"practice_type":"${pos.analyticsType}","entry_point":"home"}"""
          )(
            icon("play"),
            span(cls := "cm-flagship__play-text")(t(if pos.isPuzzle then "practice.tryPuzzle" else "practice.play"))
          ),
          ul(cls := "cm-flagship__more")(
            li(a(href := "/position/next?goal=save")(icon("life-buoy"), t("practice.surviveShort"))),
            li(a(href := "/position/next?goal=draw")(icon("scale"), t("practice.holdShort")))
          )
        )
      )
    )

  /* Home card with queen odds instead of a winning position (TASK #027 phase 1.2, dev only): the same card, the
   * normal start without the computer's queen, seen from the visitor's (random) colour. Play opens /queen-odds with
   * that colour chosen; the game starts only when the visitor picks a clock there. The countdown stays: the next
   * card is a winning position again (practiceRefresh.ts, which also sends "featured_position_shown": data-qo). */
  def queenOddsFlagship(hero: lila.web.ChessmenPractice.QueenOddsHero)(using Translate) =
    val params = """{"practice_type":"queen_odds","entry_point":"home"}"""
    st.section(
      id := "practice",
      cls := "cm-card cm-flagship cm-panel cm-flagship--qo",
      role := "tabpanel",
      aria("labelledby") := "cm-flagship-title"
    )(
      div(cls := "cm-flagship__head")(
        h2(id := "cm-flagship-title")(t("practice.qo.title")),
        button(
          tpe := "button",
          cls := "cm-refresh",
          attr("data-id") := "0",
          attr("data-qo") := "1",
          attr("data-now") := t("practice.refreshNow"),
          title := t("practice.refreshTitle"),
          aria("label") := t("practice.refreshAria")
        )("60s")
      ),
      div(cls := "cm-flagship__main")(
        a(
          cls := "cm-flagship__board",
          href := hero.playUrl,
          aria.label := t("practice.qo.title"),
          attr("data-cm-event") := "featured_position_selected",
          attr("data-cm-params") := params
        )(
          chessgroundMini(hero.board, hero.color)(div)
        ),
        div(cls := "cm-flagship__body")(
          p(cls := "cm-flagship__collection", attr("hidden") := "hidden")(span(cls := "cm-collection-label")),
          p(cls := "cm-flagship__objective")(
            strong(cls := "cm-flagship__goal")(t("practice.qo.objective")),
            br,
            span(cls := "cm-flagship__name")(t("practice.qo.name"))
          ),
          a(
            cls := "button cm-button-lg cm-flagship__play",
            href := hero.playUrl,
            attr("data-cm-event") := "featured_position_selected",
            attr("data-cm-params") := params
          )(
            icon("play"),
            span(cls := "cm-flagship__play-text")(t("practice.play"))
          ),
          ul(cls := "cm-flagship__more")(
            li(a(href := "/position/next?goal=save")(icon("life-buoy"), t("practice.surviveShort"))),
            li(a(href := "/position/next?goal=draw")(icon("scale"), t("practice.holdShort")))
          )
        )
      )
    )

  /* Home page, phones and tablets: two tabs under the headline (app/views/home.scala). ui/lobby/src/lobby.inline.ts
   * (inline at the end of the page) picks the tab: a link to play (#pool/…, #play, #more, #friend) or
   * #practice wins, else the tab the visitor last chose (localStorage), else Practice. Clicks:
   * ui/lobby/src/view/homeTabs.ts. Desktop shows both columns and hides the tabs. */
  def homeTabs(using Translate) =
    div(cls := "cm-tabs", role := "tablist", aria.label := t("home.tabs"))(
      button(
        id := "cm-tab-practice",
        tpe := "button",
        role := "tab",
        aria("controls") := "practice",
        aria("selected") := "true",
        attr("data-tab") := "practice"
      )(icon("trophy"), t("home.tab.practice")),
      button(
        id := "cm-tab-play",
        tpe := "button",
        role := "tab",
        aria("controls") := "play",
        aria("selected") := "false",
        tabindex := -1,
        attr("data-tab") := "play"
      )(icon("swords"), t("home.tab.play"))
    )

  // built 2026-12-12 (were "under development"): a random drawn / losing position from the collection
  def practiceMore(using Translate) =
    st.section(cls := "cm-more-practice", aria.label := t("practice.moreAria"))(
      linkCard("life-buoy", t("practice.saveTitle"), t("practice.saveText"), "/position/next?goal=save"),
      linkCard("scale", t("practice.holdTitle"), t("practice.holdText"), "/position/next?goal=draw")
    )

  private def linkCard(iconName: String, title: String, text: String, url: String) =
    a(cls := "cm-option cm-option--link", href := url)(
      span(cls := "cm-option__icon")(icon(iconName)),
      span(cls := "cm-option__text")(
        span(cls := "cm-option__title")(title),
        span(cls := "cm-option__sub")(text)
      )
    )

  private def wipCard(iconName: String, title: String, text: String, key: String)(using Translate) =
    div(cls := "cm-wip-card", aria("disabled") := "true")(
      span(cls := "cm-option__icon")(icon(iconName)),
      span(cls := "cm-option__text")(
        span(cls := "cm-option__title")(title),
        span(cls := "cm-option__sub")(text),
        underDevelopment(key)
      )
    )

  /* Texts of the home page for ui/lobby (view/main.ts, view/table.ts, view/practiceRefresh.ts) */
  def lobbyText(using Translate): JsObject = lila.web.ChessmenText.forJs("play.", "wip.underDevelopment")

  /* ---------- Practice page (/position/:id): played against the chess.men practice API ----------
   * The board is driven by ui/bits/src/bits.chessmenPractice.ts; moves go to lila (/position/move),
   * which forwards them to the API. Visitors play it out: no hints, no evaluation during the game. */
  def practicePage(pos: lila.web.ChessmenPractice.Position, apiPosition: JsObject)(using Translate) =
    Page(pos.title)
      // chessmen: Stockfish (WebAssembly) runs in the browser: it plays the engine positions, and in the
      // tablebase positions it chooses among the moves the tablebase allows
      .csp(_.withWebAssembly)
      .js(
        PageModule(
          "bits.chessmenPractice",
          Json.obj(
            "position" -> apiPosition,
            "moveUrl" -> "/position/move",
            // chessmen analytics (TASK #015): the exercise's kind and topic key, nothing about the position
            "analytics" -> Json
              .obj("practice_type" -> pos.analyticsType)
              .add("practice_topic" -> pos.analyticsTopic),
            "text" -> lila.web.ChessmenText.forJs(
              "practice.yourMove",
              "practice.progress",
              "practice.survival.",
              "practice.thinking",
              "practice.resting",
              "practice.refused",
              "practice.over",
              "practice.promotion",
              "practice.piece.",
              "practice.outcome.",
              "practice.puzzleReset",
              "practice.solvedCheer",
              "practice.remember.",
              "practice.engineFailed"
            )
          )
        )
      ):
        main(cls := "cm-practice-page")(
          div(cls := "cm-practice-page__board")(div(cls := "cg-wrap is2d cm-practice-board")),
          div(cls := "cm-practice-page__side")(
            // chessmen: a collection puzzle (TASK #018) shows the collection's label, the exact objective and
            // nothing else: no evaluation, difficulty, AI Player, hints or solution
            if pos.isPuzzle then p(cls := "cm-eyebrow")(span(cls := "cm-collection-label")(pos.collectionLabel | pos.name))
            else p(cls := "cm-eyebrow")(pos.kind),
            h1(cls := "cm-practice-page__title")(pos.title),
            p(cls := "cm-flagship__objective")(strong(pos.objective), (!pos.isPuzzle).option(frag(" ", span(pos.name)))),
            (!pos.isPuzzle).option(dl(cls := "cm-measures")(
              div(
                dt(t("practice.startingEvaluation")),
                dd(
                  strong(pos.evaluation),
                  span(cls := "cm-measures__note")(s" (${pos.evaluationSource})"),
                  // engine positions: the engine number, hidden until asked for
                  pos.engineNumber.map: n =>
                    details(cls := "cm-measures__engine")(summary(t("practice.engineNumber")), span(n))
                )
              ),
              div(
                dt(t("practice.difficulty")),
                dd(pos.difficulty.fold(underDevelopment("difficulty"))(d => strong(d.toString)))
              ),
              div(
                dt(t("practice.aiPlayer")),
                dd(
                  strong(pos.aiPlayer),
                  div(cls := "cm-measures__more")(t("practice.choiceOfStrength"), " ", underDevelopment("opponents"))
                )
              )
            )),
            p(cls := "cm-practice-page__status", role := "status", aria("live") := "polite")(t("practice.yourMove")),
            // chessmen: Survival result (2026-12-14), filled by the page script at the end of the game
            div(cls := "cm-practice-page__result", attr("hidden") := "hidden", aria("live") := "polite"),
            st.section(cls := "cm-practice-page__moves", aria.label := t("practice.moves"))(
              h2(cls := "cm-practice-page__moves-title")(t("practice.moves")),
              ol(cls := "cm-practice-page__movelist")
            ),
            div(cls := "cm-practice-page__actions")(
              button(cls := "button button-metal cm-practice-restart", tpe := "button")(
                t(if pos.isPuzzle then "practice.tryAgain" else "practice.restart")
              ),
              a(
                cls := "button cm-practice-next",
                // chessmen: a puzzle's "Another puzzle" stays in its collection (TASK #025)
                href := s"/position/next?goal=${pos.goalKey}&exclude=${~pos.apiId}" +
                  pos.topicKey.filter(_ => pos.isPuzzle).fold("")(k => s"&collection=$k"),
                attr("data-cm-event") := "practice_next_selected",
                attr("data-cm-params") := s"""{"practice_type":"${pos.analyticsType}","entry_point":"practice_page"}"""
              )(
                t(if pos.isPuzzle then "practice.nextPuzzle" else "practice.next")
              )
            ),
            p(cls := "cm-flagship__hint")(
              t(
                if pos.isPuzzle then "practice.hintPuzzle"
                else if pos.engine.isDefined then "practice.hintEngine"
                else "practice.hintApi"
              )
            )
          )
        )

  /* ---------- Play with Artificial Intelligence (/ai, TASK #011) ----------
   * Stockfish (WebAssembly) runs in the visitor's browser and lists its best moves; Chess Intelligence in tbase
   * chooses one for the chosen AI Playing Strength (lila-fork/docs/CHESS_INTELLIGENCE.md). The board is driven by
   * ui/bits/src/bits.chessmenAi.ts; lila only forwards (/ai/session, /ai/move). No evaluation is shown. */
  /* chessmen: M-389, today's puzzles or endgames are used (the chess.men site decides): one calm sentence, no
   * advertising. kind: "puzzles" or "endgames"; limit: the number for the sentence. */
  def practiceLimitPage(kind: String, limit: Int)(using Translate) =
    Page(t("practice.limit.title")):
      main(cls := "cm-practice-page cm-limit-page")(
        div(cls := "cm-practice-page__side")(
          h1(cls := "cm-practice-page__title")(t("practice.limit.title")),
          p(cls := "cm-limit-page__text")(t(s"practice.limit.$kind", limit.toString)),
          div(cls := "cm-practice-page__actions")(a(cls := "button", href := "/")(t("practice.limit.home")))
        )
      )

  def aiPage(using Translate) =
    val strengths = List("beginner", "casual", "intermediate", "advanced", "expert")
    Page(t("ai.title"))
      .csp(_.withWebAssembly)
      .js(
        PageModule(
          "bits.chessmenAi",
          Json.obj(
            "sessionUrl" -> "/ai/session",
            "moveUrl" -> "/ai/move",
            "text" -> lila.web.ChessmenText.forJs(
              "practice.yourMove",
              "practice.thinking",
              "practice.promotion",
              "practice.piece.",
              "practice.engineFailed",
              "ai."
            )
          )
        )
      ):
        main(cls := "cm-practice-page cm-ai-page")(
          div(cls := "cm-practice-page__board")(div(cls := "cg-wrap is2d cm-practice-board")),
          div(cls := "cm-practice-page__side")(
            p(cls := "cm-eyebrow")(t("ai.eyebrow")),
            h1(cls := "cm-practice-page__title")(t("ai.title")),
            p(cls := "cm-ai-page__intro")(t("ai.intro")),
            div(cls := "cm-ai-page__settings")(
              label(cls := "cm-ai-page__field")(
                span(t("ai.strength")),
                st.select(cls := "cm-ai-strength")(
                  strengths.map(k => st.option(value := k, (k == "casual").option(st.selected))(t(s"ai.strength.$k")))
                )
              ),
              label(cls := "cm-ai-page__field")(
                span(t("ai.color")),
                st.select(cls := "cm-ai-color")(
                  st.option(value := "white", st.selected)(t("ai.color.white")),
                  st.option(value := "black")(t("ai.color.black")),
                  st.option(value := "random")(t("ai.color.random"))
                )
              )
            ),
            div(cls := "cm-practice-page__actions")(
              button(cls := "button cm-ai-new", tpe := "button")(t("ai.newGame")),
              button(cls := "button button-metal cm-ai-takeback", tpe := "button", st.disabled)(t("ai.takeback"))
            ),
            p(cls := "cm-practice-page__status", role := "status", aria("live") := "polite")(t("ai.starting")),
            div(cls := "cm-ai-page__retry", attr("hidden") := "hidden")(
              span(cls := "cm-ai-page__retry-text"),
              button(cls := "button cm-ai-retry", tpe := "button")(t("ai.retry"))
            ),
            st.section(cls := "cm-practice-page__moves", aria.label := t("practice.moves"))(
              h2(cls := "cm-practice-page__moves-title")(t("practice.moves")),
              ol(cls := "cm-practice-page__movelist")
            ),
            p(cls := "cm-flagship__hint")(t("ai.hint"))
          )
        )

  /* ---------- Queen odds (/queen-odds, TASK #027, dev only): a real lila game against the AI Player ----------
   * lila-fork/docs/QUEEN_ODDS.md. The form posts to /queen-odds; the game page is lila's normal round page. */
  // color: preselected colour (white, random, black; the home card sends the colour its board shows);
  // from: where the visitor came from (hero = the home card, menu otherwise), carried to the game for analytics
  def queenOddsPage(busy: Boolean, color: String = "white", from: String = "menu")(using Translate) =
    def choice(group: String, v: String, label: String, checked: Boolean) =
      st.label(cls := "cm-qo__choice")(
        input(tpe := "radio", name := group, value := v, checked.option(st.checked)),
        span(label)
      )
    Page(t("qo.title")):
      main(cls := "page-small box box-pad cm-qo-page")(
        p(cls := "cm-eyebrow")(t("qo.menu")),
        h1(cls := "box__top")(t("qo.title")),
        p(cls := "cm-qo__intro")(strong(t("qo.intro"))),
        p(t("qo.detail")),
        busy.option(p(cls := "cm-qo__busy", role := "alert")(t("qo.busy"))),
        form(cls := "cm-qo__form", action := "/queen-odds", method := "post")(
          input(tpe := "hidden", name := "from", value := from),
          st.fieldset(
            st.legend(t("qo.color")),
            choice("color", "white", t("qo.color.white"), checked = color == "white"),
            choice("color", "random", t("qo.color.random"), checked = color == "random"),
            choice("color", "black", t("qo.color.black"), checked = color == "black")
          ),
          st.fieldset(
            st.legend(t("qo.time")),
            lila.core.chessmenAi.queenOdds.clocks.map: (m, i) =>
              choice("tc", s"$m+$i", s"$m+$i", checked = m == 5)
          ),
          button(cls := "button button-fat", tpe := "submit")(t("qo.play"))
        ),
        p(cls := "cm-qo__dev")(em(t("qo.dev")))
      )

  /* CM-P051: drain mode's note on every page (no new games for a moment) */
  def drainBanner(using Translate): Frag =
    div(
      cls := "cm-drain",
      role := "status",
      style := "background:#fff4ce;color:#4a3800;padding:.6em 1em;text-align:center;font-weight:600"
    )(t("drain.note"))

  /* CM-P051: the admin page of drain mode (/chessmen/drain): the switch and the running games. English (admins). */
  def drainPage(on: Boolean, running: Int, file: Option[String])(using Translate) =
    Page("Drain mode"):
      main(cls := "page-small box box-pad")(
        h1(cls := "box__top")("Drain mode (safe restart)"),
        p(
          "Now: ",
          strong(if on then "ON: no new games" else "off: games start normally"),
          ". Running games: ",
          strong(running.toString),
          "."
        ),
        p(
          "While on, Quick Pairing, AI games, friend challenges, rematches and assignments do not start; running games ",
          "go on and every page shows a short note. The update scripts switch it on, wait for 0 running games, ",
          "restart and switch it off."
        ),
        file.fold(p(em("No flag file configured (chessmen.drain.file): this switch lasts until the next restart.")))(f =>
          p(em(s"Flag file: $f"))
        ),
        form(action := s"/chessmen/drain?on=${if on then "0" else "1"}", method := "post")(
          button(cls := "button", tpe := "submit")(if on then "Reopen: games start again" else "Drain: no new games")
        )
      )

  /* CM-P028: a CHARACTER game against the AI Player (/ai?character=<id>), testers only: the colour and the
   * clock. Posts to Setup.character. Texts: character.* and ai.color.* (CM-P050); the character's name (id)
   * is not translated. */
  def characterPage(id: String, busy: Boolean)(using Translate) =
    def choice(group: String, v: String, label: String, checked: Boolean) =
      st.label(cls := "cm-qo__choice")(
        input(tpe := "radio", name := group, value := v, checked.option(st.checked)),
        span(label)
      )
    Page(t("character.title", id)):
      main(cls := "page-small box box-pad cm-qo-page cm-character-page")(
        p(cls := "cm-eyebrow")(t("character.eyebrow")),
        h1(cls := "box__top")(t("character.title", id)),
        p(cls := "cm-qo__intro")(strong(t("character.intro", id))),
        busy.option(p(cls := "cm-qo__busy", role := "alert")(t("character.busy"))),
        form(cls := "cm-qo__form", action := "/ai/character", method := "post")(
          input(tpe := "hidden", name := "id", value := id),
          st.fieldset(
            st.legend(t("ai.color")),
            choice("color", "white", t("ai.color.white"), checked = false),
            choice("color", "random", t("ai.color.random"), checked = true),
            choice("color", "black", t("ai.color.black"), checked = false)
          ),
          st.fieldset(
            st.legend(t("character.timeControl")),
            lila.core.chessmenAi.Character.clocks.map: (m, i) =>
              choice("tc", s"$m+$i", s"$m+$i", checked = m == 3 && i == 2)
          ),
          button(cls := "button button-fat", tpe := "submit")(t("character.play"))
        ),
        p(cls := "cm-qo__dev")(em(t("character.note")))
      )

  /* ---------- Lesson page (/lesson/:key): a lesson's chapters, played against the lesson player in tbase ----------
   * docs/LESSON_PLAYER.md. The board is driven by ui/bits/src/bits.chessmenLesson.ts; moves go to lila
   * (/lesson/move), which forwards them to tbase. Only "play" chapters are played here so far. */
  def lessonPage(lesson: JsObject, chapter: Option[String], lang: String)(using Translate) =
    val title = (lesson \ "title").asOpt[String].filter(_.nonEmpty) | t("lesson.untitled")
    val author = (lesson \ "author").asOpt[String].filter(_.nonEmpty)
    val chapters = (lesson \ "chapters").asOpt[List[JsObject]].orZero
    Page(title)
      .csp(_.withWebAssembly) // Stockfish (WebAssembly) in the browser, when the lesson asks for it
      .js(
        PageModule(
          "bits.chessmenLesson",
          Json
            .obj(
              "lesson" -> lesson,
              "lang" -> lang,
              "moveUrl" -> "/lesson/move",
              "text" -> lila.web.ChessmenText.forJs(
                "practice.yourMove",
                "practice.thinking",
                "practice.resting",
                "practice.refused",
                "practice.over",
                "practice.promotion",
                "practice.piece.",
                "practice.outcome.",
                "practice.engineFailed",
                "lesson."
              )
            ) ++ chapter.fold(Json.obj())(c => Json.obj("chapter" -> c))
        )
      ):
        main(cls := "cm-practice-page cm-lesson-page")(
          div(cls := "cm-practice-page__board")(div(cls := "cg-wrap is2d cm-practice-board")),
          div(cls := "cm-practice-page__side")(
            p(cls := "cm-eyebrow")(t("lesson.eyebrow")),
            h1(cls := "cm-practice-page__title")(title),
            author.map(a => p(cls := "cm-lesson__author")(t("lesson.by", a))),
            st.nav(cls := "cm-lesson__chapters", aria.label := t("lesson.chapters"))(
              ol(
                chapters.map: c =>
                  val id = (c \ "id").asOpt[String] | ""
                  val playable = (c \ "kind").asOpt[String].contains("play") && (c \ "student").asOpt[String].isDefined
                  li(
                    button(
                      tpe := "button",
                      cls := "cm-lesson__chapter",
                      attr("data-chapter") := id,
                      (!playable).option(st.disabled)
                    )(
                      (c \ "title").asOpt[String].filter(_.nonEmpty) | id,
                      (!playable).option(span(cls := "cm-lesson__soon")(" · ", t("lesson.soon")))
                    )
                  )
              )
            ),
            h2(cls := "cm-lesson__chapter-title")(),
            p(cls := "cm-lesson__intro")(),
            p(cls := "cm-flagship__objective")(strong(cls := "cm-lesson__goal")()),
            p(cls := "cm-practice-page__status", role := "status", aria("live") := "polite")(t("practice.yourMove")),
            st.section(cls := "cm-practice-page__moves", aria.label := t("practice.moves"))(
              h2(cls := "cm-practice-page__moves-title")(t("practice.moves")),
              ol(cls := "cm-practice-page__movelist")
            ),
            div(cls := "cm-practice-page__actions")(
              button(cls := "button button-metal cm-practice-restart", tpe := "button")(t("practice.restart"))
            ),
            p(cls := "cm-flagship__hint")(t("lesson.hint"))
          )
        )

  /* ---------- Play a game ---------- */

  /* The play card. `content` is the lobby app placeholder, or a message when the player
   * cannot start a game (current game, playban). */
  def playCard(content: Frag*)(using Translate) =
    st.section(
      id := "play",
      cls := "cm-card cm-play cm-panel",
      role := "tabpanel",
      aria("labelledby") := "cm-play-title"
    )(
      div(cls := "cm-card__head")(
        h2(id := "cm-play-title")(t("play.title")),
        p(t("play.sub"))
      ),
      content
    )

  /* Placeholder of the lobby app, same layout as ui/lobby/src/view/main.ts to avoid a jump. */
  def appPlaceholder(tcs: List[String])(using Translate) =
    div(cls := "lobby__app cm-app")(
      div(cls := "cm-presets")(
        tcs.zip(slots).map: (clock, slot) =>
          val (_, speed, iconName) = slot
          button(cls := "cm-preset", tpe := "button", st.disabled)(
            span(cls := "cm-icon-wrap")(icon(iconName)),
            span(cls := "cm-preset__name")(speed()),
            span(cls := "cm-preset__clock")(clock)
          )
      ),
      p(cls := "cm-searching"),
      div(cls := "cm-play-actions")(
        button(cls := "cm-more-toggle", tpe := "button", st.disabled)(
          span(t("play.moreTimeControls")),
          span(cls := "cm-icon-wrap")(icon("chevron-down"))
        )
      )
    )

  /* Play against the computer, when it exists. Rendered again by ui/lobby/src/view/table.ts.
   * (Challenge a friend has its own card: friendCard.) */
  def secondaryPlaceholder(aiOpponent: Boolean)(using Translate) =
    div(cls := "lobby__table cm-secondary")(
      // Chess Intelligence (TASK #011): a link to /ai, before the fishnet AI Player
      if lila.web.Chessmen.aiPlay then
        a(cls := "cm-option", href := "/ai")(
          span(cls := "cm-option__icon")(icon("bot")),
          span(cls := "cm-option__text")(
            span(cls := "cm-option__title")(t("play.aiTitle")),
            span(cls := "cm-option__sub")(t("play.aiText"))
          )
        )
      else if aiOpponent then optionCard("bot", t("play.aiTitle"), t("play.aiText"))
      else if lila.web.Chessmen.homeWip then wipCard("bot", t("play.aiTitle"), t("play.aiText"), "ai")
      else frag()
    )

  private def optionCard(iconName: String, title: Frag, text: String) =
    button(cls := "cm-option", tpe := "button", st.disabled)(
      span(cls := "cm-option__icon")(icon(iconName)),
      span(cls := "cm-option__text")(
        span(cls := "cm-option__title")(title),
        span(cls := "cm-option__sub")(text)
      )
    )

  /* ---------- My games (Chacha 2026-12-15; redesigned in TASK #017) ---------- */

  /* chessmen: M-246, a game's title as the reader sees it: our own code in the reader's language, free text as typed
   * (scalatags escapes it). None: no title, or a code without a text. */
  def gameTitle(g: lila.core.game.Game)(using Translate): Option[String] =
    g.metadata.title.flatMap: title =>
      lila.core.game.ChessmenTitle.codeOf(title) match
        case Some(full) =>
          val code = full.takeWhile(_ != ':') // M-296: "study:<study>:<chapter>"
          Option.when(lila.web.ChessmenText.has(s"gametitle.$code"))(t(s"gametitle.$code"))
        case None => title.some

  /* The signed-in player's own games, newest first, 20 a page (controllers.Main.myGames), with filters by
   * result, speed and colour (lila.game.ChessmenMyGames). Each game is one row, a link: a small board with the
   * final position from the player's side, time control and date, both players by their per-game alias (the
   * player's own marked "(you)"), the result from the player's side, moves, and Review game / Continue game.
   * Never shown: ratings, account numbers, rated/casual, and whether the opponent was an AI Player (TASK #017).
   * Dates are written in the visitor's own time zone by ui/bits/src/bits.chessmenMyGames.ts. */
  /* M-351: what the chess.men site adds to My games (lila.web.ChessmenMyGamesInfo): the player's own titles, the opening
   * names of this page's games (the title when there is no other), the games reviewed with Chessmen AI (marked and
   * filterable only with the tab), and newestOnly = the limit when older finished games are hidden. site: the chess.men
   * site, which saves a new title (the pencil, ui/bits/src/bits.chessmenMyGames.ts). */
  case class MyGamesExtra(
      titles: Map[String, String] = Map.empty,
      openings: Map[String, String] = Map.empty,
      reviewed: Set[String] = Set.empty,
      tab: Boolean = false,
      newestOnly: Option[Int] = None,
      site: Option[String] = None,
      students: List[(String, String)] = Nil, // M-386: (number, name) of a coach's visible students, by name
      studentSides: Map[String, StudentSide] = Map.empty // M-386: game id -> the student it is shown for
  )
  /* M-386: a student's game in My games: seen from that student's side, with their name as a small label */
  case class StudentSide(color: _root_.chess.Color, number: String, name: String)

  def myGames(
      pager: scalalib.paginator.Paginator[lila.core.game.Game],
      me: lila.core.userId.UserId,
      filter: List[(String, String)], // the active filters, checked (lila.game.ChessmenMyGames.Filter.query)
      studyLinks: Set[String] = Set.empty, // M-296: "study:chapter" of games from a study the player may still open
      extra: MyGamesExtra = MyGamesExtra()
  )(using Translate) =
    import _root_.chess.Status
    val current = filter.toMap
    def url(page: Int): String =
      val q = filter ++ (page > 1).option("page" -> page.toString).toList
      if q.isEmpty then "/my-games" else q.map((k, v) => s"$k=$v").mkString("/my-games?", "&", "")
    def result(g: lila.core.game.Game, color: _root_.chess.Color): (String, String) =
      if g.aborted then ("aborted", t("mygames.aborted"))
      else if !g.finished then ("playing", t("mygames.playing"))
      else
        g.winnerColor match
          case Some(c) if c == color => ("won", t("mygames.won"))
          case Some(_) => ("lost", t("mygames.lost"))
          case None => ("draw", t("mygames.draw"))
    def reason(g: lila.core.game.Game): Option[String] =
      g.status match
        case Status.Mate => t("mygames.end.mate").some
        case Status.Resign => t("mygames.end.resign").some
        case Status.Outoftime => t("mygames.end.time").some
        case Status.Timeout => t("mygames.end.left").some
        case Status.Stalemate => t("mygames.end.stalemate").some
        case Status.Draw => t("mygames.end.agreed").some
        case Status.NoStart => t("mygames.end.noStart").some
        case Status.InsufficientMaterialClaim => t("mygames.end.insufficient").some
        case _ => none
    def speedIcon(sp: _root_.chess.Speed): Icon = sp match
      case _root_.chess.Speed.UltraBullet | _root_.chess.Speed.Bullet => Icon.Bullet
      case _root_.chess.Speed.Blitz => Icon.FlameBlitz
      case _root_.chess.Speed.Rapid => Icon.Rabbit
      case _ => Icon.Turtle
    def speedName(sp: _root_.chess.Speed): String = sp match
      case _root_.chess.Speed.UltraBullet | _root_.chess.Speed.Bullet => t("mygames.speed.bullet")
      case _root_.chess.Speed.Blitz => t("mygames.speed.blitz")
      case _root_.chess.Speed.Rapid => t("mygames.speed.rapid")
      case _root_.chess.Speed.Classical => t("mygames.speed.classical")
      case _ => t("mygames.speed.unlimited")
    val utc = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(java.time.ZoneOffset.UTC)
    def row(g: lila.core.game.Game) =
      val student = extra.studentSides.get(g.id.value)
      student.map(_.color).orElse(g.player(me).map(_.color)).map: color =>
        val (kind, label) = result(g, color)
        // finished: the public replay and analysis from the player's side (no private player link);
        // still being played: the player's own game page
        val playing = g.playable && !g.finishedOrAborted
        val href = if playing then s"/${g.fullIdOf(color)}" else s"/${g.id}/${color.name}"
        val moves = (g.playedPlies.value + 1) / 2
        def side(c: _root_.chess.Color) =
          val pl = g.player(c)
          div(cls := "cm-mg__player")(
            span(cls := s"cm-mg__swatch cm-mg__swatch--${c.name}", aria.hidden := "true"),
            span(cls := "cm-mg__name")(
              // the alias of that game; an AI Player keeps its alias here too (never marked as AI)
              lila.core.chessmen.alias(pl.id.value, c.white),
              // M-386: "(you)" only on the viewer's own side (in a student's game: never the student's side)
              pl.userId.contains(me).option(span(cls := "cm-you"))
            )
          )
        // M-296: a game from "Play it out" in a study: a link back to its chapter (M-368: inside its own box)
        val back = g.metadata.title
          .flatMap(lila.core.game.ChessmenTitle.studyOf)
          .filter((s, c) => studyLinks(s"$s:$c"))
          .map: (s, c) =>
            a(cls := "cm-mg__study", st.href := s"/study/$s/$c")(t("finish.backToStudy"))
        // M-351: the player's own title, else the finish title (M-246), else the opening name.
        // M-368: the opening name always on its own line under the title (not repeated when it is the title)
        val opening = extra.openings.get(g.id.value)
        val fallback = gameTitle(g).orElse(opening)
        val title = extra.titles.get(g.id.value).orElse(fallback)
        val isReviewed = extra.tab && extra.reviewed(g.id.value)
        // M-368: the pencil right beside the title, inside the box; no title at all: "Add a title" beside it
        val rename = extra.site.map: _ =>
          button(
            cls := s"cm-mg__rename${title.isEmpty.so(" cm-mg__rename--add")}",
            tpe := "button",
            dataIcon := Icon.Pencil,
            attr("data-game") := g.id.value,
            attr("data-title") := extra.titles.getOrElse(g.id.value, ""),
            attr("data-default") := fallback.getOrElse(""),
            attr("data-opening") := opening.getOrElse(""),
            student.map(x => attr("data-student") := x.number),
            student.map(x => attr("data-student-name") := x.name),
            st.title := t("mygames.rename"),
            aria.label := t("mygames.rename")
          )(span(cls := "cm-mg__add")(t("mygames.rename.add")))
        val action = if playing then t("mygames.continue") else t("mygames.review")
        // M-368: the box is a block with one link over all of it (no button inside a link); the title line, the
        // pencil, the rename field and "Back to the study" lie above that link, so they never open the game
        div(cls := s"cm-mg__row cm-mg__row--$kind", attr("data-game") := g.id.value)(
          a(
            cls := "cm-mg__link",
            st.href := href,
            aria.label := title.fold(action)(x => s"$x · $action")
          ),
          chessgroundMini(
            _root_.chess.format.Fen.writeBoard(g.position),
            color,
            g.history.lastMove
          )(span(cls := "cm-mg__board")),
          div(cls := "cm-mg__when")(
            (title.isDefined || rename.isDefined).option(
              div(cls := "cm-mg__titleline")(
                span(cls := "cm-mg__gametitle", attr("data-game") := g.id.value)(title.getOrElse("")), // M-246, M-351
                rename
              )
            ),
            div(cls := "cm-mg__opening")(opening.filterNot(o => title.contains(o)).getOrElse("")),
            div(cls := "cm-mg__tc", dataIcon := speedIcon(g.speed))(
              g.clock.fold("")(c => s"${c.config.show} · "),
              speedName(g.speed)
            ),
            tag("time")(cls := "cm-mg__date", attr("datetime") := g.createdAt.toString)(
              utc.format(g.createdAt)
            ),
            back
          ),
          div(cls := "cm-mg__players")(
            student.map(x => div(cls := "cm-mg__student")(span(x.name))), // M-386: whose game it is
            side(_root_.chess.White),
            side(_root_.chess.Black)
          ),
          div(cls := s"cm-mg__result cm-mg__result--$kind")(
            strong(label),
            reason(g).map(r => span(cls := "cm-mg__reason")(r)),
            isReviewed.option(span(cls := "cm-mg__reviewed", dataIcon := Icon.Checkmark)(t("mygames.reviewed")))
          ),
          div(cls := "cm-mg__moves")(
            if moves == 1 then t("mygames.oneMove") else t("mygames.nMoves", moves)
          ),
          div(cls := "cm-mg__action")(action, span(aria.hidden := "true")(" →"))
        )
    def select(name: String, current: Option[String], options: List[(String, String)]) =
      st.select(st.name := name, cls := "cm-mg__select", aria.label := options.head._2)(
        options.map: (value, text) =>
          st.option(st.value := value, (current.getOrElse("") == value).option(st.selected))(text)
      )
    // M-386: whose games: own (default), all students, one student; a plain list here, a combo box with typing from
    // ui/bits/src/bits.chessmenMyGames.ts (only members with students see it)
    val whoSelect = extra.students.nonEmpty.option(
      st.select(st.name := "who", cls := "cm-mg__select cm-mg__who", aria.label := t("mygames.who.label"))(
        (("" -> t("mygames.who.own")) :: ("students" -> t("mygames.who.students")) :: extra.students).map: (value, text) =>
          st.option(st.value := value, (current.getOrElse("who", "") == value).option(st.selected))(text)
      )
    )
    val filters =
      form(cls := "cm-mg__filters", action := "/my-games", method := "get")(
        whoSelect,
        select(
          "result",
          current.get("result"),
          List(
            "" -> t("mygames.filter.allResults"),
            "won" -> t("mygames.won"),
            "lost" -> t("mygames.lost"),
            "draw" -> t("mygames.draw"),
            "aborted" -> t("mygames.aborted")
          )
        ),
        select(
          "speed",
          current.get("speed"),
          ("" -> t("mygames.filter.allSpeeds")) ::
            List(_root_.chess.Speed.Bullet, _root_.chess.Speed.Blitz, _root_.chess.Speed.Rapid, _root_.chess.Speed.Classical)
              .map(sp => sp.name.toLowerCase -> speedName(sp))
        ),
        select(
          "color",
          current.get("color"),
          List(
            "" -> t("mygames.filter.bothColors"),
            "white" -> t("mygames.filter.white"),
            "black" -> t("mygames.filter.black")
          )
        ),
        // M-351: only the games reviewed with Chessmen AI (members with the tab)
        extra.tab.option(
          select(
            "reviewed",
            current.get("reviewed"),
            List("" -> t("mygames.filter.allGames"), "1" -> t("mygames.filter.reviewed"))
          )
        ),
        button(cls := "button button-empty cm-mg__apply", tpe := "submit")(t("mygames.filter.apply")),
        (filter.nonEmpty).option(a(cls := "cm-mg__clear", href := "/my-games")(t("mygames.filter.clear")))
      )
    def pagination =
      val (cur, last) = (pager.currentPage, pager.nbPages)
      val shown = (List(1, last) ++ ((cur - 2) to (cur + 2))).filter(n => n >= 1 && n <= last).distinct.sorted
      val items = shown
        .foldLeft((List.empty[Frag], 0)):
          case ((acc, prev), n) =>
            val gap = (n > prev + 1).option(span(cls := "cm-mg__gap")("…"))
            val near = if (n - cur).abs <= 1 || n == 1 || n == last then "" else " cm-mg__page--far"
            val item =
              if n == cur then span(cls := "cm-mg__page cm-mg__page--current", aria("current") := "page")(n)
              else a(cls := s"cm-mg__page$near", href := url(n))(n)
            (acc ++ gap.toList :+ item, n)
        ._1
      st.nav(cls := "cm-mg__pager", aria.label := t("mygames.pages"))(
        if cur > 1 then a(cls := "cm-mg__step", href := url(cur - 1), rel := "prev")("← ", t("mygames.previous"))
        else span(cls := "cm-mg__step cm-mg__step--off")("← ", t("mygames.previous")),
        div(cls := "cm-mg__pages")(items),
        if cur < last then a(cls := "cm-mg__step", href := url(cur + 1), rel := "next")(t("mygames.next"), " →")
        else span(cls := "cm-mg__step cm-mg__step--off")(t("mygames.next"), " →")
      )
    Page(t("mygames.title"))
      .js(
        PageModule(
          "bits.chessmenMyGames",
          Json
            .obj("today" -> t("mygames.today"), "yesterday" -> t("mygames.yesterday"))
            .add("site" -> extra.site.map(_.stripSuffix("/")))
            .add("me" -> extra.site.map(_ => me.value))
            .add(
              "rename" -> extra.site.map: _ =>
                Json.obj(
                  "save" -> t("mygames.rename.save"),
                  "cancel" -> t("mygames.rename.cancel"),
                  "hint" -> t("mygames.rename.hint", 60),
                  "failed" -> t("mygames.rename.failed"),
                  "label" -> t("mygames.rename"),
                  "add" -> t("mygames.rename.add"),
                  "student" -> t("mygames.rename.student", "{0}") // M-386: at the field of a student's game
                )
            )
            .add(
              "who" -> extra.students.nonEmpty.option(
                Json.obj("none" -> t("mygames.who.none"), "hint" -> t("mygames.who.hint"))
              )
            )
        )
      ):
        main(cls := "page-small box cm-mygames")(
          div(cls := "cm-mg__head")(
            h1(cls := "cm-mg__title")(t("mygames.title")),
            p(cls := "cm-mg__subtitle")(t("mygames.subtitle"))
          ),
          if pager.nbResults == 0 && filter.isEmpty && extra.students.isEmpty then // M-386: a coach always gets the filters
            div(cls := "cm-mg__empty")(
              p(t("mygames.empty")),
              a(cls := "button", href := "/")(t("mygames.playGame"))
            )
          else
            frag(
              filters,
              if pager.nbResults == 0 then
                div(cls := "cm-mg__empty")(
                  p(t("mygames.emptyFiltered")),
                  a(cls := "button button-empty", href := "/my-games")(t("mygames.filter.clear"))
                )
              else
                frag(
                  p(cls := "cm-mg__count")(
                    t(
                      "mygames.showing",
                      (pager.currentPage - 1) * pager.maxPerPage.value + 1,
                      (pager.currentPage - 1) * pager.maxPerPage.value + pager.currentPageResults.size,
                      pager.nbResults
                    )
                  ),
                  extra.newestOnly.map(n => p(cls := "cm-mg__count cm-mg__newest")(t("mygames.newest", n))),
                  div(cls := "cm-mg__list")(pager.currentPageResults.flatMap(row)),
                  (pager.nbPages > 1).option(pagination)
                )
            )
        )

  /* ---------- Challenge a friend (Chacha 2026-12-15: replaces the Chess tools card) ---------- */

  /* The button is enabled by the lobby app (startFriendCard, ui/lobby/src/view/main.ts), which opens the
   * friend dialog. */
  def friendCard(using Translate) =
    st.section(cls := "cm-card cm-friend", aria("labelledby") := "cm-friend-title")(
      span(cls := "cm-option__icon")(icon("link")),
      div(cls := "cm-friend__body")(
        h2(id := "cm-friend-title")(trans.site.challengeAFriend()),
        p(t("play.friendText"))
      ),
      button(cls := "button cm-friend__start", tpe := "button", st.disabled)(trans.site.challengeAFriend())
    )

  /* ---------- Our philosophy (UX architect, 2026-12-12; docs/UX_TERMINOLOGY.md) ---------- */

  def philosophy(using Translate) =
    st.section(cls := "cm-philosophy", aria("labelledby") := "cm-philosophy-title")(
      h2(id := "cm-philosophy-title", cls := "cm-eyebrow")(t("philosophy.title")),
      // Chacha 2026-12-29: one paragraph, both sentences the same size (white, then green)
      p(cls := "cm-philosophy__text")(
        span(cls := "cm-philosophy__lead")(t("philosophy.lead")),
        " ",
        span(cls := "cm-philosophy__accent")(t("philosophy.accent"))
      )
    )

  // must match the anonymous playground (lila.core.chessmen, docs/PRIVACY_PLAN.md)
  def privacyNote(using Translate) =
    div(cls := "cm-privacy")(
      span(cls := "cm-privacy__icon")(icon("shield-check")),
      p(t("privacy.note"), " ", a(href := "/about")(t("privacy.about")))
    )
