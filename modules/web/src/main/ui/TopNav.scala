package lila.web
package ui

import lila.ui.*
import lila.ui.ScalatagsTemplate.{ *, given }

final class TopNav(helpers: Helpers):
  import helpers.{ *, given }

  private def linkTitle(url: String, name: Frag)(using ctx: Context) =
    if ctx.blind then h3(name) else a(href := url)(name)

  /* chessmen: chess.men navigation: Practice, Play, Tools (Product Direction §3).
   * Only implemented destinations are links; planned ones are marked "Soon".
   * The upstream menu (tournaments, puzzles, learn, watch, community) is in git history. */
  def apply(seesClassMenu: Boolean, hasDgt: Boolean)(using ctx: Context) =
    val chevron = span(cls := "cm-nav-chevron")(ChessmenUi.icon("chevron-down"))
    def soon(text: Frag) = span(cls := "cm-nav-soon-item", aria("disabled") := "true")(
      text,
      span(cls := "cm-badge")("Soon")
    )
    val home = langHref("/")
    st.nav(id := "topnav", cls := "hover", aria.label := "Main")(
      st.section(
        linkTitle(s"$home#practice", frag(span(trans.site.practice()), chevron)),
        div(role := "group")(
          a(href := s"$home#practice")("Winning position of the day"),
          a(href := "/position/next?goal=save")("Save a losing position"),
          a(href := "/position/next?goal=draw")("Hold a drawn position"),
          // chessmen: CM-P049 T1, thematic play on the chess.men site (members)
          (Chessmen.thematic && ctx.isAuth)
            .so(Chessmen.siteUrl)
            .map(u => a(href := s"${u.stripSuffix("/")}/openings")("Play an opening"))
        )
      ),
      st.section(
        linkTitle(s"$home#play", frag(span(trans.site.play()), chevron)),
        div(role := "group")(
          a(href := s"$home#play")(trans.site.quickPairing()),
          a(href := s"$home?any#friend")(trans.site.challengeAFriend()),
          // compact wording in the menu: "Play with AI" (docs/UX_TERMINOLOGY.md)
          if Chessmen.aiPlay then a(href := "/ai")("Play with AI")
          else if Chessmen.aiOpponent then a(href := s"$home?any#ai")("Play with AI")
          else soon("Play with AI"),
          // TASK #027: queen odds against the AI Player, development only (Chessmen.queenOdds is never on in prod)
          Chessmen.queenOdds.option(a(href := "/queen-odds")("Queen Odds"))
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
