package controllers
import play.api.libs.json.*
import play.api.mvc.*
import scalalib.model.Language

import lila.app.{ *, given }
import lila.common.Json.given
import lila.core.id.{ GameFullId, ImageId }
import lila.ui.MarkdownRealm

final class Main(env: Env, assetsC: ExternalAssets) extends LilaController(env):

  def toggleBlindMode = OpenBody:
    bindForm(lila.web.CtrlUtils.blindForm)(
      _ => BadRequest,
      (enable, redirect) =>
        Redirect(redirect).withCookies:
          lila.web.WebConfig.blindCookie.make(env.security.lilaCookie)(enable != "0")
    )

  def handlerNotFound(msg: Option[String])(using Req) =
    makeContext.flatMap:
      keyPages.notFound(msg)(using _)

  def captchaCheck(id: GameId) = Anon:
    env.game.captcha.validate(id, ~get("solution")).map { valid =>
      Ok(if valid then 1 else 0)
    }

  def webmasters = Open:
    Ok.page(views.site.page.webmasters)

  def lag = Open:
    Ok.page(views.site.ui.lag)

  // chessmen: browsers and iPhones ask for these at the site root; the files live in /assets
  def favicon = Anon(MovedPermanently("/assets/favicon.ico"))
  def appleTouchIcon = Anon(MovedPermanently("/assets/apple-touch-icon.png"))

  /* chessmen: practice page, played against the chess.men practice API (PRACTICE_API.md).
   * lila only forwards: the browser never calls the API, and lila holds no credential for it. */
  def practicePosition(id: Int) = Open:
    env.web.chessmenPractice
      .position(id)
      .map(_.flatMap(js => lila.web.ChessmenPractice.fromApi(js).map(_ -> js)))
      .flatMap:
        case Some((pos, js)) =>
          // chessmen: M-389, the daily limit of puzzles and endgames (the chess.men site decides; allowed when in doubt)
          val kind = pos.goal match
            case lila.web.ChessmenPractice.Goal.Mate => "puzzles".some
            case lila.web.ChessmenPractice.Goal.Draw | lila.web.ChessmenPractice.Goal.Save => "endgames".some
            case _ => none
          val allow = env.web.chessmenAllow
          val (token, dayCookie) =
            if ctx.isAuth || kind.isEmpty then ("", none) else allow.guestToken(ctx.req)
          def withDay(r: Result) = dayCookie.fold(r)(r.withCookies(_))
          kind
            .fold(fuccess(none))(k => allow.check(ctx.me.map(_.userId.value), token.some.filter(_.nonEmpty), ctx.req, k, id.toString))
            .flatMap:
              case Some(limit) => Ok.page(lila.web.ui.ChessmenUi.practiceLimitPage(kind | "puzzles", limit)).map(withDay)
              case None =>
                guestOpened(js).flatMap: cookie =>
                  Ok.page(lila.web.ui.ChessmenUi.practicePage(pos, lila.web.ChessmenGuest.publicJs(js)))
                    .map(r => withDay(cookie.fold(r)(r.withCookies(_))))
        case None => Redirect("/#practice") // unknown id, or the API is resting

  /* chessmen: guests (TASK #026 phase 2B, docs/GUEST_PERSONALIZATION.md). A visitor without an account who opens a
   * puzzle gets the guest cookie, and the puzzle becomes their current attempt. */
  private def guestOpened(js: JsObject)(using ctx: Context): Fu[Option[Cookie]] =
    val guest = env.web.chessmenGuest
    if !guest.enabled || ctx.isAuth || lila.web.ChessmenGuest.puzzleOf(js).isEmpty then fuccess(none)
    else guest.getOrCreate(ctx.req).flatMap((p, cookie) => guest.opened(p, js).inject(cookie))

  private def guestAdaptive(using ctx: Context) = env.web.chessmenGuest.enabled && ctx.isAnon

  def practiceNext(exclude: Int, goal: String, collection: Option[String]) = Open:
    val c = collection.filter(_.matches("[a-z0-9-]{1,50}"))
    val guest = env.web.chessmenGuest
    def toPosition(js: Option[JsObject]) =
      js.flatMap(js => (js \ "id").asOpt[Int]).fold(Redirect("/#practice"))(id => Redirect(s"/position/$id"))
    // a guest's "Another puzzle" among the calibrated puzzles: by their band, starters first, no recent repeat
    if guestAdaptive && goal == "mate" && c.forall(guest.config.ratedCollections.contains) then
      guest
        .getOrCreate(ctx.req)
        .flatMap: (p, cookie) =>
          (if get("easier").contains("1") then guest.easier(p) else fuccess(p)).flatMap: p2 =>
            env.web.chessmenPractice
              .guestPick(exclude, guest.pickFor(p2.some), guest.config.ratedCollections)
              .flatMap:
                case None => env.web.chessmenPractice.random(exclude, goal, collection = c)
                case found => fuccess(found)
              .map(js => cookie.fold(toPosition(js))(toPosition(js).withCookies(_)))
    else env.web.chessmenPractice.random(exclude, goal, collection = c).map(toPosition)

  // home card refresh: another random position as JSON (the browser never calls the API itself)
  def practiceRandom(exclude: Int, goal: String) = Open:
    // chessmen: queen odds instead of a winning position (TASK #027 phase 1.2, dev only), never twice in a row
    if goal == "win" && !get("qo").contains("1") && lila.web.Chessmen.pickQueenOddsHero(member = ctx.isAuth) then
      val hero = lila.web.ChessmenPractice.QueenOddsHero.random
      fuccess(Ok(
        Json.obj(
          "queenOdds" -> Json.obj("fen" -> hero.fen, "color" -> hero.colorKey, "url" -> hero.playUrl),
          "text" -> Json.obj(
            "title" -> lila.web.ChessmenText("practice.qo.title"),
            "objective" -> lila.web.ChessmenText("practice.qo.objective"),
            "name" -> lila.web.ChessmenText("practice.qo.name"),
            "button" -> lila.web.ChessmenText("practice.play")
          )
        )
      ).noCache)
    else if guestAdaptive && goal == "win" then
      // chessmen: a guest's card (TASK #026 phase 2B): a calibrated puzzle of their band (no profile yet: a starter)
      val guest = env.web.chessmenGuest
      guest
        .get(ctx.req)
        .flatMap: p =>
          val pick = p.fold(lila.web.ChessmenGuest.Pick(1, "yes".some, Nil))(pp => guest.pickFor(pp.some))
          env.web.chessmenPractice.guestPick(exclude, pick, guest.config.ratedCollections)
        .flatMap:
          case None => env.web.chessmenPractice.random(exclude, goal, hero = true)
          case found => fuccess(found)
        .map(_.fold(NotFound(jsonError("No position.")))(js => Ok(practiceCard(js)).noCache))
    else
      env.web.chessmenPractice
        .random(exclude, goal, hero = true)
        .map:
          _.fold(NotFound(jsonError("No position.")))(js => Ok(practiceCard(js)))

  // chessmen: the card's texts in the visitor's language (the API's own texts are English);
  // a collection puzzle (TASK #018) also gets its label and the "Try this puzzle" button text
  private def practiceCard(js: JsObject)(using Context): JsObject =
    val text = lila.web.ChessmenPractice
      .fromApi(js)
      .fold(Json.obj()): p =>
        Json
          .obj(
            "objective" -> p.objective,
            "name" -> p.name,
            "button" -> lila.web.ChessmenText(if p.isPuzzle then "practice.tryPuzzle" else "practice.play"),
            "title" -> lila.web.ChessmenText("practice.canYouWin")
          )
          .add("collection" -> p.collectionLabel.filter(_ => p.isPuzzle))
    Json.obj("position" -> lila.web.ChessmenGuest.publicJs(js), "text" -> text)

  def practiceMove = OpenBodyOf(parse.tolerantText): ctx ?=>
    val body = ctx.body.body
    if body.length > 8000 then BadRequest(jsonError("Too many moves."))
    else
      env.web.chessmenPractice
        .move(body)
        .flatMap: (status, text) =>
          guestMoved(body, status, text).map: out =>
            Status(status)(out).as(JSON)

  /* chessmen: the first attempt of a guest's current puzzle is recorded (TASK #026 phase 2B). The browser never
   * gets the first-move flag; it may get {"guest":{"ask":true}} (offer "remember my progress") and a milestone. */
  private def guestMoved(body: String, status: Int, text: String)(using ctx: Context): Fu[String] =
    val guest = env.web.chessmenGuest
    scala.util.Try(Json.parse(text)).toOption.flatMap(_.asOpt[JsObject]) match
      case None => fuccess(text)
      case Some(answer) =>
        val positionId = scala.util.Try(Json.parse(body)).toOption.flatMap(js => (js \ "positionId").asOpt[Int])
        val public = lila.web.ChessmenGuest.publicJs(answer)
        if status != 200 || !guest.has(ctx.req) || ctx.isAuth || positionId.isEmpty then fuccess(public.toString)
        else
          val gpc = ctx.req.headers.get("Sec-GPC").exists(_.trim == "1")
          guest
            .get(ctx.req)
            .flatMap:
              case None => fuccess(public)
              case Some(p) => guest.moved(p, positionId.get, answer, gpc).map((_, extra) => public ++ Json.obj("guest" -> extra))
            .map(_.toString)

  /* chessmen: "Remember my progress on this device" (TASK #026 phase 2B): yes = the guest cookie and profile live
   * 90 days after the last visit, no = this browser session only (and the question is not asked again). */
  def guestRemember = OpenBodyOf(parse.tolerantText): ctx ?=>
    val yes = ctx.body.body.trim == "yes"
    if ctx.isAuth then NoContent
    else
      env.web.chessmenGuest
        .remember(ctx.req, yes)
        .map: cookie =>
          cookie.fold(NoContent)(NoContent.withCookies(_))

  /* chessmen: arriving from web.chess.men with a one-time token (TASK #026 phase 2B): this browser's guest profile is
   * linked to the web.chess.men visitor, then the page asked for. The token is the only thing read from the link;
   * the destination must be a path of this site. */
  def guestHandoff(t: String, next: String) = Open:
    val safe = Option(next).filter(n => n.startsWith("/") && !n.startsWith("//") && n.matches("[A-Za-z0-9/_?=&%.+#-]{1,300}")) | "/"
    if ctx.isAuth || !t.matches("[A-Za-z0-9_-]{32}") then Redirect(safe)
    else env.web.chessmenGuest.handoffFinish(ctx.req, t).map(c => c.fold(Redirect(safe))(Redirect(safe).withCookies(_)))

  /* chessmen: Play with Artificial Intelligence (/ai, TASK #011). Stockfish runs in the browser; lila forwards
   * the session request and the candidates to Chess Intelligence in tbase and holds nothing itself. */
  def aiPage = Open:
    // chessmen: CM-P028, /ai?character=<id> starts a CHARACTER game, for its testers only (others get the normal page)
    get("character")
      .flatMap(id => ctx.me.flatMap(me => lila.core.chessmenAi.characterFor(id, me.userId.value)))
      .match
        case Some(c) => Ok.page(lila.web.ui.ChessmenUi.characterPage(c.id, busy = get("busy").contains("1")))
        case None =>
          if !lila.web.Chessmen.aiPlay then Redirect("/")
          else Ok.page(lila.web.ui.ChessmenUi.aiPage)

  /* chessmen: CM-P051, drain mode (safe restart): the switch and the running games, for admins (Settings);
   * ?format=json gives {"drain": bool, "running": n} */
  // the update scripts count the same way (mongosh): created or started, and moved in the last hour
  private def runningGames: Fu[Int] =
    import reactivemongo.api.bson.{ BSONDateTime, BSONDocument }
    env.game.gameRepo.coll
      .count(
        BSONDocument(
          "s" -> BSONDocument("$lt" -> chess.Status.Aborted.id),
          "ua" -> BSONDocument("$gt" -> BSONDateTime(System.currentTimeMillis - 3600 * 1000))
        ).some
      )
      .map(_.toInt)

  def drainPage = Secure(_.Settings) { ctx ?=> _ ?=>
    runningGames.flatMap: n =>
      val on = lila.core.chessmen.drain.on
      if get("format").contains("json") then JsonOk(Json.obj("drain" -> on, "running" -> n))
      else Ok.page(lila.web.ui.ChessmenUi.drainPage(on, n, lila.core.chessmen.drain.filePath))
  }

  def drainSet = SecureBody(_.Settings) { ctx ?=> me ?=>
    val on = get("on").contains("1") // the form posts to /chessmen/drain?on=1 or ?on=0
    lila.core.chessmen.drain.set(on)
    lila.log("chessmen").info(s"drain ${if on then "on" else "off"} by ${me.username}")
    Redirect("/chessmen/drain")
  }

  /* chessmen: queen odds against the AI Player (TASK #027, dev only); the form posts to Setup.queenOdds */
  def queenOddsPage = Open:
    if !lila.web.Chessmen.queenOdds then Redirect("/")
    else
      // TASK #027 phase 1.2: the home card preselects the colour its board shows, and marks the origin
      val color = get("color").filter(Set("white", "random", "black")) | "white"
      val from = get("from").filter(Set("hero", "menu")) | "menu"
      Ok.page(lila.web.ui.ChessmenUi.queenOddsPage(busy = get("busy").contains("1"), color, from))

  /* chessmen: M-165, the after-game panel of a game from a chess.men play link: only for the game's own player, once
   * the game is over. A guest who won is asked to sign in and keep the game (the text Chacha approved); after a loss or
   * a draw "Play again" and a small sign-in link; a member only "Play again". The links go to the chess.men site,
   * which keeps the link's rules. Other games: 404. */
  /* chessmen: M-194, the home page's waiting panel asks whether its new game exists, in case the announcement
   * over the live connection was lost (see lila.lobby.ChessmenMyGame). Members: by account; guests: by the page's
   * socket id. Answer {"redirect":{id,url,cookie?}} or {}. */
  def myGame(sri: Option[String]) = Open:
    ctx.me
      .fold(fuccess(sri.flatMap(env.lobby.myGame.ofGuest)))(me => env.lobby.myGame.ofMember(me.userId))
      .map: found =>
        JsonOk(found.fold(Json.obj())(r => Json.obj("redirect" -> r))).noCache

  def playLinkAfter(fullId: GameFullId) = Open:
    import lila.core.chessmenAi as cai
    import lila.web.ChessmenText as T
    lila.web.Chessmen.siteUrl match
      case None => NotFound(jsonError("Not available."))
      case Some(site) =>
        env.round.proxyRepo
          .pov(fullId)
          .flatMap:
            case Some(pov) if pov.game.finishedOrAborted =>
              cai
                .personaOf(pov.gameId.value)
                .map:
                  // chessmen: M-244, a "Can you finish it?" game: not won = "Try again" (the same position, the same
                  // opponent); M-245: won = "Continue" to the site's page after it (perfect defense, one more, a harder one)
                  case Some(p) if p.aiColor != pov.color.name && p.playLink.exists(_.startsWith("finish:")) =>
                    val code = p.playLink.get.stripPrefix("finish:")
                    val won = pov.game.winnerColor.contains(pov.color)
                    // chessmen M-296: from "Play it out" in a study: "Try again" (the chapter again) and "Back to the study"
                    val fromStudy = pov.game.metadata.title.flatMap(lila.core.game.ChessmenTitle.studyOf)
                    val back = fromStudy.map: (s, c) =>
                      Json.obj("text" -> T("finish.backToStudy"), "href" -> s"/study/$s/$c")
                    val again =
                      if fromStudy.isDefined then
                        val (s, c) = fromStudy.get
                        Json.obj("text" -> T("finish.retry"), "href" -> s"$site/finish/study?s=$s&c=$c")
                      else if won then
                        Json.obj("text" -> T("finish.continue"), "href" -> s"$site/finish/$code/after?g=${pov.gameId}")
                      else
                        val vs = if p.difficulty == lila.core.chessmenAi.FinishDefense then "defense" else "level"
                        Json.obj("text" -> T("finish.retry"), "href" -> s"$site/finish/$code?again=1&vs=$vs")
                    val signIn =
                      Json.obj("text" -> T("playLink.signIn"), "href" -> s"$site/finish/$code/signin?g=${pov.gameId}")
                    val guest = pov.player.userId.isEmpty
                    JsonOk:
                      (if !guest then Json.obj("kind" -> "member", "again" -> again)
                       else if won then
                         Json.obj(
                           "kind" -> "win",
                           "title" -> T("finish.win.title"),
                           "body" -> T("playLink.win.body"),
                           "signIn" -> signIn,
                           "again" -> again
                         )
                       else Json.obj("kind" -> "guest", "again" -> again, "signIn" -> signIn)).add("back" -> back)
                  case Some(p) if p.aiColor != pov.color.name && p.playLink.isDefined =>
                    val link = p.playLink.get
                    val again = Json.obj("text" -> T("playLink.again"), "href" -> s"$site/play/$link")
                    val signIn =
                      Json.obj("text" -> T("playLink.signIn"), "href" -> s"$site/play/$link/signin?g=${pov.gameId}")
                    val guest = pov.player.userId.isEmpty
                    val won = pov.game.winnerColor.contains(pov.color)
                    JsonOk:
                      if !guest then Json.obj("kind" -> "member", "again" -> again)
                      else if won then
                        Json.obj(
                          "kind" -> "win",
                          "title" -> T("playLink.win.title"),
                          "body" -> T("playLink.win.body"),
                          "signIn" -> signIn,
                          "again" -> again
                        )
                      else Json.obj("kind" -> "guest", "again" -> again, "signIn" -> signIn)
                  case _ => NotFound(jsonError("Not a play-link game."))
            case _ => fuccess(NotFound(jsonError("Not a play-link game.")))

  /* chessmen: a guest's play-link game is made by the chess.men site, server to server, so the guest's browser has
   * no player cookie for it yet. This sets it (only for the human side of a play-link game that has no account)
   * and opens the game. The full id is the guest's own secret, as with any guest game. */
  def playLinkEnter(fullId: GameFullId) = Open:
    import lila.core.chessmenAi as cai
    env.round.proxyRepo
      .pov(fullId)
      .flatMap:
        case Some(pov) if pov.player.userId.isEmpty && !pov.player.isAi =>
          cai
            .personaOf(pov.gameId.value)
            .map:
              case Some(p) if p.aiColor != pov.color.name && p.playLink.isDefined =>
                Redirect(routes.Round.player(pov.fullId)).withCookies(
                  env.security.lilaCookie.cookie(
                    lila.game.AnonCookie.name,
                    pov.playerId.value,
                    maxAge = lila.game.AnonCookie.maxAge.some,
                    httpOnly = false.some
                  )
                )
              case _ => Redirect(routes.Round.player(pov.fullId))
        case Some(pov) => fuccess(Redirect(routes.Round.player(pov.fullId)))
        case None => notFound

  /* chessmen: the signed-in player's own games, newest first (Chacha 2026-12-15). Only the player sees the
   * list: profiles and other players' game lists stay hidden. Opponents are shown by their per-game alias,
   * an AI Player by its strength once the game is over; no ratings. */
  def myGames(page: Int) = Auth { ctx ?=> me ?=>
    // TASK #017: filters in the address (result, speed, color), 20 games a page, newest first
    // chessmen M-351: own titles, "Reviewed" mark and filter, and the newest N finished games, from the chess.men site
    val asked = lila.game.ChessmenMyGames.parse(get("result"), get("speed"), get("color"), get("reviewed"), get("who"))
    env.web.chessmenMyGamesInfo
      .of(me.userId.value)
      .flatMap: info =>
        // M-386: a coach's or assistant coach's students (only those chess.men lists today; anything else = own games)
        val students = info.so(_.students)
        val chosen = asked.who.flatMap:
          case "students" => Option.when(students.nonEmpty)(students)
          case n => students.find(_.n == n).map(List(_))
        chosen match
          case Some(list) => studentGames(asked, info, list, page)
          case None => ownGames(asked.copy(who = None), info, page)
  }

  private def ownGames(filter: lila.game.ChessmenMyGames.Filter, info: Option[lila.web.ChessmenMyGamesInfo.Info], page: Int)(
      using ctx: Context, me: Me
  ) =
    for
      limit <- fuccess(info.so(_.limit))
      newest <- (limit > 0).so(env.game.paginator.chessmenNewestFinished(me.userId, limit + 1))
      hidden = newest.sizeIs > limit
      reviewed = info.filter(_.tab).map(_.reviewed).orZero
      selector = lila.game.ChessmenMyGames.limited(
        lila.game.ChessmenMyGames.selector(me.userId, filter),
        Option.when(hidden)(newest.take(limit)),
        Option.when(filter.reviewed)(reviewed)
      )
      pager <- env.game.paginator.recentlyCreatedPaged(selector, perPage = 20)(page.atLeast(1).atMost(5000))
      result <- myGamesPage(pager, filter, info, Option.when(hidden)(limit), reviewed)
    yield result

  /* M-386: the finished games of the chosen students since coaching started, each from that student's side; the titles
   * are the students' own (one per game), asked from chess.men for this page only. */
  private def studentGames(
      filter: lila.game.ChessmenMyGames.Filter,
      info: Option[lila.web.ChessmenMyGamesInfo.Info],
      chosen: List[lila.web.ChessmenMyGamesInfo.Student],
      page: Int
  )(using ctx: Context, me: Me) =
    val selector = lila.game.ChessmenMyGames.studentsSelector(chosen.map(s => UserId(s.n) -> s.since), filter)
    for
      pager <- env.game.paginator.recentlyCreatedPaged(selector, perPage = 20)(page.atLeast(1).atMost(5000))
      games = pager.currentPageResults.toList
      byNumber = chosen.map(s => s.n -> s).toMap
      // the student whose side a game is shown from: the first side that is a chosen student, in their coaching time
      sides = games.flatMap: g =>
        g.players.toList
          .flatMap(p => p.userId.flatMap(u => byNumber.get(u.value)).map(s => p.color -> s))
          .find((_, s) => !g.createdAt.isBefore(s.since))
          .map((c, s) => g.id.value -> lila.web.ui.ChessmenUi.StudentSide(c, s.n, s.name))
      titles <- env.web.chessmenMyGamesInfo.studentTitles(me.userId.value, games.map(_.id.value))
      shownTitles = sides.flatMap((g, st) => titles.get(g).flatMap(_.get(st.number)).map(g -> _)).toMap
      result <- myGamesPage(
        pager,
        filter,
        info.map(_.copy(titles = shownTitles, tab = false)), // no "Reviewed" mark or filter for students' games
        None,
        Set.empty,
        sides.toMap
      )
    yield result

  private def myGamesPage(
      pager: scalalib.paginator.Paginator[lila.core.game.Game],
      filter: lila.game.ChessmenMyGames.Filter,
      info: Option[lila.web.ChessmenMyGamesInfo.Info],
      newestOnly: Option[Int],
      reviewed: Set[String],
      studentSides: Map[String, lila.web.ui.ChessmenUi.StudentSide] = Map.empty
  )(using ctx: Context, me: Me) =
    fuccess(pager)
      .flatMap: pager =>
        // chessmen M-296: games from "Play it out" in a study link back to the chapter, if the player may open it
        val fromStudy = pager.currentPageResults.toList
          .flatMap(_.metadata.title.flatMap(lila.core.game.ChessmenTitle.studyOf))
        for
          studies <- fromStudy.nonEmpty.so(env.study.studyRepo.byOrderedIds(fromStudy.map(x => StudyId(x._1)).distinct))
          readable <- scala.concurrent.Future.sequence:
            studies.map(s => lila.study.ChessmenStudyRules.canRead(s, me.userId.some).dmap(s.id.value -> _))
          ok = readable.collect { case (id, true) => id }.toSet
          links = fromStudy.collect { case (s, c) if ok(s) => s"$s:$c" }.toSet
          page <- Ok.page(
            lila.web.ui.ChessmenUi.myGames(
              pager,
              me.userId,
              filter.query,
              links,
              lila.web.ui.ChessmenUi.MyGamesExtra(
                titles = info.so(_.titles),
                openings = pager.currentPageResults.toList
                  .flatMap(g => env.game.gameOpening.of(g, full = true).map(o => g.id.value -> o.name.value))
                  .toMap,
                reviewed = reviewed,
                tab = info.exists(_.tab),
                newestOnly = newestOnly,
                site = lila.web.Chessmen.siteUrl,
                students = info.so(_.students).map(s => s.n -> s.name),
                studentSides = studentSides
              )
            )
          )
        yield page

  def aiSession = Anon:
    if !lila.web.Chessmen.aiPlay then NotFound(jsonError("Not available."))
    else env.web.chessmenPractice.aiSession.map((status, json) => Status(status)(json).as(JSON))

  def aiMove = AnonBodyOf(parse.tolerantText): body =>
    if !lila.web.Chessmen.aiPlay then NotFound(jsonError("Not available."))
    else if body.length > 16000 then BadRequest(jsonError("Too large."))
    else env.web.chessmenPractice.aiMove(body).map((status, json) => Status(status)(json).as(JSON))

  /* chessmen: lesson page (/lesson/:key), a lesson's chapters played against the lesson player in tbase
   * (docs/LESSON_PLAYER.md). As for practice, lila only forwards and holds no credential. */
  /* chessmen: CM-P037 A3. ?t=<pass>: a coach's lesson assignment opened from chess.men (signed, accepted once, for
   * the signed-in player only): remembered as a grant, then the same page without the pass. A students-only lesson
   * is served by tbase only with a grant: everyone else gets "not found". */
  def lessonPage(key: String, chapter: Option[String]) = Open:
    val lang = ctx.lang.language.filter(_.isLetter).take(5).toLowerCase
    val here = s"/lesson/$key" + chapter.filter(_.matches("[A-Za-z0-9_.-]{1,40}")).fold("")(c => s"?chapter=$c")
    get("t") match
      case Some(pass) =>
        (ctx.userId, lila.web.ChessmenHandover.checkLesson(pass)) match
          case (Some(me), Right((number, k, ticket))) if number == me.value && k == key =>
            lila.web.ChessmenLessonGrant.add(me.value, key, ticket)
            Redirect(here)
          case (_, check) =>
            lila.log("chessmen").info(s"Lesson pass for $key refused: ${check.left.toOption | "another player"}")
            notFound
      case None =>
        val granted = ctx.userId.exists(me => lila.web.ChessmenLessonGrant.ticket(me.value, key).isDefined)
        env.web.chessmenPractice
          .lessonFor(key, if lang.isEmpty then "en" else lang, granted)
          .flatMap:
            case Right(js) => Ok.page(lila.web.ui.ChessmenUi.lessonPage(js, chapter, lang))
            case Left(404) => notFound
            case Left(_) => Redirect("/#practice") // tbase is resting

  def lessonMove = OpenBodyOf(parse.tolerantText): ctx ?=>
    val body = ctx.body.body
    if body.length > 20000 then BadRequest(jsonError("Too many moves."))
    else
      val asked = scala.util.Try(Json.parse(body)).toOption.flatMap(_.asOpt[JsObject])
      def field(k: String) = asked.flatMap(js => (js \ k).asOpt[String])
      // CM-P037 A3: the player's grant for this lesson (a coach's lesson assignment), if any
      val grant = for
        me <- ctx.userId
        key <- field("key").filter(_.matches("[A-Za-z0-9_-]{3,40}"))
        ticket <- lila.web.ChessmenLessonGrant.ticket(me.value, key)
      yield (me.value, key, ticket)
      env.web.chessmenPractice
        .lessonMove(body, grant.isDefined)
        .map: (status, json) =>
          for
            (number, key, ticket) <- grant
            if status == 200
            answer <- scala.util.Try(Json.parse(json)).toOption.flatMap(_.asOpt[JsObject])
            if (answer \ "solved").asOpt[Boolean].contains(true)
            chapter <- field("chapter").filter(_.matches("[A-Za-z0-9_.-]{1,40}"))
          do
            val play = (answer \ "playChapters").asOpt[List[String]].orZero.filter(_.matches("[A-Za-z0-9_.-]{1,40}"))
            env.web.chessmenAssignmentReport.lessonChapter(number, ticket, key, chapter, play)
          Status(status)(json).as(JSON)

  // chessmen: "Support chess.men" form (one-time amount) -> PayPal.me link with that amount in USD
  def supportPaypal = Anon:
    lila.web.Chessmen.supportUrl match
      case None => Redirect("/support")
      case Some(base) =>
        val amount = getInt("custom").orElse(getInt("amount")).filter(a => a >= 1 && a <= 10000)
        Redirect(amount.fold(base)(a => s"${base.stripSuffix("/")}/${a}USD"))

  def app = Open(serveApp)
  def appLang = LangPage(routes.Main.app)(serveApp)
  def mobile = Anon(MovedPermanently(routes.Main.app.url))
  def mobileLang(lang: Language) = Anon(MovedPermanently(routes.Main.appLang(lang).url))

  def redirectToAppStore = Anon:
    pageHit
    Redirect(env.web.static.appStoreUrl.value)

  def redirectToSwag = Anon:
    env.web.static.swagUrl(lila.common.HTTPRequest.country).so(Redirect(_))

  private def serveApp(using Context) =
    pageHit
    Ok.page(views.mobile)

  def playerCount = Open:
    NoCrawlers:
      env.web.playerCounter.website.hit()
      NoContent

  def jslog(id: GameFullId) = Open:
    NoCrawlers:
      env.round.selfReport(fullId = id, name = get("n") | "?")
      NoContent

  val robots = Anon:
    Ok:
      if env.net.crawlable && req.domain == env.net.domain.value && env.mode.isProd
      then env.web.static.robotsTxt
      else "User-agent: *\nDisallow: /"
    .publicCache(1.hour)

  val manifest = Anon:
    Ok(env.web.static.manifest).publicCache(1.hour)

  def getFishnet = Open:
    pageHit
    Ok.page(views.site.ui.getFishnet)

  def costs = Anon:
    pageHit
    Redirect:
      "https://docs.google.com/spreadsheets/d/1Si3PMUJGR9KrpE5lngSkHLJKJkb0ZuI4/preview"

  def contact = Open:
    pageHit
    Ok.page(views.site.page.contact)

  def faq = Open:
    pageHit
    Ok.page(views.site.page.faq)

  def survey = Open:
    pageHit
    Ok.page(views.site.page.survey)

  def temporarilyDisabled(@annotation.nowarn path: String) = Open:
    NotImplemented.page(views.site.message.temporarilyDisabled)

  def helpPath(path: String) = Open:
    path match
      case "keyboard-move" => Ok.snip(lila.web.ui.help.keyboardMove)
      case "voice/move" => Ok.snip(lila.web.ui.help.voiceMove)
      case "master" => Redirect(routes.TitleVerify.index.url)
      case _ => notFound

  def movedPermanently(to: String) = Anon:
    MovedPermanently(to)

  def instantChess = Open:
    pageHit
    if ctx.isAuth then Redirect(routes.Lobby.home)
    else
      Redirect(s"${routes.Lobby.home}#pool/10+0").withCookies:
        env.security.lilaCookie.withSession(remember = true): s =>
          s + ("theme" -> "ic") + ("pieceSet" -> "icpieces")

  def prometheusMetrics(key: String) = Anon:
    if key == env.web.config.prometheusKey
    then Ok(lila.web.PrometheusReporter.latestScrapeData()).publicCache(59.seconds)
    else NotFound("Invalid prometheus key")

  def legacyQaQuestion(id: Int, @annotation.nowarn slug: String) = Anon:
    MovedPermanently:
      env.web.static.legacyQaQuestion(id)

  def devAsset(@annotation.nowarn v: String, path: String, file: String) = assetsC.at(path, file)

  def uploadImage(realm: MarkdownRealm) = AuthBody(lila.web.HashedMultiPart(parse)) { ctx ?=> me ?=>
    lila.core.security
      .canUploadImages(realm.key)
      .so:
        limit.imageUpload(rateLimited):
          ctx.body.body.file("image") match
            case None => JsonBadRequest("Image content only")
            case Some(image) =>
              val meta = lila.memo.PicfitApi.form.upload.bindFromRequest().value
              (for
                image <- env.memo.picfitApi.uploadFile(image, me, none, meta)
                maxWidth = realm.imageDesignWidth
                url = meta match
                  case Some(info) if info.dim.width > maxWidth =>
                    env.memo.picfitUrl.resize(image.id, Left(maxWidth)).some
                  case _ => env.memo.picfitUrl.raw(image.id).some
              yield Ok(Json.obj("imageUrl" -> url))).recover:
                case lila.core.lilaism.LilaInvalid(msg) => UnprocessableEntity(jsonError(msg))
  }

  def imageUrl(realm: MarkdownRealm, id: ImageId, width: Int) = Auth { _ ?=> me ?=>
    if width < 1 then JsonBadRequest("Invalid width")
    else
      limit.preview(me.userId, rateLimited):
        Ok(Json.obj("imageUrl" -> env.memo.picfitUrl.resize(id, Left(width.min(realm.imageDesignWidth)))))
  }

  def markdownPreview(realm: MarkdownRealm) = AuthBody(parse.tolerantText) { ctx ?=> me ?=>
    val renderKey = s"${realm.key}:${me.userId}"
    val options = realm match
      case MarkdownRealm.blog => lila.ublog.markdownOptions
      case MarkdownRealm.cms => lila.cms.markdownOptions
      case _ => env.forum.textExpand.markdownOptions

    env.memo.markdown
      .toHtml(renderKey, Markdown(ctx.body.body), options)
      .map(_.frag)
      .map(Ok.snip(_))
  }
