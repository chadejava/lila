package lila.web
package ui

import lila.ui.*
import lila.ui.ScalatagsTemplate.{ *, given }

final class TopNav(helpers: Helpers):
  import helpers.{ *, given }

  private def linkTitle(url: String, name: Frag)(using ctx: Context) =
    if ctx.blind then h3(name) else a(href := url)(name)

  /* chessmen: chess.men navigation (UX redesign phase 1): Play, Practice, Tools.
   * Only implemented destinations are links; Practice is shown as coming soon.
   * The upstream menu (tournaments, puzzles, learn, watch, community) is in git history. */
  def apply(seesClassMenu: Boolean, hasDgt: Boolean)(using ctx: Context) =
    val chevron = span(cls := "cm-nav-chevron")(ChessmenUi.icon("chevron-down"))
    st.nav(id := "topnav", cls := "hover", aria.label := "Main")(
      st.section(
        linkTitle(langHref("/"), frag(span(trans.site.play()), chevron)),
        div(role := "group")(
          a(href := langHref("/"))(trans.site.quickPairing()),
          a(href := s"${langHref("/")}?any#friend")(trans.site.challengeAFriend()),
          a(href := s"${langHref("/")}?any#ai")(trans.site.playAgainstComputer())
        )
      ),
      st.section(cls := "cm-nav-soon")(
        span(cls := "cm-nav-item", aria("disabled") := "true")(
          trans.site.practice(),
          span(cls := "cm-badge")("Soon")
        )
      ),
      st.section(
        linkTitle(routes.UserAnalysis.index.url, frag(span(trans.site.tools()), chevron)),
        div(role := "group")(
          a(href := routes.UserAnalysis.index)(trans.site.analysis()),
          a(href := routes.Editor.index)(trans.site.boardEditor())
        )
      )
    )
