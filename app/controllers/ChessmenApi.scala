package controllers

import org.apache.pekko.util.ByteString
import play.api.libs.json.*
import play.api.mvc.*

import lila.app.{ *, given }
import lila.web.ChessmenServerApi

/* chessmen: server-to-server API for Chess Stream, /api/chessmen/... (docs/COACHING_DESIGN.md §4).
 * Every action here is signed by Chess Stream (ChessmenServerApi); no cookie, no CSRF, no OAuth. */
final class ChessmenApi(env: Env) extends LilaController(env):

  private val maxBody = 1024 * 1024 // 1 MB: PGN chapters

  /* The body is read as bytes, because the signature covers its exact SHA-256. */
  private def Signed(f: Context ?=> ByteString => Fu[Result]): EssentialAction =
    AnonBodyOf(parse.byteString(maxBody)): body =>
      val req = ctx.req
      if !ChessmenServerApi.configured then NotFound(jsonError("Not available."))
      else
        ChessmenServerApi.check(req.method, req.uri, req.headers.get, body.toArray) match
          case Left(why) =>
            lila.log("chessmen").info(s"Server API refused ${req.method} ${req.path}: $why")
            Unauthorized(jsonError("Signature not accepted."))
          case Right(_) => f(body)

  /* Connection test for Chess Stream: echoes the method and the body's SHA-256. */
  def ping = Signed: body =>
    JsonOk(
      Json.obj(
        "ok" -> true,
        "method" -> ctx.req.method,
        "bodySha256" -> ChessmenServerApi.sha256Hex(body.toArray)
      )
    )

  /* ---- Guests (TASK #026 phase 2B, docs/GUEST_PERSONALIZATION.md §5) ----
   * web.chess.men keeps its own host-only visitor cookie; it only ever sends that cookie's SHA-256 here. */

  /* A one-time token (60 s) for the visitor's way to this site: /guest/handoff?t=... links the two profiles. */
  def guestHandoff = Signed: body =>
    jsonBody(body).flatMap(js => (js \ "web").asOpt[String]).flatMap(env.web.chessmenGuest.handoffStart) match
      case None => bad("web must be a SHA-256 hex digest.")
      case Some(token) => JsonOk(Json.obj("ok" -> true, "token" -> token))

  /* The home card for a web.chess.men visitor: a calibrated puzzle of the linked profile's band (no linked profile:
   * one of the 39 starters). Never the estimate, the band or the starter tag; persistent tells web.chess.men whether
   * the visitor said yes to "remember my progress", so its own cookie may live as long. */
  def guestCard(web: String, exclude: Int) = Signed: _ =>
    val guest = env.web.chessmenGuest
    if !guest.enabled then NotFound(jsonError("Not available."))
    else
      guest
        .byWeb(web)
        .flatMap: p =>
          val pick = p.fold(lila.web.ChessmenGuest.Pick(1, "yes".some, Nil))(pp => guest.pickFor(pp.some))
          env.web.chessmenPractice
            .guestPick(exclude.atLeast(0), pick, guest.config.ratedCollections)
            .map:
              case None => NotFound(jsonError("No puzzle available."))
              case Some(js) =>
                JsonOk(
                  Json.obj(
                    "ok" -> true,
                    "position" -> lila.web.ChessmenGuest.publicJs(js),
                    "linked" -> p.isDefined,
                    "persistent" -> p.exists(_.persistent)
                  )
                )

  /* ---- Lessons: private studies managed by Chess Stream (docs/COACHING_DESIGN.md §4.2, §4.4) ---- */

  import lila.study.{ ChessmenStudyNames, Settings, StudyForm, StudyMember, Who }
  import lila.core.study.Visibility
  import lila.core.socket.Sri

  private val apiSri = Sri("chessmen-api")
  private val numberRegex = "[0-9]{6,15}"

  private def jsonBody(body: ByteString): Option[JsObject] =
    scala.util.Try(Json.parse(body.toArray)).toOption.flatMap(_.asOpt[JsObject])

  private def bad(msg: String) = fuccess(BadRequest(jsonError(msg)))

  /* The player's lila account, created like at a first sign-in if it does not exist yet (decision 2026-12-13):
   * named by the number, no email, nothing else. */
  private def ensurePlayer(number: String): Fu[Option[lila.user.User]] =
    val name = UserName(number)
    env.user.repo
      .byId(name.id)
      .flatMap:
        case Some(u) => fuccess(u.some)
        case None =>
          lila.log("chessmen").info(s"Server API: account $number created for a lesson")
          env.user.repo.createWithoutEmail(name)
      .map(_.filter(_.enabled.yes))

  private def roleOf(s: Option[String]): Option[StudyMember.Role] = s match
    case None | Some("read") => StudyMember.Role.Read.some
    case Some("write") => StudyMember.Role.Write.some
    case _ => none

  private def roleName(r: StudyMember.Role) = if r.canWrite then "write" else "read"

  private def importPgn(studyId: StudyId, owner: UserId, pgn: String, name: Option[String]) =
    env.study.api.chessmenImportPgn(studyId, owner, pgn, name)

  /* POST /api/chessmen/study {"owner":"9990000105","ownerName":"Coach Anna","name":"Lesson 1","pgn":"..."}
   * A private study owned by the player (the coach): chat off, no cloning; members only through this API. */
  def studyCreate = Signed: body =>
    jsonBody(body) match
      case None => bad("JSON body expected.")
      case Some(js) =>
        val owner = (js \ "owner").asOpt[String].filter(_.matches(numberRegex))
        val name = (js \ "name").asOpt[String].map(_.trim).filter(_.nonEmpty)
        val pgn = (js \ "pgn").asOpt[String].filter(_.trim.nonEmpty)
        if owner.isEmpty then bad("owner: a player number is required.")
        else if name.isEmpty then bad("name is required.")
        else
          ensurePlayer(owner.get).flatMap:
            case None => fuccess(NotFound(jsonError("Player account is closed.")))
            case Some(user) =>
              val form = StudyForm.FormData(
                name = name.get,
                flair = none,
                visibility = Visibility.`private`,
                computer = Settings.UserSelection.Everyone,
                explorer = Settings.UserSelection.Everyone,
                cloneable = Settings.UserSelection.Nobody,
                shareable = Settings.UserSelection.Member, // students may keep the lesson PGN
                chat = Settings.UserSelection.Nobody,
                sticky = true.some,
                description = false.some
              )
              for
                sc <- env.study.api.create(form)(using Me(user))
                _ <- (js \ "ownerName")
                  .asOpt[String]
                  .flatMap(ChessmenStudyNames.clean)
                  .so(env.study.chessmenNames.set(sc.study.id, user.id, _))
                imported <- pgn.fold(fuccess(List.empty[lila.study.Chapter] -> none[lila.core.data.ErrorMsg])):
                  importPgn(sc.study.id, user.id, _, none)
                // the empty "Chapter 1" made with the study is not needed when the PGN brought chapters
                _ <- imported._1.nonEmpty.so(env.study.api.deleteChapter(sc.study.id, sc.chapter.id)(Who(user.id, apiSri)))
              yield JsonOk(
                Json
                  .obj(
                    "id" -> sc.study.id.value,
                    "url" -> s"${env.net.baseUrl}/study/${sc.study.id}",
                    "chapters" -> imported._1.size
                  )
                  .add("error" -> imported._2.map(_.value))
              )

  /* POST /api/chessmen/study/{id}/import-pgn {"pgn":"...","name":"optional first chapter name"} */
  def studyImportPgn(id: StudyId) = Signed: body =>
    jsonBody(body).flatMap(js => (js \ "pgn").asOpt[String].filter(_.trim.nonEmpty).map(js -> _)) match
      case None => bad("pgn is required.")
      case Some((js, pgn)) =>
        env.study.api
          .byId(id)
          .flatMap:
            case None => fuccess(NotFound(jsonError("No such study.")))
            case Some(study) =>
              importPgn(study.id, study.ownerId, pgn, (js \ "name").asOpt[String].filter(_.trim.nonEmpty))
                .map: (chapters, error) =>
                  JsonOk(Json.obj("chapters" -> chapters.size).add("error" -> error.map(_.value)))

  /* PUT /api/chessmen/study/{id}/member/{number} {"role":"read"|"write","name":"display name"}
   * Grants access (creating the player's account if needed). No acceptance step, no lila notification. */
  def studyMemberPut(id: StudyId, number: String) = Signed: body =>
    val js = jsonBody(body).getOrElse(Json.obj())
    roleOf((js \ "role").asOpt[String]) match
      case None => bad("role must be read or write.")
      case Some(role) =>
        env.study.api
          .byId(id)
          .flatMap:
            case None => fuccess(NotFound(jsonError("No such study.")))
            case Some(study) if study.isOwner(UserName(number).id) => bad("The owner is always a member.")
            case Some(study) =>
              ensurePlayer(number).flatMap:
                case None => fuccess(NotFound(jsonError("Player account is closed.")))
                case Some(user) =>
                  for
                    _ <- env.study.api.chessmenGrant(study.id, user.id, role)
                    _ <- (js \ "name")
                      .asOpt[String]
                      .flatMap(ChessmenStudyNames.clean)
                      .so(env.study.chessmenNames.set(study.id, user.id, _))
                  yield JsonOk(Json.obj("ok" -> true, "player" -> number, "role" -> roleName(role)))

  /* DELETE /api/chessmen/study/{id}/member/{number}: revokes access immediately */
  def studyMemberDelete(id: StudyId, number: String) = Signed: _ =>
    val userId = UserName(number).id
    env.study.api
      .byId(id)
      .flatMap:
        case None => fuccess(NotFound(jsonError("No such study.")))
        case Some(study) if study.isOwner(userId) => bad("The owner cannot be removed; delete the study instead.")
        case Some(study) =>
          for
            _ <- env.study.api.chessmenRevoke(study.id, userId)
            _ <- env.study.chessmenNames.remove(study.id, userId)
          yield JsonOk(Json.obj("ok" -> true, "player" -> number, "member" -> false))

  /* GET /api/chessmen/study/{id}/members: for Chess Stream's consistency checks */
  def studyMembers(id: StudyId) = Signed: _ =>
    env.study.api
      .byId(id)
      .flatMap:
        case None => fuccess(NotFound(jsonError("No such study.")))
        case Some(study) =>
          env.study.chessmenNames
            .of(study.id)
            .map: names =>
              JsonOk(
                Json.obj(
                  "id" -> study.id.value,
                  "members" -> study.members.members.values.toList.map: m =>
                    Json
                      .obj(
                        "player" -> m.id.value,
                        "role" -> roleName(m.role),
                        "owner" -> study.isOwner(m.id)
                      )
                      .add("name" -> names.get(m.id))
                )
              )

  /* GET /api/chessmen/study/{id}/pgn: every chapter as PGN (moves, variations, comments with arrows, orientation),
   * for the lesson builder on chess.men (2026-12-14). Each chapter's ChapterURL tag ends with its chapter id. */
  def studyPgn(id: StudyId) = Signed: _ =>
    env.study.api
      .byId(id)
      .map:
        case None => NotFound(jsonError("No such study."))
        case Some(study) =>
          val flags = lila.study.PgnDump.fullFlags.copy(clocks = false)
          Ok.chunked(env.study.pgnDump.chaptersOf(study, _ => flags).map(p => s"${p.value.trim}\n\n\n"))
            .as("application/x-chess-pgn; charset=utf-8")

  /* DELETE /api/chessmen/study/{id}: deletes the study, its chapters and its display names */
  def studyDelete(id: StudyId) = Signed: _ =>
    env.study.api
      .byId(id)
      .flatMap:
        case None => fuccess(NotFound(jsonError("No such study.")))
        case Some(study) =>
          for
            _ <- env.study.api.delete(study)
            _ <- env.study.chessmenNames.removeStudy(study.id)
          yield JsonOk(Json.obj("ok" -> true, "deleted" -> study.id.value))

  /* ---- Playing strength (TASK #005 phase 1, docs/RATINGS.md) ----
   * Ratings stay server-side: these two actions answer only signed Chess Stream requests. */

  private val seedPerfs: List[PerfKey] = List(PerfKey.bullet, PerfKey.blitz, PerfKey.rapid, PerfKey.classical)

  /* POST /api/chessmen/rating/seed
   * {"number":"9990000105","perfs":{"blitz":{"rating":1300,"deviation":350}, ...}}
   * Sets the starting rating of a time control ONLY while it has no rated game: an established rating is never
   * overwritten. Rating kept within lila's limits (400..4000), deviation within 45..500. */
  def ratingSeed = Signed: body =>
    jsonBody(body) match
      case None => bad("JSON body expected.")
      case Some(js) =>
        val number = (js \ "number").asOpt[String].filter(_.matches(numberRegex))
        val asked = seedPerfs.flatMap: pk =>
          (js \ "perfs" \ pk.value).asOpt[JsObject].flatMap: o =>
            for
              r <- (o \ "rating").asOpt[Int]
              d = (o \ "deviation").asOpt[Int].getOrElse(lila.rating.Glicko.maxDeviation.toInt)
            yield (pk, r, d)
        number match
          case None => bad("number expected.")
          case Some(_) if asked.isEmpty => bad("perfs expected (bullet, blitz, rapid, classical).")
          case Some(n) =>
            ensurePlayer(n).flatMap:
              case None => fuccess(NotFound(jsonError("Account closed.")))
              case Some(u) =>
                asked
                  .sequentially: (pk, r, d) =>
                    env.user.perfsRepo
                      .perfOf(u.id, pk)
                      .flatMap: cur =>
                        if cur.nb > 0 then fuccess(pk.value -> JsString("established"))
                        else
                          val glicko = lila.rating.Glicko.default.copy(
                            rating = r.toDouble.atLeast(lila.rating.Glicko.minRating.value.toDouble)
                              .atMost(lila.rating.Glicko.maxRating.value.toDouble),
                            deviation = d.toDouble.atLeast(lila.rating.Glicko.minDeviation.toDouble)
                              .atMost(lila.rating.Glicko.maxDeviation)
                          )
                          env.user.perfsRepo
                            .setPerf(u.id, pk, cur.copy(glicko = glicko))
                            .inject(pk.value -> JsString("seeded"))
                  .map: res =>
                    lila.log("chessmen").info(s"Server API: rating seed $n ${res.map((k, v) => s"$k=${v.value}").mkString(" ")}")
                    JsonOk(Json.obj("ok" -> true, "number" -> n, "perfs" -> JsObject(res)))

  /* GET /api/chessmen/rating/:number: the internal playing strength, for Chess Stream only (diagnostics,
   * improvement snapshots). Never forwarded to a browser. */
  def ratingGet(number: String) = Signed: _ =>
    env.user.repo
      .byId(UserName(number).id)
      .flatMap:
        case None => fuccess(NotFound(jsonError("No such player.")))
        case Some(u) =>
          env.user.perfsRepo
            .perfsOf(u)
            .map: perfs =>
              JsonOk(
                Json.obj(
                  "number" -> number,
                  "perfs" -> JsObject(seedPerfs.map: pk =>
                    val p = perfs(pk)
                    pk.value -> Json.obj(
                      "rating" -> p.glicko.rating.toInt,
                      "deviation" -> p.glicko.deviation.toInt,
                      "volatility" -> p.glicko.volatility,
                      "games" -> p.nb,
                      "provisional" -> p.glicko.provisional.yes
                    ))
                )
              )

  /* ---- Legal-move dots (chessmen: lila.round.ChessmenBoardDots) ----
   * GET /api/chessmen/player/:number/board-dots: the mode chess.men set (auto, on, off; null = never set), whether the
   *   dots are shown now, and the rating "auto" uses (the highest known speed rating; null = none).
   * PUT /api/chessmen/player/:number/board-dots {"mode": "auto"|"on"|"off"}: stores and applies it (creates the
   *   playground account like the rating seed). Who may change it (member, coach) is decided in chess.men, never here. */
  private def boardDotsJson(number: String, mode: Option[lila.round.ChessmenBoardDots.Mode], shown: Boolean, rating: Option[Int]) =
    JsonOk(Json.obj("number" -> number, "mode" -> mode.map(_.key), "shown" -> shown, "rating" -> rating))

  def boardDotsGet(number: String) = Signed: _ =>
    env.round.chessmenBoardDots
      .state(UserName(number).id)
      .map:
        case None => NotFound(jsonError("No such player."))
        case Some((m, a)) => boardDotsJson(number, m, a.shown, a.rating)

  def boardDotsPut(number: String) = Signed: body =>
    jsonBody(body).flatMap(js => (js \ "mode").asOpt[String]).flatMap(lila.round.ChessmenBoardDots.Mode.apply) match
      case None => bad("mode expected: auto, on or off.")
      case Some(m) =>
        ensurePlayer(number).flatMap:
          case None => fuccess(NotFound(jsonError("Account closed.")))
          case Some(u) =>
            env.round.chessmenBoardDots
              .set(u.id, m)
              .map:
                case None => NotFound(jsonError("No such player."))
                case Some(a) =>
                  lila.log("chessmen").info(s"Server API: board dots $number ${m.key} shown=${a.shown}")
                  boardDotsJson(number, m.some, a.shown, a.rating)

  /* ---- Player progress (CM-P036 M2, docs/reports/CM-P036_M2_REPORT.md) ----
   * GET /api/chessmen/player/:number/progress?games=20
   * Generic and read-only: one player's hidden rating per speed with its recent history, and the player's last
   * finished games. Who may see it (a coach, after the student's consent) is decided in Chess Stream, never here.
   * Signed requests only, like every action of this controller; never forwarded to a browser. Opponents are not
   * described (no alias, no number, not whether it was an AI Player). */
  /* CM-P037: a coach's assignment game for a member. Chess Stream has checked the assignment, the link and the
   * consent; lila starts the AI game it is told to start and remembers the attempt ticket on the game's persona.
   * Body {number, ticket, clock (minutes), increment (s), color white|black|random, level 0 = the member's usual level
   * or 1-6 = beginner..master, book "" or A-F, CM-P037 A4: steer = optional list of UCI moves from the start, at most
   * 40, the coach's thematic opening}. Answers {gameId, path} (path: the member's game page), 409 busy when
   * the member already plays a game, 503 when the AI Player cannot start a game now. */
  def assignmentGame = Signed: body =>
    import lila.core.chessmenAi as cai
    jsonBody(body) match
      case None => bad("Invalid JSON.")
      case Some(js) =>
        val number = (js \ "number").asOpt[String].filter(_.matches(numberRegex))
        val ticket = (js \ "ticket").asOpt[String].filter(_.matches("[A-Za-z0-9_-]{32,64}"))
        val clock = (js \ "clock").asOpt[Int].filter(c => c >= 1 && c <= 60)
        val inc = (js \ "increment").asOpt[Int].filter(i => i >= 0 && i <= 60)
        val white = (js \ "color").asOpt[String] match
          case Some("white") => true.some
          case Some("black") => false.some
          case Some("random") | None => scala.util.Random.nextBoolean().some
          case _ => none
        val level = (js \ "level").asOpt[Int].filter(l => l >= 0 && l <= cai.profiles.size + 1)
        val book = (js \ "book").asOpt[String].getOrElse("")
        // chessmen: CM-P037 A4, the thematic opening line (Chess Stream checked it); lila only keeps it for tbase
        val steer = (js \ "steer").asOpt[List[String]].getOrElse(Nil)
        val steerOk = steer.sizeIs <= 40 && steer.forall(_.matches("[a-h][1-8][a-h][1-8][qrbn]?"))
        // chessmen: CM-P049 T1, a student's thematic game from Practice: the theme id (for the logs) and how many
        // levels below the member's usual one the AI plays (0 or 1); only with chessmen.thematic.enabled
        val theme = (js \ "theme").asOpt[String].filter(_.matches("[A-Za-z0-9_-]{1,100}"))
        val down = (js \ "down").asOpt[Int].getOrElse(0)
        val themeOk = (js \ "theme").isEmpty && down == 0 ||
          (lila.web.Chessmen.thematic && theme.isDefined && (down == 0 || down == 1) && steer.nonEmpty)
        // chessmen: CM-P049 correction, generic start settings for practice and coach templates: a start position
        // (FEN, instead of a steer line) and rated = false (not in the internal rating); a theme game is always unrated
        val fenIn = (js \ "fen").asOpt[String].map(_.trim).filter(_.nonEmpty)
        val fen = (fenIn.map(chess.format.Fen.Full.clean): Option[chess.format.Fen.Full])
          .filter(f => chess.format.Fen.read(f).exists(_.playable(true)))
        val fenOk = fenIn.isEmpty || (fen.isDefined && steer.isEmpty)
        val counted = (js \ "rated").asOpt[Boolean].getOrElse(true) && theme.isEmpty
        (number, ticket, clock, inc, white, level) match
          case (Some(n), Some(t), Some(c), Some(i), Some(w), Some(l))
              if steerOk && themeOk && fenOk && (book.isEmpty || cai.Persona.books.contains(book)) =>
            if !cai.canStartGame then fuccess(ServiceUnavailable(jsonError("The AI Player cannot start a game now.")))
            else
              ensurePlayer(n).flatMap:
                case None => fuccess(NotFound(jsonError("No such player.")))
                case Some(user) =>
                  env.game.gameRepo
                    .countNowPlaying(user.id)
                    .flatMap: playing =>
                      if playing > 0 then fuccess(Conflict(jsonError("busy")))
                      else
                        val config = lila.setup.AiConfig(
                          variant = chess.variant.Standard,
                          timeMode = lila.setup.TimeMode.RealTime,
                          time = c.toDouble,
                          increment = chess.Clock.IncrementSeconds(i),
                          days = scalalib.model.Days(2),
                          level = cai.level(1, cai.settings.drawPersonality), // replaced by the processor
                          color = if w then lila.lobby.TriColor.White else lila.lobby.TriColor.Black
                        )
                        env.setup.processor
                          .assignment(config, t, Option.when(l > 0)(l), Option.when(book.nonEmpty)(book), steer, theme, down, fen, counted)(using
                            Me(user)
                          )
                          .map: pov =>
                            JsonOk(Json.obj("gameId" -> pov.gameId.value, "path" -> s"/${pov.fullId}"))
          case _ => bad("Invalid assignment game.")

  private val progressScan = 300 // finished games read for the history
  private val progressHistory = 30 // history points per speed

  def playerProgress(number: String) = Signed: _ =>
    val nbGames = getInt("games").fold(20)(_.atLeast(0).atMost(50))
    env.user.repo
      .byId(UserName(number).id)
      .flatMap:
        case None => // never played on the playground: no rating changes and no games yet
          fuccess(
            JsonOk(
              Json.obj(
                "number" -> number,
                "perfs" -> JsObject(seedPerfs.map: pk =>
                  pk.value -> Json.obj(
                    "rating" -> lila.rating.Glicko.default.rating.toInt,
                    "deviation" -> lila.rating.Glicko.default.deviation.toInt,
                    "games" -> 0,
                    "provisional" -> true,
                    "history" -> JsArray()
                  )),
                "games" -> JsArray()
              )
            )
          )
        case Some(u) =>
          for
            perfs <- env.user.perfsRepo.perfsOf(u)
            games <- env.game.gameRepo.recentFinishedGamesFromSecondary(u, Max(progressScan))
            mine = games.flatMap(g => g.player(u.id).map(p => (g, p)))
            internal <- env.round.chessmenRatingAfter(mine.map((g, p) => g.id -> p.color))
          yield
            // newest first: the rating after each game that changed it (internal rating, else lila's rated diff)
            val points = mine.flatMap: (g, p) =>
              internal
                .get(g.id)
                .orElse(p.ratingAfter.map(_.value))
                .map(r => (g.perfKey, Json.obj("at" -> g.createdAt.toString, "gameId" -> g.id.value, "rating" -> r)))
            def ending(g: lila.core.game.Game): String =
              import _root_.chess.Status as GS
              g.status match
                case GS.Mate => "mate"
                case GS.Resign => "resign"
                case GS.Outoftime => "time"
                case GS.Timeout => "left"
                case GS.Stalemate => "stalemate"
                case GS.Draw => "agreed"
                case GS.NoStart => "noStart"
                case GS.InsufficientMaterialClaim => "insufficient"
                case _ => "other"
            JsonOk(
              Json.obj(
                "number" -> number,
                "perfs" -> JsObject(seedPerfs.map: pk =>
                  val pf = perfs(pk)
                  pk.value -> Json.obj(
                    "rating" -> pf.glicko.rating.toInt,
                    "deviation" -> pf.glicko.deviation.toInt,
                    "games" -> pf.nb,
                    "provisional" -> pf.glicko.provisional.yes,
                    "history" -> points.collect { case (k, o) if k == pk => o }.take(progressHistory)
                  )),
                "games" -> mine
                  .take(nbGames)
                  .map: (g, p) =>
                    Json
                      .obj(
                        "id" -> g.id.value,
                        "at" -> g.createdAt.toString,
                        "speed" -> g.perfKey.value,
                        "color" -> p.color.name,
                        "result" -> g.winnerColor.fold("draw")(c => if c == p.color then "won" else "lost"),
                        "ending" -> ending(g),
                        "moves" -> (g.playedPlies.value + 1) / 2,
                        "plies" -> g.playedPlies.value, // CM-P037: the site counts assignment games by plies
                        "url" -> s"/${g.id}/${p.color.name}"
                      )
                      .add("clock" -> g.clock.map(_.config.show))
              )
            )
