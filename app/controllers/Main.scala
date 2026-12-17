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
        case Some((pos, js)) => Ok.page(lila.web.ui.ChessmenUi.practicePage(pos, js))
        case None => Redirect("/#practice") // unknown id, or the API is resting

  def practiceNext(exclude: Int, goal: String, collection: Option[String]) = Open:
    env.web.chessmenPractice
      .random(exclude, goal, collection = collection.filter(_.matches("[a-z0-9-]{1,50}")))
      .map:
        _.flatMap(js => (js \ "id").asOpt[Int]).fold(Redirect("/#practice"))(id => Redirect(s"/position/$id"))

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
    else
      env.web.chessmenPractice
        .random(exclude, goal, hero = true)
        .map:
          _.fold(NotFound(jsonError("No position."))): js =>
            // chessmen: the card's texts in the visitor's language (the API's own texts are English);
            // a collection puzzle (TASK #018) also gets its label and the "Try this puzzle" button text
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
            Ok(Json.obj("position" -> js, "text" -> text))

  def practiceMove = AnonBodyOf(parse.tolerantText): body =>
    if body.length > 8000 then BadRequest(jsonError("Too many moves."))
    else
      env.web.chessmenPractice
        .move(body)
        .map: (status, json) =>
          Status(status)(json).as(JSON)

  /* chessmen: Play with Artificial Intelligence (/ai, TASK #011). Stockfish runs in the browser; lila forwards
   * the session request and the candidates to Chess Intelligence in tbase and holds nothing itself. */
  def aiPage = Open:
    if !lila.web.Chessmen.aiPlay then Redirect("/")
    else Ok.page(lila.web.ui.ChessmenUi.aiPage)

  /* chessmen: queen odds against the AI Player (TASK #027, dev only); the form posts to Setup.queenOdds */
  def queenOddsPage = Open:
    if !lila.web.Chessmen.queenOdds then Redirect("/")
    else
      // TASK #027 phase 1.2: the home card preselects the colour its board shows, and marks the origin
      val color = get("color").filter(Set("white", "random", "black")) | "white"
      val from = get("from").filter(Set("hero", "menu")) | "menu"
      Ok.page(lila.web.ui.ChessmenUi.queenOddsPage(busy = get("busy").contains("1"), color, from))

  /* chessmen: the signed-in player's own games, newest first (Chacha 2026-12-15). Only the player sees the
   * list: profiles and other players' game lists stay hidden. Opponents are shown by their per-game alias,
   * an AI Player by its strength once the game is over; no ratings. */
  def myGames(page: Int) = Auth { ctx ?=> me ?=>
    // TASK #017: filters in the address (result, speed, color), 20 games a page, newest first
    val filter = lila.game.ChessmenMyGames.parse(get("result"), get("speed"), get("color"))
    env.game.paginator
      .recentlyCreatedPaged(lila.game.ChessmenMyGames.selector(me.userId, filter), perPage = 20)(
        page.atLeast(1).atMost(5000)
      )
      .flatMap: pager =>
        Ok.page(lila.web.ui.ChessmenUi.myGames(pager, me.userId, filter.query))
  }

  def aiSession = Anon:
    if !lila.web.Chessmen.aiPlay then NotFound(jsonError("Not available."))
    else env.web.chessmenPractice.aiSession.map((status, json) => Status(status)(json).as(JSON))

  def aiMove = AnonBodyOf(parse.tolerantText): body =>
    if !lila.web.Chessmen.aiPlay then NotFound(jsonError("Not available."))
    else if body.length > 16000 then BadRequest(jsonError("Too large."))
    else env.web.chessmenPractice.aiMove(body).map((status, json) => Status(status)(json).as(JSON))

  /* chessmen: lesson page (/lesson/:key), a lesson's chapters played against the lesson player in tbase
   * (docs/LESSON_PLAYER.md). As for practice, lila only forwards and holds no credential. */
  def lessonPage(key: String, chapter: Option[String]) = Open:
    val lang = ctx.lang.language.filter(_.isLetter).take(5).toLowerCase
    env.web.chessmenPractice
      .lesson(key, if lang.isEmpty then "en" else lang)
      .flatMap:
        case Some(js) => Ok.page(lila.web.ui.ChessmenUi.lessonPage(js, chapter, lang))
        case None => Redirect("/#practice") // unknown lesson, or tbase is resting

  def lessonMove = AnonBodyOf(parse.tolerantText): body =>
    if body.length > 20000 then BadRequest(jsonError("Too many moves."))
    else
      env.web.chessmenPractice
        .lessonMove(body)
        .map: (status, json) =>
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
