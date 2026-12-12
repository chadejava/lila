package lila.web
package ui

import lila.core.i18n.Translate
import lila.ui.*
import lila.ui.ScalatagsTemplate.{ *, given }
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
    "shield-check" -> """<path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"/><path d="m9 12 2 2 4-4"/>"""
  )

  def iconSvg(name: String): String =
    s"""<svg class="cm-icon" viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" focusable="false">${paths
        .getOrElse(name, "")}</svg>"""

  def icon(name: String): Frag = raw(iconSvg(name))

  val logoSrc = "/assets/logo/lichess-favicon.svg"

  /* Site footer: every page except game pages, zen mode and embeds (views/base/page.scala). */
  def footer(siteName: String)(using Translate) =
    st.footer(cls := "cm-footer")(
      div(cls := "cm-footer__in")(
        div(cls := "cm-footer__brand")(
          a(cls := "cm-footer__logo", href := "/")(img(src := logoSrc, alt := "", widthA := 28, heightA := 28), siteName),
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
          a(href := "/source")(trans.site.sourceCode())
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
      h1(cls := "cm-hero__title")("Play the board, ", br, "not your opponent."),
      p(cls := "cm-hero__sub")("Leave your chess identity behind.")
    )

  private val presets = List(
    ("1+0", trans.site.bullet, "zap"),
    ("3+2", trans.site.blitz, "flame"),
    ("10+0", trans.site.rapid, "timer"),
    ("30+0", trans.site.classical, "hourglass")
  )

  /* The play card. `content` is the lobby app placeholder, or a message when the player
   * cannot start a game (current game, playban). */
  def playCard(content: Frag) =
    st.section(cls := "cm-card cm-play", aria("labelledby") := "cm-play-title")(
      div(cls := "cm-card__head")(
        h2(id := "cm-play-title")("Play anonymously."),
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

  def secondaryPlaceholder(using Translate) =
    div(cls := "lobby__table cm-secondary")(
      optionCard("link", trans.site.challengeAFriend(), "Share a link or scan a QR code."),
      optionCard("bot", "Play against AI", "Practice against computer opponents.")
    )

  private def optionCard(iconName: String, title: Frag, text: String) =
    button(cls := "cm-option", tpe := "button", st.disabled)(
      span(cls := "cm-option__icon")(icon(iconName)),
      span(cls := "cm-option__text")(
        span(cls := "cm-option__title")(title),
        span(cls := "cm-option__sub")(text)
      )
    )

  def practiceCard =
    st.section(cls := "cm-card cm-practice", aria("labelledby") := "cm-practice-title")(
      span(cls := "cm-practice__icon")(icon("graduation-cap")),
      div(
        h2(id := "cm-practice-title")("Improve your chess.", span(cls := "cm-badge")("Coming soon")),
        p("Structured training and endgame practice will be available here.")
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
