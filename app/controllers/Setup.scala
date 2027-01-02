package controllers

import chess.format.Fen
import play.api.libs.json.Json
import play.api.mvc.{ Cookie, EssentialAction, RequestHeader, Result }

import lila.app.{ *, given }
import lila.common.HTTPRequest
import lila.core.id.SessionId
import lila.core.socket.Sri
import lila.game.AnonCookie
import lila.setup.Processor.HookResult
import lila.setup.ValidFen

final class Setup(
    env: Env,
    challengeC: => Challenge
) extends LilaController(env)
    with lila.web.TheftPrevention:

  import env.setup.{ forms, processor }

  def ai = OpenBodyGame: // chessmen: CM-P051 (not while viewing as the player)
    limit.setupBotAi(ctx.userId | UserId(""), () => rateLimited): () =>
      limit.setupPost.use(rateLimited()):
        bindForm(forms.ai)(
          doubleJsonFormError,
          config =>
            processor.ai(config).flatMap { pov =>
              negotiateApi(
                html = redirectPov(pov),
                api = _ => env.api.roundApi.player(pov, scalalib.data.Preload.none, none).map(Created(_))
              )
            }
        )

  /* chessmen: queen odds against the AI Player (TASK #027, dev only): the player's colour (white, random, black) and
   * one of the clocks 2+1, 5+3, 10+5. The computer always starts without its queen. */
  def queenOdds = OpenBodyGame: // chessmen: CM-P051
    if !lila.web.Chessmen.queenOdds then Redirect("/")
    else
      limit.setupPost.use(rateLimited):
        bindForm(queenOddsForm)(
          _ => Redirect("/queen-odds"),
          (colorField, tcField, from) => queenOddsStart(colorField, tcField, from)
        )

  private val queenOddsForm = play.api.data.Form(
    play.api.data.Forms.tuple(
      "color" -> play.api.data.Forms.text,
      "tc" -> play.api.data.Forms.text,
      "from" -> play.api.data.Forms.optional(play.api.data.Forms.text) // TASK #027 phase 1.2: hero or menu
    )
  )

  private def queenOddsStart(colorField: String, tcField: String, from: Option[String])(using
      ctx: BodyContext[?]
  ): Fu[Result] =
    import lila.core.chessmenAi as cai
    val clock = cai.queenOdds.clocks.find((t, i) => tcField.trim == s"$t+$i")
    val playerWhite = colorField.trim match
      case "white" => true.some
      case "black" => false.some
      case "random" => scala.util.Random.nextBoolean().some
      case _ => none
    (clock, playerWhite) match
      case (Some((time, inc)), Some(white)) if cai.canStartGame =>
        val config = lila.setup.AiConfig(
          variant = chess.variant.FromPosition,
          timeMode = lila.setup.TimeMode.RealTime,
          time = time.toDouble,
          increment = chess.Clock.IncrementSeconds(inc),
          days = scalalib.model.Days(2),
          level = cai.queenOdds.level,
          color = if white then lila.lobby.TriColor.White else lila.lobby.TriColor.Black,
          fen = Fen.Full.from(cai.queenOdds.fenFor(aiWhite = !white).some)
        )
        // the game page reads ?cm=hero|menu once for analytics (where the game came from), then drops it
        val origin = from.filter(Set("hero", "menu")) | "menu"
        processor
          .queenOdds(config)
          .map: pov =>
            redirectPov(pov).withHeaders(
              "Location" -> s"${routes.Round.watcher(pov.gameId, Color.white).url}?cm=$origin"
            )
      case (Some(_), Some(_)) => Redirect("/queen-odds?busy=1")
      case _ => Redirect("/queen-odds")

  /* chessmen: CM-P028, a CHARACTER game against the AI Player (/ai?character=<id>), for its testers only: colour and
   * clock from the form, standard play, casual; the character's strength picks the aiLevel band for the speed */
  def character = AuthBodyGame { ctx ?=> me ?=> // chessmen: CM-P051
    import lila.core.chessmenAi as cai
    limit.setupPost.use(rateLimited):
      bindForm(characterForm)(
        _ => Redirect("/ai"),
        (idField, colorField, tcField) =>
          val clock = cai.Character.clocks.find((t, i) => tcField.trim == s"$t+$i")
          val white = colorField.trim match
            case "white" => true.some
            case "black" => false.some
            case "random" => scala.util.Random.nextBoolean().some
            case _ => none
          (cai.characterFor(idField.trim, me.userId.value), clock, white) match
            case (Some(c), Some((time, inc)), Some(w)) if cai.canStartGame =>
              val speed = cai.speedOf(chess.Clock.Config(chess.Clock.LimitSeconds(time * 60), chess.Clock.IncrementSeconds(inc)))
              val strength = c.strength(speed) | 1500
              val config = lila.setup.AiConfig(
                variant = chess.variant.Standard,
                timeMode = lila.setup.TimeMode.RealTime,
                time = time.toDouble,
                increment = chess.Clock.IncrementSeconds(inc),
                days = scalalib.model.Days(2),
                level = cai.level(cai.settings.profileForRating(strength), cai.settings.drawPersonality),
                color = if w then lila.lobby.TriColor.White else lila.lobby.TriColor.Black
              )
              processor.character(config, c.id).map(redirectPov)
            case (Some(c), Some(_), Some(_)) => Redirect(s"/ai?character=${c.id}&busy=1")
            case (Some(c), _, _) => Redirect(s"/ai?character=${c.id}")
            case _ => Redirect("/ai")
      )
  }

  private val characterForm = play.api.data.Form(
    play.api.data.Forms.tuple(
      "id" -> play.api.data.Forms.text,
      "color" -> play.api.data.Forms.text,
      "tc" -> play.api.data.Forms.text
    )
  )

  def friend(userId: Option[UserStr]) =
    OpenBodyGame: ctx ?=> // chessmen: CM-P051
      limit.setupPost.use(rateLimited):
        bindForm(forms.friend)(
          doubleJsonFormError,
          formConfig =>
            for
              // chessmen: "Surprise me" (?surprise=1): the server picks the position, kept hidden until the game starts
              surprise <- getInt("surprise").contains(1).so(chessmenSurpriseFen)
              config = surprise.fold(formConfig): fen =>
                formConfig.copy(
                  variant = chess.variant.FromPosition,
                  fen = fen.some,
                  color = lila.lobby.TriColor.Random
                )
              origUser <- ctx.user.traverse(env.user.perfsRepo.withPerf(_, config.perfType))
              destUser <- userId.so(env.user.api.enabledWithPerf(_, config.perfType))
              denied <- destUser.so(u => env.challenge.granter.isDenied(u.user, config.perfKey.some))
              result <- denied match
                case Some(denied) =>
                  val message = lila.challenge.ChallengeDenied.translated(denied)
                  negotiate(
                    // 403 tells setupCtrl.ts to close the setup modal
                    forbiddenJson(message), // TODO test
                    JsonBadRequest(message)
                  )
                case None =>
                  import lila.challenge.Challenge.*
                  (origUser, ctx.req.sid)
                    .match
                      case (Some(orig), _) => toRegistered(orig).some
                      case (_, Some(sid)) => Challenger.Anonymous(sid.value).some
                      case _ if HTTPRequest.isLichobile => Challenger.Open.some
                      case _ => none
                    .so: challenger =>
                      env.challenge.api
                        .createWithId: id =>
                          make(
                            availableGameId = id,
                            variant = config.variant,
                            initialFen = config.fen,
                            timeControl = makeTimeControl(config.makeClock, config.makeDaysPerTurn),
                            rated = config.rated,
                            color = config.color.name,
                            challenger = challenger,
                            destUser = destUser,
                            rematchOf = none
                          )
                        .flatMap:
                          case Some(challenge) =>
                            surprise.so(_ => lila.challenge.ChessmenSurprise.mark(challenge.id)) >>
                            negotiate(
                              Redirect(routes.Round.watcher(challenge.gameId, Color.white)),
                              challengeC.showChallenge(challenge, justCreated = true)
                            )
                          case None =>
                            negotiate(
                              Redirect(routes.Lobby.home),
                              JsonBadRequest("Challenge not created")
                            )
            yield result
        )

  private def hookResponse(res: HookResult) = res match
    case HookResult.Created(id) =>
      JsonOk:
        Json.obj(
          "ok" -> true,
          "hook" -> Json.obj("id" -> id)
        )
    case HookResult.Refused => JsonBadRequest(("Game was not created"))

  // chessmen: CM-P051, OpenOrScopedBodyGame (not while viewing as the player)
  def hook(sri: Sri) = OpenOrScopedBodyGame(parse.anyContent)(_.Web.Mobile, _.Web.Takex3): ctx ?=>
    NoBot:
      NoPlaybanOrCurrent:
        bindForm(forms.hook)(
          doubleJsonFormError,
          userConfig =>
            limit.setupPost.use(rateLimited):
              limit.setupAnonHook(req.ipAddress, () => rateLimited): () =>
                for
                  me <- ctx.user.traverse(env.user.api.withPerfs)
                  given Perf = me.fold(lila.rating.Perf.default)(_.perfs(userConfig.perfType))
                  blocking <- ctx.userId.so(env.relation.api.fetchBlocking)
                  // chessmen: M-398, a guest's Quick Pairing: the guest cookie (made when missing or not ours)
                  guestCookie = (ctx.isAnon && get("ai").contains("1")).option:
                    val name = lila.core.chessmen.guestCookie
                    val old = req.cookies.get(name).map(_.value).filter(lila.core.chessmen.guestIdOf(_).isDefined)
                    val value = old | lila.core.chessmen.newGuestCookie
                    lila.core.chessmen.guestIdOf(value).foreach: id =>
                      lila.core.chessmenAi.rememberGuest(sri.value, lila.core.chessmen.guestKey(id))
                    old.isEmpty.option(guestCookieOf(name, value))
                  res <- processor.hook(
                    userConfig.withinLimits,
                    sri,
                    req.sid,
                    lila.core.pool.Blocking(blocking),
                    // chessmen: quick pairing for guests: ai=1 unless the player chose People only (TASK #011)
                    aiFallback = get("ai").contains("1"),
                    // chessmen: multi=1: one of several time controls searched at once; aiw=0: this one does
                    // not run the AI fallback timer (only the first picked does)
                    multi = get("multi").contains("1"),
                    aiWait = !get("aiw").contains("0")
                  )(using me)
                yield guestCookie.flatten.fold(hookResponse(res))(hookResponse(res).withCookies(_))
        )

  // chessmen: M-398, 1 year on .chess.men (both sites), http only; the value is an id and its signature only
  private def guestCookieOf(name: String, value: String)(using req: RequestHeader) =
    Cookie(
      name,
      value,
      maxAge = (365 * 24 * 3600).some,
      path = "/",
      domain = Option.when(req.domain.endsWith("chess.men"))(".chess.men"),
      secure = req.secure || req.headers.get("X-Forwarded-Proto").has("https"),
      httpOnly = true,
      sameSite = Cookie.SameSite.Lax.some
    )

  def like(sri: Sri, gameId: GameId) = OpenGame: // chessmen: CM-P051
    NoBot:
      limit.setupPost.use(rateLimited()):
        NoPlaybanOrCurrent:
          Found(env.game.gameRepo.game(gameId)): game =>
            for
              orig <- ctx.user.traverse(env.user.api.withPerfs)
              blocking <- ctx.userId.so(env.relation.api.fetchBlocking)
              hookConfig = lila.setup.HookConfig.default(ctx.isAuth)
              hookConfigWithRating = get("rr")
                .fold(
                  hookConfig.withRatingRange(
                    orig.fold(lila.rating.Perf.default)(_.perfs(game.perfKey)).intRating.some,
                    get("deltaMin"),
                    get("deltaMax")
                  )
                )(hookConfig.withRatingRange)
                .updateFrom(game)
              allBlocking = lila.core.pool.Blocking(blocking ++ game.userIds)
              hookResult <- processor.hook(
                hookConfigWithRating,
                sri,
                ctx.req.sid,
                allBlocking,
                // chessmen: "New opponent" after a guest's game keeps the People only choice (TASK #011)
                aiFallback = get("ai").contains("1")
              )(using orig)
            yield hookResponse(hookResult)

  def boardApiHook = WithBoardApiHookAuthor { (author, reqSri) => ctx ?=>
    NoPlaybanOrCurrent:
      forms
        .boardApiHook:
          ctx.isMobileOauth || ctx.isTakex3 || (ctx.isAnon && HTTPRequest.isLichessMobile)
        .bindFromRequest()
        .fold(
          doubleJsonFormError,
          config =>
            for
              me <- ctx.me.so(env.user.api.withPerfs)
              blocking <- ctx.me.so(env.relation.api.fetchBlocking(_))
              sri = orUserSri(author)
              _ = lila.mon.lobby.hook
                .apiCreate:
                  if ctx.isMobileOauth then env.oAuth.signedClients.mobile.clientId.value
                  else if ctx.isTakex3 then env.oAuth.signedClients.takex3.clientId.value
                  else "other"
                .increment()
              forcedColor <- env.lobby.boardApiHookStream.mustPlayAsColor(config.color)
              res <- forcedColor.match
                case Some(forced) => fuccess(JsonBadRequest(s"You must also play some games as $forced"))
                case None =>
                  config
                    .hook(reqSri | sri, me, sid = sri.into(SessionId).some, lila.core.pool.Blocking(blocking))
                    .match
                      case Left(hook) =>
                        limit.setupPost.use(rateLimited()):
                          limit
                            .boardApiConcurrency(author.map(_.id))(
                              env.lobby.boardApiHookStream(hook.copy(boardApi = true))
                            )(jsOptToNdJson)
                            .toFuccess
                      case Right(Some(seek)) =>
                        author match
                          case Left(_) => JsonBadRequest("Anonymous users cannot create seeks").toFuccess
                          case Right(me) =>
                            env.setup.processor.createSeekIfAllowed(seek, me.id).map {
                              case HookResult.Refused => JsonBadRequest("Already playing too many games")
                              case HookResult.Created(id) => Ok(Json.obj("id" -> id))
                            }
                      case Right(None) => notFoundJson().toFuccess
            yield res
        )
  }

  def boardApiHookCancel = WithBoardApiHookAuthor { (author, reqSri) => _ ?=>
    env.lobby.boardApiHookStream.cancel(orUserSri(author), reqSri)
    NoContent
  }

  private def orUserSri(author: Either[Sri, lila.user.User]): Sri =
    author.fold(identity, u => Sri(s"user:${u.id}"))

  private def WithBoardApiHookAuthor(
      f: (Either[Sri, lila.user.User], Option[Sri]) => BodyContext[?] ?=> Fu[Result]
  ): EssentialAction =
    AnonOrScopedBody(parse.anyContent)(_.Board.Play, _.Web.Mobile, _.Web.Takex3): ctx ?=>
      NoBot:
        val reqSri = getAs[Sri]("sri")
        ctx.me match
          case Some(u) => f(Right(u), reqSri)
          case None =>
            reqSri match
              case Some(sri) => f(Left(sri), reqSri)
              case None => JsonBadRequest("Authentication required")

  def filterForm = Open:
    Ok.snip(views.setup.filter(forms.filter))

  def validateFen = Open:
    (get("fen").map(Fen.Full.clean): Option[Fen.Full]).flatMap(ValidFen(getBool("strict"))) match
      case None => BadRequest
      case Some(v) => Ok.snip(views.analyse.ui.miniSpan(v.fen.board, v.color))

  def apiAi = ScopedBody(_.Challenge.Write, _.Bot.Play, _.Board.Play, _.Web.Mobile, _.Web.Takex3) {
    ctx ?=> me ?=>
      limit.setupBotAi(me, () => rateLimited): () =>
        limit.setupPost.use(rateLimited):
          bindForm(forms.api.ai)(
            doubleJsonFormError,
            config =>
              processor.apiAi(config).map { pov =>
                val json = env.game.jsonView.apiAiNewGame(pov, config.fen)
                Created(json).as(JSON)
              }
          )
  }

  private[controllers] def redirectPov(pov: Pov)(using ctx: Context) =
    val redir = Redirect(routes.Round.watcher(pov.gameId, Color.white))
    if ctx.isAuth then redir
    else
      redir.withCookies(
        env.security.lilaCookie.cookie(
          AnonCookie.name,
          pov.playerId.value,
          maxAge = AnonCookie.maxAge.some,
          httpOnly = false.some
        )
      )

  /* chessmen: "Surprise me": a mix of positions, never mate puzzles. 30%: a Chess960 start; otherwise a
   * practice position from the chess.men practice API (win or draw goal: tablebase endgames and engine
   * middlegames, not curated collections). Falls back to a Chess960 start if the API does not answer. */
  private def chessmenSurpriseFen: Fu[Option[Fen.Full]] =
    val chess960: Option[Fen.Full] = chess.variant.Chess960.positionToFen(scala.util.Random.nextInt(960))
    if scala.util.Random.nextInt(100) < 30 then fuccess(chess960)
    else
      val goal = if scala.util.Random.nextInt(100) < 60 then "win" else "draw"
      env.web.chessmenPractice
        .random(0, goal)
        .map:
          _.flatMap(js => (js \ "fen").asOpt[String])
            .map(f => Fen.Full.clean(f): Fen.Full)
            .orElse(chess960)
        .recover { case _ => chess960 }
