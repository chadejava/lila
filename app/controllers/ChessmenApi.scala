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

  /* chessmen: M-314
   * GET /api/chessmen/player/:number/board -> {"number", "theme"}: the 2D board chosen on Play (a known theme name;
   *   the chess.men board when the player never chose one). Read only; the chess.men site matches it by colour. */
  def boardGet(number: String) = Signed: _ =>
    env.pref.api
      .get(UserName(number).id, _.realTheme.name)
      .map(theme => JsonOk(Json.obj("number" -> number, "theme" -> theme)))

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
   * Generic and read-only: how many games one player played per speed, and the player's last finished games.
   * M-104: no rating, deviation or rating history (internal ratings are only for chess.men admins). Who may see
   * it (a coach, after the student's consent) is decided in Chess Stream, never here.
   * Signed requests only, like every action of this controller; never forwarded to a browser. Opponents are not
   * described (no alias, no number, not whether it was an AI Player). */
  /* CM-P037: a coach's assignment game for a member. Chess Stream has checked the assignment, the link and the
   * consent; lila starts the AI game it is told to start and remembers the attempt ticket on the game's persona.
   * Body {number, ticket, clock (minutes), increment (s), color white|black|random, level 0 = the member's usual level
   * or 1-6 = beginner..master, book "" or A-F, CM-P037 A4: steer = optional list of UCI moves from the start, at most
   * 40, the coach's thematic opening; M-272: character = optional character id (e.g. rookie), configured and switched
   * on in chessmen.ai-fallback.character, the coach's choice (no tester check), fixed in every game}. Answers {gameId, path} (path: the member's game page), 409 busy when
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
        // chessmen: M-272, a fixed character instead of a level (standard start, no theme)
        val characterIn = (js \ "character").asOpt[String].filter(_.nonEmpty)
        val character = characterIn.flatMap(cai.characters.get).filter(_.enabled)
        val characterOk = characterIn.isEmpty || (character.isDefined && fen.isEmpty && theme.isEmpty)
        (number, ticket, clock, inc, white, level) match
          case (Some(n), Some(t), Some(c), Some(i), Some(w), Some(l))
              if characterIn.isDefined && !characterOk =>
            fuccess(BadRequest(jsonError("No such character.")))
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
                          .assignment(config, t, Option.when(l > 0)(l), Option.when(book.nonEmpty)(book), steer, theme, down, fen, counted, titleOf(js), character)(using
                            Me(user)
                          )
                          .map: pov =>
                            JsonOk(Json.obj("gameId" -> pov.gameId.value, "path" -> s"/${pov.fullId}"))
          case _ => bad("Invalid assignment game.")

  def playerProgress(number: String) = Signed: _ =>
    val nbGames = getInt("games").fold(20)(_.atLeast(0).atMost(50))
    env.user.repo
      .byId(UserName(number).id)
      .flatMap:
        case None => // never played on the playground: no games yet
          fuccess(
            JsonOk(
              Json.obj(
                "number" -> number,
                "perfs" -> JsObject(seedPerfs.map(pk => pk.value -> Json.obj("games" -> 0))),
                "games" -> JsArray()
              )
            )
          )
        case Some(u) =>
          for
            perfs <- env.user.perfsRepo.perfsOf(u)
            games <- env.game.gameRepo.recentFinishedGamesFromSecondary(u, Max(nbGames.atLeast(1)))
            mine = games.flatMap(g => g.player(u.id).map(p => (g, p)))
          yield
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
                // chessmen: M-104, games played per speed only: no rating, deviation or rating history (ratings are
                // for chess.men admins only, never for a coach)
                "perfs" -> JsObject(seedPerfs.map(pk => pk.value -> Json.obj("games" -> perfs(pk).nb))),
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

  /* M-124: plain read access for the chess.men site's admin pages. Fixed collections only, fixed operators, at most
   * ChessmenRecords.maxDocs documents and a few seconds per question, no writes.
   * POST /api/chessmen/records {"c":"game5","q":{...},"p":{...},"s":{...},"n":50,"skip":0}
   * {"op":"count"} counts instead, {"op":"stats"} gives the collection's size. Dates: {"$date":"2026-12-22T10:00:00Z"}. */
  def records = Signed: body =>
    import ChessmenRecords.*
    import lila.db.dsl.{ *, given }
    import reactivemongo.api.bson.*
    jsonBody(body) match
      case None => bad("JSON body expected.")
      case Some(js) =>
        val name = (js \ "c").asOpt[String].getOrElse("")
        collections.get(name) match
          case None => bad("Unknown collection.")
          case Some(onlyFields) =>
            val coll = env.mongo.mainDb(lila.core.config.CollName(name))
            val parsed = for
              q <- (js \ "q").asOpt[JsObject].fold(Right(BSONDocument.empty))(doc(_, 0))
              _ <-
                if keysOf(q).forall(k => k.startsWith("$") || onlyFields(top(k))) then Right(())
                else Left("Field not allowed.")
              p <- projection((js \ "p").asOpt[JsObject], onlyFields)
              s <- (js \ "s").asOpt[JsObject].fold(Right(BSONDocument.empty))(sortDoc)
              _ <- if s.elements.forall(e => onlyFields(top(e.name))) then Right(()) else Left("Field not allowed.")
            yield (q, p, s)
            parsed match
              case Left(why) => bad(why)
              case Right((q, p, s)) =>
                (js \ "op").asOpt[String] match
                  case Some("count") => coll.secondary.countSel(q).map(n => JsonOk(Json.obj("n" -> n)))
                  case Some("stats") =>
                    coll
                      .aggregateOne(_.sec): framework =>
                        import framework.*
                        PipelineOperator(
                          BSONDocument("$collStats" -> BSONDocument("storageStats" -> BSONDocument.empty))
                        ) -> Nil
                      .map: r =>
                        val st = r.flatMap(_.getAsOpt[BSONDocument]("storageStats")).getOrElse(BSONDocument.empty)
                        JsonOk(json(BSONDocument(st.elements.filter(e => statFields(e.name)).map(e => e.name -> e.value))))
                  case _ =>
                    val n = (js \ "n").asOpt[Int].getOrElse(50).atLeast(1).atMost(maxDocs)
                    val skip = (js \ "skip").asOpt[Int].getOrElse(0).atLeast(0).atMost(100000)
                    coll.secondary
                      .find(q, p.some)
                      .sort(s)
                      .skip(skip)
                      .maxTimeMs(8000)
                      .cursor[BSONDocument]()
                      .list(n + 1)
                      .map: docs =>
                        JsonOk(Json.obj("docs" -> JsArray(docs.take(n).map(json)), "more" -> (docs.sizeIs > n)))
                      .recover { case e: Exception =>
                        BadRequest(jsonError(s"Query failed: ${e.getClass.getSimpleName}"))
                      }

  /* M-124: lines of lila's own log files modified in the last `hours`, oldest first, the last `limit` kept.
   * kind: level (error and warning lines), cmai, cmwait. needle: an extra text the line must contain. */
  def logLines(kind: String, hours: Int, needle: String, limit: Int) = Signed: _ =>
    val marker: String => Boolean = kind match
      case "cmai" => _.contains("cmai ")
      case "cmwait" => _.contains("cmwait ")
      case _ => ChessmenRecords.levelLine.matches
    val n = needle.take(64)
    Future:
      val (files, lines, matched) =
        ChessmenRecords.logLines(env.config, hours.atLeast(1).atMost(24 * 62), limit.atLeast(1).atMost(50000)): l =>
          marker(l) && (n.isEmpty || l.contains(n))
      JsonOk(
        Json.obj(
          "files" -> files.map((f, at) => Json.obj("name" -> f, "modified" -> at.toString)),
          "matched" -> matched,
          "lines" -> lines.map((i, at, l) => Json.arr(i, l, at.fold[JsValue](JsNull)(a => JsString(a.toString))))
        )
      )

  /* M-124: the server and its live settings, plain values. */
  /* M-162: a coach watches the real games of their own students (the chess.men site checks coach, student and
   * consent, keeps the game id on its server and shows every running game 3 moves late). For each number: the game
   * it plays now, or the given game while the site follows it: start position, moves (SAN), the clock after each
   * half-move, the opponent's per-game alias, the result. Never a rating, a user id or anything that tells an AI
   * opponent from a person. POST {"players":[{"n":"1001001001","game":"abcd1234"}]} (game optional), at most 60. */
  def liveGames = Signed: body =>
    val asked = jsonBody(body)
      .flatMap(js => (js \ "players").asOpt[List[JsObject]])
      .getOrElse(Nil)
      .take(60)
      .flatMap: o =>
        (o \ "n")
          .asOpt[String]
          .filter(_.matches("""\d{6,15}"""))
          .map(_ -> (o \ "game").asOpt[String].filter(_.matches("""\w{8}""")).map(GameId(_)))
    asked
      .parallel: (number, wanted) =>
        val uid = UserName(number).id
        wanted
          .fold(env.round.playing.lastPlayedPlayingId(uid))(id => fuccess(id.some))
          .flatMapz(env.round.proxyRepo.game)
          .flatMap:
            case Some(g) if g.player(uid).isDefined =>
              env.game.gameRepo.initialFen(g).map(fen => liveGameJson(number, g, uid, fen))
            case _ => fuccess(Json.obj("n" -> number, "playing" -> false))
      .map(list => JsonOk(Json.obj("players" -> list)))

  private def liveGameJson(
      number: String,
      g: lila.core.game.Game,
      uid: UserId,
      fen: Option[chess.format.Fen.Full]
  ): JsObject =
    val me = g.player(uid).get
    val them = g.opponent(me)
    Json
      .obj(
        "n" -> number,
        "playing" -> g.playable,
        "game" -> g.id.value,
        "color" -> me.color.name,
        "speed" -> g.perfKey.value,
        "sans" -> g.sans.map(_.value),
        "clocks" -> g.bothClockStates.fold(Vector.empty[Int])(_.map(_.centis)),
        "opponent" -> lila.core.chessmen.alias(them.id.value, them.color.white),
        "status" -> g.status.name
      )
      .add("start" -> fen.map(_.value))
      .add("winner" -> g.winnerColor.map(_.name))
      .add("clock" -> g.clock.map(c => Json.obj("limit" -> c.config.limitSeconds.value, "increment" -> c.config.incrementSeconds.value)))

  /* ---- chessmen: M-165, play links (chess.men/play/<name>): the site keeps the links, counts and limits ---- */

  /* POST {"number"?, "clock" (minutes 1-60), "increment" (0-60), "color" (white|black|random), "opponent" ("auto" or
   * the level 1-6, 6 = master), "easier" (guests: one level easier), "link" (the short name)}. No number = a guest's
   * anonymous game: whoever opens the path plays it. A guest never gets master: refused here.
   * chessmen: M-244, a "Can you finish it?" position: {"finish": the site's position code, "fen", "number"?,
   * "opponent"?} instead of clock, color and link: no clock, the player has the side to move, unrated, the AI never
   * resigns (Processor.playFinish). */
  /* chessmen: M-246, a game's optional title in a start request: "title": {"code": "finish"} (one of our own titles,
   * shown in the reader's language) or {"text": "..."} (free text, at most 60 characters). */
  private def titleOf(js: JsValue): Option[String] =
    import lila.core.game.ChessmenTitle
    (js \ "title" \ "code").asOpt[String].flatMap:
      case "study" => // chessmen M-296: "Play it out" in a study, with the way back to its chapter
        ChessmenTitle.study(
          (js \ "title" \ "study").asOpt[String].getOrElse(""),
          (js \ "title" \ "chapter").asOpt[String].getOrElse("")
        )
      case c => ChessmenTitle.code(c)
      .orElse((js \ "title" \ "text").asOpt[String].flatMap(ChessmenTitle.text))

  def playLinkGame = Signed: body =>
    import lila.core.chessmenAi as cai
    jsonBody(body) match
      case None => bad("Invalid JSON.")
      case Some(js) =>
        val number = (js \ "number").asOpt[String].filter(_.nonEmpty)
        val clock = (js \ "clock").asOpt[Int].filter(c => c >= 1 && c <= 60)
        val inc = (js \ "increment").asOpt[Int].filter(i => i >= 0 && i <= 60)
        val white = (js \ "color").asOpt[String] match
          case Some("white") => true.some
          case Some("black") => false.some
          case Some("random") | None => scala.util.Random.nextBoolean().some
          case _ => none
        val opponent = (js \ "opponent").asOpt[String].getOrElse("auto")
        val fixed = opponent.toIntOption.filter(l => l >= 1 && l <= cai.profiles.size + 1)
        val link = (js \ "link").asOpt[String].filter(_.matches("[a-z][a-z-]{1,39}"))
        val easier = (js \ "easier").asOpt[Boolean].getOrElse(false)
        // chessmen: M-244
        val finish = (js \ "finish").asOpt[String]
        val finishFen = ((js \ "fen").asOpt[String].map(_.trim).filter(_.nonEmpty).map(chess.format.Fen.Full.clean): Option[chess.format.Fen.Full])
          .filter(f => chess.format.Fen.read(f).exists(_.playable(true)))
        (clock, inc, white, link) match
          case _ if number.exists(!_.matches(numberRegex)) => bad("Invalid number.")
          case _ if finish.isDefined =>
            (finish.filter(_.matches("[a-z2-9]{8}")), finishFen) match
              case (Some(code), Some(fen)) if opponent == "auto" || opponent == "defense" || fixed.isDefined =>
                if number.isEmpty && fixed.exists(_ > cai.profiles.size) then bad("A guest never plays master.")
                else if !cai.canStartGame then fuccess(ServiceUnavailable(jsonError("busy")))
                else
                  number
                    .fold(fuccess(none[lila.user.User].some))(n => ensurePlayer(n).map(_.map(_.some)))
                    .flatMap:
                      case None => fuccess(NotFound(jsonError("No such player.")))
                      case Some(user) =>
                        env.setup.processor
                          .playFinish(fen, user, fixed, code, defense = opponent == "defense", title = titleOf(js))
                          .map: pov =>
                            JsonOk(
                              Json.obj("game" -> pov.gameId.value, "path" -> s"/${pov.fullId}", "color" -> pov.color.name)
                            )
              case _ => bad("Invalid finish game.")
          case _ if opponent != "auto" && fixed.isEmpty => bad("Invalid opponent.")
          case _ if number.isEmpty && fixed.exists(_ > cai.profiles.size) => bad("A guest never plays master.")
          case (Some(c), Some(i), Some(w), Some(l)) =>
            if !cai.canStartGame then fuccess(ServiceUnavailable(jsonError("busy")))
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
              number
                .fold(fuccess(none[lila.user.User].some))(n => ensurePlayer(n).map(_.map(_.some)))
                .flatMap:
                  case None => fuccess(NotFound(jsonError("No such player.")))
                  case Some(user) =>
                    env.setup.processor
                      .playLink(config, user, fixed, easier && user.isEmpty, l)
                      .map: pov =>
                        JsonOk(
                          Json.obj("game" -> pov.gameId.value, "path" -> s"/${pov.fullId}", "color" -> pov.color.name)
                        )
          case _ => bad("Invalid play-link game.")

  /* POST {"games":["abcd1234", ...]} (at most 200): per play-link game whether it is over and the human side's result
   * (win, loss, draw; none while it runs or when aborted). Other games: unknown. */
  def playLinkStatus = Signed: body =>
    import lila.core.chessmenAi as cai
    val ids = jsonBody(body)
      .flatMap(js => (js \ "games").asOpt[List[String]])
      .getOrElse(Nil)
      .filter(_.matches("""\w{8}"""))
      .distinct
      .take(200)
    ids
      .parallel: id =>
        cai
          .personaOf(id)
          .flatMap:
            case Some(p) if p.playLink.isDefined =>
              env.game.gameRepo
                .game(GameId(id))
                .map:
                  case None => Json.obj("game" -> id, "known" -> false)
                  case Some(g) =>
                    val human = Color.fromWhite(p.aiColor == "black")
                    val result =
                      if !g.finished || g.status == chess.Status.Aborted || g.status == chess.Status.NoStart then none
                      else g.winnerColor.fold("draw")(c => if c == human then "win" else "loss").some
                    // chessmen: a guest who never moved for 2 minutes has left; the site frees the slot
                    val idle = !g.finishedOrAborted && g.playerMoves(human) == 0 &&
                      g.createdAt.isBefore(nowInstant.minusSeconds(120))
                    Json
                      .obj("game" -> id, "known" -> true, "over" -> g.finishedOrAborted, "moves" -> g.ply.value)
                      // chessmen: M-244, seconds since the last move (a finish game without a move for 24 h is closed)
                      .add("quiet" -> (!g.finishedOrAborted).option(nowSeconds - g.movedAt.toSeconds))
                      .add("result" -> result)
                      .add("idle" -> idle)
                      .add("member" -> g.player(human).userId.isDefined)
            case _ => fuccess(Json.obj("game" -> id, "known" -> false))
      .map(list => JsonOk(Json.obj("games" -> list)))

  /* chessmen: M-244, POST {"game":"abcd1234"}: closes a "Can you finish it?" game without a result (aborted) when
   * nobody moved for 24 hours. Only such games, only while they run. */
  def playLinkClose = Signed: body =>
    import lila.core.chessmenAi as cai
    jsonBody(body).flatMap(j => (j \ "game").asOpt[String]).filter(_.matches("""\w{8}""")) match
      case None => bad("Invalid game.")
      case Some(gid) =>
        cai
          .personaOf(gid)
          .flatMap:
            case Some(p) if p.playLink.exists(_.startsWith("finish:")) =>
              env.game.gameRepo
                .game(GameId(gid))
                .map:
                  case Some(g) if g.playable && g.movedAt.isBefore(nowInstant.minusSeconds(24 * 3600)) =>
                    env.round.roundApi.tell(g.id, lila.core.round.RoundBus.AbortForce)
                    lila.log("chessmen").info(s"finish: game ${g.id} closed after 24 hours without a move")
                    JsonOk(Json.obj("ok" -> true))
                  case Some(g) if !g.playable => JsonOk(Json.obj("ok" -> true, "over" -> true))
                  case Some(_) => Conflict(jsonError("Not quiet for 24 hours."))
                  case None => NotFound(jsonError("No such game."))
            case _ => fuccess(NotFound(jsonError("Not a finish game.")))

  /* POST {"game":"abcd1234","number":"1001001001"}: a guest who signed in keeps a finished play-link game (My games).
   * Only a finished, casual play-link game against the AI Player whose human side has no account yet. The site
   * checked that this browser played it. No rating changes. */
  def playLinkClaim = Signed: body =>
    import lila.core.chessmenAi as cai
    import lila.db.dsl.{ *, given }
    val js = jsonBody(body)
    val id = js.flatMap(j => (j \ "game").asOpt[String]).filter(_.matches("""\w{8}"""))
    val number = js.flatMap(j => (j \ "number").asOpt[String]).filter(_.matches(numberRegex))
    (id, number) match
      case (Some(gid), Some(n)) =>
        cai
          .personaOf(gid)
          .flatMap:
            case Some(p) if p.playLink.isDefined =>
              env.game.gameRepo
                .game(GameId(gid))
                .flatMap:
                  case Some(g) if g.finished && g.rated.no =>
                    val human = Color.fromWhite(p.aiColor == "black")
                    if g.player(human).userId.isDefined then fuccess(Conflict(jsonError("taken")))
                    else if g.player(!human).userId.isDefined || g.player(!human).aiLevel.isEmpty then
                      fuccess(Conflict(jsonError("Not an AI game.")))
                    else
                      ensurePlayer(n).flatMap:
                        case None => fuccess(NotFound(jsonError("No such player.")))
                        case Some(u) =>
                          val us = if human.white then List(u.id.value) else List("", u.id.value)
                          env.game.gameRepo.coll.update
                            .one(bid(g.id) ++ bdoc("us" -> bdoc("$exists" -> false)), bset("us" -> us))
                            .map: r =>
                              if r.n == 1 then
                                lila.log("chessmen").info(s"play link: game ${g.id} kept by its player")
                                JsonOk(Json.obj("ok" -> true))
                              else Conflict(jsonError("taken"))
                  case Some(_) => fuccess(Conflict(jsonError("Not finished.")))
                  case None => fuccess(NotFound(jsonError("No such game.")))
            case _ => fuccess(NotFound(jsonError("Not a play-link game.")))
      case _ => bad("Invalid claim.")

  def serverStatus = Signed: _ =>
    import lila.core.chessmenAi as ai
    import lila.db.dsl.{ *, given }
    env.mongo.mainDb(lila.core.config.CollName("game5")).countAll.map(_.some).recover { case _: Exception => none }.map: games =>
      val rt = java.lang.management.ManagementFactory.getRuntimeMXBean
      def proc(f: String) = scala.util.Try(scala.io.Source.fromFile(f).mkString).toOption
      val mem = proc("/proc/meminfo").fold(Map.empty[String, Long]): s =>
        "(?m)^(\\w+):\\s+(\\d+) kB".r.findAllMatchIn(s).map(m => m.group(1) -> m.group(2).toLong).toMap
      val root = java.io.File("/")
      val m = ai.master
      JsonOk(
        Json
          .obj(
            "commit" -> env.config.getOptional[String]("app.version.commit").getOrElse(""),
            "commitDate" -> env.config.getOptional[String]("app.version.date").getOrElse(""),
            "startedAt" -> java.time.Instant.ofEpochMilli(rt.getStartTime).toString,
            "load" -> proc("/proc/loadavg").fold(List.empty[Double])(
              _.split(' ').take(3).toList.flatMap(_.toDoubleOption)
            ),
            "cores" -> Runtime.getRuntime.availableProcessors,
            "diskFreeBytes" -> root.getUsableSpace,
            "diskTotalBytes" -> root.getTotalSpace,
            "drain" -> lila.core.chessmen.drain.on,
            "settings" -> Json.obj(
              "internalRating" -> env.config
                .getOptional[Boolean]("chessmen.internal-rating.enabled")
                .getOrElse(false),
              "bands" -> ai.settings.bands,
              "ladder" -> Json.obj(
                "enabled" -> ai.ladder.enabled,
                "offset" -> ai.ladder.offset,
                "targets" -> ai.ladder.targets,
                "settledDeviation" -> ai.ladder.settledDeviation
              ),
              "relief" -> Json.obj(
                "enabled" -> ai.relief.enabled,
                "losses" -> ai.relief.losses,
                "windowHours" -> ai.relief.windowHours,
                "steps" -> ai.relief.steps,
                "minPlies" -> ai.relief.minPlies
              ),
              "master" -> Json.obj(
                "enabled" -> m.enabled,
                "from" -> m.from,
                "testers" -> m.testers.toList.sorted,
                "aiRatingExcluded" -> m.aiRatingExcluded.toList.sorted
              ),
              "event" -> ai.event.fold[JsValue](JsNull): e =>
                Json.obj("prefix" -> e.prefix, "from" -> e.from.toString, "to" -> e.to.toString)
            )
          )
          .add("games" -> games)
          .add("memTotalKb" -> mem.get("MemTotal"))
          .add("memAvailableKb" -> mem.get("MemAvailable"))
      )

/* M-124: the rules of ChessmenApi.records and logLines. */
private object ChessmenRecords:
  import reactivemongo.api.bson.*

  val maxDocs = 5000
  private def fields(s: String) = s.split(' ').toSet
  // fixed list: collection -> the only top-level fields that may be read, filtered or sorted on;
  // no account data beyond the id and the creation date
  val collections: Map[String, Set[String]] = Map(
    "game5" -> fields(
      "_id us wid ca ua t an pgni pl p0 p1 is ps pg hp s st c ph cc cl ur cd mt cw cb ra v chd bm so tid iid sid tv w if ck do rules ab ai od ta cmt"
    ),
    "user_perf" -> fields(
      "_id antichess atomic blitz bullet chess960 classical correspondence crazyhouse horde kingOfTheHill puzzle racingkings rapid standard threeCheck ultrabullet"
    ),
    "user4" -> fields("_id createdAt"),
    "chessmen_ci_persona" -> fields(
      "_id aiColor algorithm artifacts assignment at book chances character configVersion difficulty easier event firstAiPly from ladder ladderBasis level master opponentBand opponentRating origin plan playing relief rematchDepth roam speed start steer strategy strength theme thinking timeControl timeWin unrated v"
    ),
    "chessmen_ci_move" -> fields(
      "_id at attempts candidates ci color decision engine fen g move persona phase plan ply timing"
    ),
    "chessmen_ci_game" -> fields(
      "_id aiColor at ci contextRecoveries end engine level origin originalGame persona personality previousGame profile rated speed startPly timeControl"
    ),
    "chessmen_ci_config" -> fields("_id algorithmVersion fetchedAt selector settings"),
    "chessmen_ci_meta" -> fields(
      "_id algorithmVersion at ci configVersion dropped failed maxPending retentionDays since updatedAt written"
    ),
    "chessmen_internal_rating" -> fields(
      "_id at black counted plies reason relief reliefLosses speed status testGame testNote white winner"
    ),
    "chessmen_ai_rating" -> fields("_id at d key nb r seed speed v")
  )
  def top(k: String) = k.takeWhile(_ != '.')
  val statFields = Set("count", "size", "storageSize", "totalIndexSize", "avgObjSize")
  private val operators =
    Set("$gte", "$gt", "$lte", "$lt", "$in", "$nin", "$exists", "$eq", "$ne", "$or", "$and", "$regex")
  val levelLine = "^\\S+ \\[(?i:error|warn)\\].*".r
  private val lineTime = "^(\\d{2}):(\\d{2}):(\\d{2})[.,].*".r

  def keysOf(d: BSONDocument): List[String] = d.elements.toList.flatMap: e =>
    e.value match
      case BSONArray(xs) if e.name == "$or" || e.name == "$and" =>
        xs.toList.collect { case x: BSONDocument => keysOf(x) }.flatten
      case _ => List(e.name)

  private def all[A](xs: Iterable[Either[String, A]]): Either[String, List[A]] =
    xs.foldRight[Either[String, List[A]]](Right(Nil))((x, acc) => for a <- x; l <- acc yield a :: l)

  def value(js: JsValue, depth: Int): Either[String, BSONValue] = js match
    case JsString(s) => Right(BSONString(s))
    case JsNumber(n) =>
      Right(
        if n.isValidInt then BSONInteger(n.toInt)
        else if n.isValidLong then BSONLong(n.toLong)
        else BSONDouble(n.toDouble)
      )
    case JsBoolean(b) => Right(BSONBoolean(b))
    case JsArray(xs) =>
      if xs.sizeIs > maxDocs then Left("Too many values.") else all(xs.map(value(_, depth + 1))).map(BSONArray(_))
    case o: JsObject =>
      (o.value.get("$date"), o.keys.size) match
        case (Some(JsString(d)), 1) =>
          scala.util.Try(java.time.Instant.parse(d)).toOption.toRight("Bad date.").map(i => BSONDateTime(i.toEpochMilli))
        case _ => doc(o, depth + 1)
    case _ => Right(BSONNull)

  def doc(o: JsObject, depth: Int): Either[String, BSONDocument] =
    if depth > 8 then Left("Too deep.")
    else
      all(o.fields.map: (k, v) =>
        if k.startsWith("$") && !operators(k) then Left(s"Operator $k not allowed.")
        else if k == "$regex" && !v.asOpt[String].exists(_.startsWith("^")) then Left("Only a ^ prefix $regex.")
        else value(v, depth).map(k -> _)).map(BSONDocument(_))

  // always an inclusion projection inside the fixed list: asked fields (dotted paths allowed)
  // or, by default, every allowed field minus the excluded ones
  def projection(p: Option[JsObject], only: Set[String]): Either[String, BSONDocument] =
    val asked = p.fold(List.empty[(String, Int)])(_.fields.toList.map((k, v) => k -> v.asOpt[Int].getOrElse(1)))
    if asked.exists((k, _) => k.startsWith("$") || !only(top(k))) then Left("Bad projection.")
    else
      val (in, out) = asked.partition(_._2 != 0)
      val keep =
        if in.nonEmpty then in.map(_._1).filterNot(k => out.exists(_._1 == k))
        else (only -- out.map(_._1)).toList.sorted
      Right(BSONDocument(keep.map(_ -> BSONInteger(1))))

  def sortDoc(s: JsObject): Either[String, BSONDocument] =
    if s.keys.exists(_.startsWith("$")) then Left("Bad sort.")
    else Right(BSONDocument(s.fields.toList.map((k, v) => k -> BSONInteger(if v.asOpt[Int].contains(-1) then -1 else 1))))

  def json(d: BSONDocument): JsObject = JsObject(d.elements.map(e => e.name -> json(e.value)))

  def json(v: BSONValue): JsValue = v match
    case BSONString(s) => JsString(s)
    case BSONInteger(i) => JsNumber(i)
    case BSONLong(l) => JsNumber(l)
    case BSONDouble(d) => if d.isNaN || d.isInfinite then JsNull else JsNumber(d)
    case BSONBoolean(b) => JsBoolean(b)
    case BSONDateTime(ms) => JsString(java.time.Instant.ofEpochMilli(ms).toString)
    case b: BSONBinary => JsString(java.util.Base64.getEncoder.encodeToString(b.byteArray))
    case o: BSONObjectID => JsString(o.stringify)
    case d: BSONDocument => json(d)
    case BSONArray(xs) => JsArray(xs.map(json))
    case BSONNull | BSONUndefined => JsNull
    case other => JsString(other.toString)

  private def home = System.getProperty("user.home")
  private def patterns(c: play.api.Configuration): List[String] =
    c.getOptional[Seq[String]]("chessmen.log-files")
      .map(_.toList)
      .getOrElse(
        List(s"$home/lila-fork/logs/archive/lila.out.*", s"$home/lila-fork/logs/lila.out", "/srv/chessmen/logs/lila.log*")
      )

  private def files(c: play.api.Configuration): List[java.io.File] =
    patterns(c)
      .flatMap: p =>
        val f = java.io.File(p)
        val dir = Option(f.getParentFile)
        val matcher = java.nio.file.FileSystems.getDefault.getPathMatcher("glob:" + f.getName)
        dir.filter(_.isDirectory).fold(Nil)(_.listFiles.toList.filter(x => x.isFile && matcher.matches(x.toPath.getFileName)))
      .distinct
      .sortBy(_.lastModified)

  private val ansi = "\u001b\\[[0-9;]*m".r

  def logLines(c: play.api.Configuration, hours: Int, limit: Int)(
      keep: String => Boolean
  ): (List[(String, java.time.Instant)], List[(Int, Option[java.time.Instant], String)], Int) =
    val cutoffMs = System.currentTimeMillis - hours * 3600_000L
    val chosen = files(c).filter(_.lastModified >= cutoffMs)
    val zone = java.time.ZoneId.systemDefault
    val buf = scala.collection.mutable.Queue.empty[(Int, Option[java.time.Instant], String)]
    var matched = 0
    chosen.zipWithIndex.foreach: (f, i) =>
      scala.util.Try:
        // lines only carry the local time of day: count the day changes, then date them back
        // from the file's last change
        val kept = scala.collection.mutable.ArrayBuffer.empty[(Int, Int, String)] // day, second of day, line
        var day = 0
        var last = -1
        val raw = java.io.FileInputStream(f)
        val in = if f.getName.endsWith(".gz") then java.util.zip.GZIPInputStream(raw) else raw
        val src = scala.io.Source.fromInputStream(in)(using scala.io.Codec.UTF8.onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE))
        try
          src.getLines.foreach: raw =>
            val l = ansi.replaceAllIn(raw, "")
            val sec = l match
              case lineTime(h, m, s) => h.toInt * 3600 + m.toInt * 60 + s.toInt
              case _ => -1
            if sec >= 0 then
              if last >= 0 && sec + 3600 < last then day += 1
              last = sec
            if keep(l) then kept += ((day, last.atLeast(0), l.take(2000)))
        finally src.close()
        val end = java.time.Instant.ofEpochMilli(f.lastModified).atZone(zone)
        val endDate = if last > end.toLocalTime.toSecondOfDay + 3600 then end.toLocalDate.minusDays(1) else end.toLocalDate
        kept.foreach: (d, sec, l) =>
          val at = endDate
            .minusDays(day - d)
            .atStartOfDay(zone)
            .plusSeconds(sec)
            .toInstant
          if at.toEpochMilli >= cutoffMs then
            matched += 1
            buf.enqueue((i, at.some, l))
            if buf.sizeIs > limit then buf.dequeue()
    (chosen.map(f => f.getName -> java.time.Instant.ofEpochMilli(f.lastModified)), buf.toList, matched)
