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
    // CM-P050: the menu texts in the visitor's language (conf/chessmen-text/<language>.json)
    def t(key: String) = ChessmenText(key)
    val chevron = span(cls := "cm-nav-chevron")(ChessmenUi.icon("chevron-down"))
    def soon(text: Frag) = span(cls := "cm-nav-soon-item", aria("disabled") := "true")(
      text,
      span(cls := "cm-badge")(t("nav.soon"))
    )
    val home = langHref("/")
    // chessmen: M-354, a page of the chess.men site, in the visitor's language (the site reads ?lang=en|id)
    val siteLang = if ctx.lang.language == "id" then "id" else "en"
    def site(path: String, key: String) =
      Chessmen.siteUrl.map(u => a(href := s"${u.stripSuffix("/")}$path?lang=$siteLang")(t(key)))
    // chessmen: M-264, Know Your Board (a page of the chess.men site), last under Practice and under Play
    val board = site("/board", "nav.board")
    // chessmen: M-354, Brilliant or Blunder? (a page of the chess.men site), under Practice after Know Your Board
    val bob = site("/brilliant-or-blunder", "nav.bob")
    // chessmen: M-279, Study under Practice; M-354: straight to Study on Play when it is on (the site sends it there too)
    val study =
      if Chessmen.shown("study") then Some(a(href := "/study")(t("nav.study")))
      else site("/study", "nav.study")
    st.nav(id := "topnav", cls := "hover", aria.label := t("nav.aria"))(
      st.section(
        linkTitle(s"$home#practice", frag(span(trans.site.practice()), chevron)),
        div(role := "group")(
          a(href := s"$home#practice")(t("nav.practice.winning")),
          a(href := "/position/next?goal=save")(t("nav.practice.save")),
          a(href := "/position/next?goal=draw")(t("nav.practice.draw")),
          // chessmen: CM-P049 T1, thematic play on the chess.men site (members)
          (Chessmen.thematic && ctx.isAuth)
            .so(Chessmen.siteUrl)
            .map(u => a(href := s"${u.stripSuffix("/")}/openings")(t("nav.practice.opening"))),
          board,
          bob,
          study
        )
      ),
      st.section(
        linkTitle(s"$home#play", frag(span(trans.site.play()), chevron)),
        div(role := "group")(
          a(href := s"$home#play")(trans.site.quickPairing()),
          a(href := s"$home?any#friend")(trans.site.challengeAFriend()),
          // compact wording in the menu: "Play with AI" (docs/UX_TERMINOLOGY.md)
          if Chessmen.aiPlay then a(href := "/ai")(t("nav.play.ai"))
          else if Chessmen.aiOpponent then a(href := s"$home?any#ai")(t("nav.play.ai"))
          else soon(t("nav.play.ai")),
          // TASK #027: queen odds against the AI Player, development only (Chessmen.queenOdds is never on in prod)
          Chessmen.queenOdds.option(a(href := "/queen-odds")("Queen Odds")),
          board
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
