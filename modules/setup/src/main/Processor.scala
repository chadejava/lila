package lila.setup

import lila.common.Bus
import lila.core.id.SessionId
import lila.core.perf.UserWithPerfs
import lila.lobby.{ Seek, SetupBus }

final private[setup] class Processor(
    gameApi: lila.core.game.GameApi,
    gameRepo: lila.core.game.GameRepo,
    userApi: lila.core.user.UserApi,
    onStart: lila.core.game.OnStart
)(using Executor, lila.core.game.IdGenerator, lila.core.game.NewPlayer):

  def ai(config: AiConfig)(using me: Option[Me]): Fu[Pov] = for
    me <- me.map(_.value).traverse(userApi.withPerf(_, config.perfType))
    pov <- config.pov(me)
    _ <- gameRepo.insertDenormalized(pov.game)
    _ = onStart.exec(pov.gameId)
  yield pov

  /* chessmen: TASK #027 queen odds (lila-fork/docs/QUEEN_ODDS.md): an AI game from the queen-odds position against
   * the AI Player. Its persona (strategy queenOdds@1, start position) is stored before the game starts, so the AI's
   * first move already plays the strategy. Casual: AI games are never rated. */
  def queenOdds(config: AiConfig)(using me: Option[Me]): Fu[Pov] =
    import lila.core.chessmenAi as cai
    for
      me <- me.map(_.value).traverse(userApi.withPerf(_, config.perfType))
      pov <- config.pov(me)
      _ <- gameRepo.insertDenormalized(pov.game)
      aiWhite = pov.color.black
      _ <- cai.newPersona(
        pov.gameId.value,
        config.level,
        aiWhite = aiWhite,
        origin = "new-game",
        from = none,
        startPly = pov.game.ply.value,
        opponentBand = none,
        clock = pov.game.clock.map(_.config),
        strategy = cai.queenOdds.strategy,
        startFen = config.fen.map(_.value)
      )
      _ = onStart.exec(pov.gameId)
    yield pov

  /* chessmen: CM-P028, a tester's CHARACTER game (e.g. e4cool) against the AI Player in standard play: casual, the
   * member's opponent band and hidden rating as in Quick Pairing, the character pinned in the persona before the AI's
   * first move (tbase profile character-<id>-<speed>). The caller checked chessmenAi.characterFor. */
  def character(config: AiConfig, id: String)(using me: Me): Fu[Pov] =
    import lila.core.chessmenAi as cai
    for
      me <- userApi.withPerf(me.value, config.perfType)
      pov <- config.pov(me.some)
      _ <- gameRepo.insertDenormalized(pov.game)
      rating = me.perf.intRating.value
      _ <- cai.newPersona(
        pov.gameId.value,
        config.level,
        aiWhite = pov.color.black,
        origin = "new-game",
        from = none,
        startPly = pov.game.ply.value,
        opponentBand = cai.strengthBand(rating).some,
        clock = pov.game.clock.map(_.config),
        opponentRating = rating.some, // CM-P003: kept only with persona.log-rating
        character = id.some
      )
      _ = onStart.exec(pov.gameId)
    yield
      lila.log("chessmenAi").info:
        s"cmai t=${java.time.Instant.now} ev=start game=${pov.gameId} who=member character=$id " +
          s"tc=${pov.game.clock.fold("-")(_.config.show)} profile=${cai.profileOf(config.level)}"
      pov

  /* chessmen: CM-P037, a coach's assignment game, started by Chess Stream (ChessmenApi.assignmentGame): an AI game
   * whose persona carries the attempt ticket. fixed: the coach's level (1-5 = beginner..expert, 6 = master), else the
   * member's usual level (master or their band, ladder as in Quick Pairing). Relief never applies (origin
   * "assignment"); lila reports the result to Chess Stream (ChessmenAssignment). No assignment rules in lila.
   * CM-P037 A4: steer = a coach's thematic opening line (UCI), kept on the persona for tbase. */
  def assignment(
      config: AiConfig,
      ticket: String,
      fixed: Option[Int],
      book: Option[String],
      steer: List[String] = Nil,
      theme: Option[String] = None, // CM-P049 T1: a student's thematic game from Practice (the site's theme id)
      down: Int = 0, // CM-P049 T1: levels below the member's usual one (1 = one easier, like relief)
      fen: Option[chess.format.Fen.Full] = None, // CM-P049 correction: a start position (no steer line then)
      counted: Boolean = true, // CM-P049 correction: false = unrated (not in the internal rating)
      title: Option[String] = None, // M-246: the game's title (lila.core.game.ChessmenTitle)
      character: Option[lila.core.chessmenAi.Character] = None // chessmen: M-272, the coach's fixed character (e.g. rookie)
  )(using
      me: Me
  ): Fu[Pov] =
    import lila.core.chessmenAi as cai
    for
      me <- userApi.withPerf(me.value, config.perfType)
      rating = me.perf.intRating.value
      settings = cai.settings
      master = character.isEmpty && fixed.fold(cai.master.applies(me.user.id.value, rating))(_ > cai.profiles.size)
      // M-272: a character's aiLevel band comes from its strength for the speed (as /ai?character)
      profile = character.fold(
        fixed.fold(
          math.max(1, (if master then cai.profiles.size else settings.profileForRating(rating)) - down)
        )(f => math.min(cai.profiles.size, math.max(1, f)))
      )(c => settings.profileForRating(c.strength(config.makeClock.fold("rapid")(cai.speedOf)) | 1500))
      level = cai.level(profile, settings.drawPersonality)
      pov <- fen
        .fold(config)(f => config.copy(variant = chess.variant.FromPosition, fen = f.some))
        .copy(level = level)
        .pov(me.some)
        .map(Processor.titled(_, title)) // chessmen: M-246
      _ <- gameRepo.insertDenormalized(pov.game)
      _ <- cai.newPersona(
        pov.gameId.value,
        level,
        aiWhite = pov.color.black,
        origin = "assignment",
        from = none,
        startPly = pov.game.ply.value,
        opponentBand = cai.strengthBand(rating).some,
        clock = pov.game.clock.map(_.config),
        opponentRating = rating.some,
        master = master,
        assignment = ticket.some,
        fixedBook = book,
        pinned = fixed.isDefined || character.isDefined,
        character = character.map(_.id), // M-272
        steer = steer,
        theme = theme,
        down = if fixed.isDefined || character.isDefined then 0 else down,
        // a FEN that is the initial position gives a standard game: no start position then
        startFen = fen.filter(_ => pov.game.variant.fromPosition).map(_.value),
        counted = counted
      )
      _ = onStart.exec(pov.gameId)
    yield
      lila.log("chessmenAi").info:
        s"cmai t=${java.time.Instant.now} ev=start game=${pov.gameId} who=member origin=assignment " +
          s"tc=${pov.game.clock.fold("-")(_.config.show)} fixed=${fixed.fold("-")(_.toString)} master=$master steer=${steer.size}" +
          character.fold("")(c => s" character=${c.id}") + // M-272
          theme.fold("")(t => s" theme=$t down=$down") + // CM-P049 T1
          fen.fold("")(_ => " fen=yes") + (if counted then "" else " unrated") // CM-P049 correction
      pov

  /* chessmen: M-165, a game from a chess.men play link, started by the site (ChessmenApi.playLinkGame). A member plays
   * by the Quick Pairing rules (hidden rating: steps, ladder, master, relief, roaming characters); a guest plays the
   * guest profile, one easier when the site saw 2 losses in a row. fixed: the level the site chose (1-5 = beginner..
   * expert, 6 = master); a guest never gets master (checked by the caller and here). Casual, like every AI game; the
   * persona keeps the link's short name for the after-game panel. No link rules in lila. */
  def playLink(
      config: AiConfig,
      user: Option[lila.core.user.User],
      fixed: Option[Int],
      easier: Boolean,
      link: String,
      guest: Option[String] = None // chessmen: M-420, the chess.men site's anonymous guest key (play link, no number)
  ): Fu[Pov] =
    import lila.core.chessmenAi as cai
    val settings = cai.settings
    def clamp(f: Int) = math.min(cai.profiles.size, math.max(1, f))
    user match
      case Some(u) =>
        for
          me <- userApi.withPerf(u, config.perfType)
          perf = me.perf
          rating = perf.intRating.value
          reliefLosses <- if fixed.isEmpty then cai.reliefFor(gameRepo, u.id) else fuccess(none)
          roam <-
            if fixed.isDefined then fuccess(none)
            else
              cai.roamFor(
                gameRepo,
                u.id,
                cai.speedOf(chess.Clock.Config(chess.Clock.LimitSeconds((config.time * 60).toInt), config.increment)),
                rating.some.filter(_ => cai.knownRating(perf.nb, perf.glicko.rating, perf.glicko.deviation)),
                reliefLosses
              )
          master = fixed.fold(roam.isEmpty && cai.master.applies(u.id.value, rating))(_ > cai.profiles.size)
          profile = fixed.fold(
            if master then cai.profiles.size else settings.profileForRating(roam.fold(rating)(_._2))
          )(clamp)
          level = cai.level(profile, settings.drawPersonality)
          pov <- config.copy(level = level).pov(me.some)
          _ <- gameRepo.insertDenormalized(pov.game)
          _ <- cai.newPersona(
            pov.gameId.value,
            level,
            aiWhite = pov.color.black,
            origin = "new-game",
            from = none,
            startPly = pov.game.ply.value,
            opponentBand = cai.strengthBand(rating).some,
            clock = pov.game.clock.map(_.config),
            opponentRating = rating.some,
            reliefLosses = reliefLosses,
            master = master,
            character = roam.map(_._1),
            roam = roam.isDefined,
            pinned = fixed.isDefined,
            member = u.id.value.some,
            playLink = link.some
          )
          _ = onStart.exec(pov.gameId)
        yield
          lila.log("chessmenAi").info:
            s"cmai t=${java.time.Instant.now} ev=start game=${pov.gameId} who=member origin=play-link " +
              s"tc=${pov.game.clock.fold("-")(_.config.show)} fixed=${fixed.fold("-")(_.toString)} master=$master"
          pov
      case None =>
        val profile0 = fixed.filter(_ <= cai.profiles.size).fold(settings.guestProfile)(clamp) // never master
        val profile = if easier then math.max(1, profile0 - 1) else profile0
        val level = cai.level(profile, settings.drawPersonality)
        // chessmen: M-420, a guest's link without a fixed level follows the guest rule (welcome AI, then the target)
        val guestKey = guest.filter(_ => fixed.isEmpty).map(g => lila.core.chessmen.guestKey("link:" + g))
        val speed = cai.speedOf(chess.Clock.Config(chess.Clock.LimitSeconds((config.time * 60).toInt), config.increment))
        for
          pick <- guestKey.fold(fuccess(none[String]))(cai.guestLevel(_, speed))
          pov <- config.copy(level = level).pov(none)
          _ <- gameRepo.insertDenormalized(pov.game)
          _ <- cai.newPersona(
            pov.gameId.value,
            level,
            aiWhite = pov.color.black,
            origin = "new-game",
            from = none,
            startPly = pov.game.ply.value,
            opponentBand = none,
            clock = pov.game.clock.map(_.config),
            playLink = link.some,
            plan = pick.map(k => cai.Plan("balanced", "target", 0, 0, pick = k.some)),
            guest = pick.isDefined
          )
          _ <- guestKey.fold(funit)(cai.guestStarted(_, pov.gameId.value))
          _ = onStart.exec(pov.gameId)
        yield
          lila.log("chessmenAi").info:
            s"cmai t=${java.time.Instant.now} ev=start game=${pov.gameId} who=guest origin=play-link " +
              s"tc=${pov.game.clock.fold("-")(_.config.show)} profile=${cai.profileOf(level)} easier=$easier"
          pov

  /* chessmen: M-244, "Can you finish it?": a game against the AI Player from a position the chess.men site stored
   * (code). The player has the side to move; no clock; unrated (persona counted = false, and from a position, so
   * outside the internal rating, the AI ratings, the win target and the statistics); the AI never resigns (the persona's
   * playLink "finish:<code>", ChessmenAiPlayer). Level: a member's usual one (master or the level of their rapid
   * rating, no ladder pick or relief); a guest the guest profile, or the site's fixed level (never master). */
  def playFinish(
      fen: chess.format.Fen.Full,
      user: Option[lila.core.user.User],
      fixed: Option[Int],
      code: String,
      defense: Boolean = false, // chessmen: M-245, "Perfect defense": tbase's finish-defense profile at the top level
      title: Option[String] = None // chessmen: M-246, the game's title (lila.core.game.ChessmenTitle)
  ): Fu[Pov] =
    import lila.core.chessmenAi as cai
    val settings = cai.settings
    def clamp(f: Int) = math.min(cai.profiles.size, math.max(1, f))
    val humanWhite = chess.format.Fen.read(fen).forall(_.color.white)
    val config = AiConfig(
      variant = chess.variant.FromPosition,
      timeMode = TimeMode.Unlimited,
      time = 5d,
      increment = chess.Clock.IncrementSeconds(0),
      days = scalalib.model.Days(2),
      level = cai.level(1, settings.drawPersonality), // replaced below
      color = if humanWhite then lila.lobby.TriColor.White else lila.lobby.TriColor.Black,
      fen = fen.some
    )
    def start(me: lila.core.user.GameUser, profile: Int, rating: Option[Int], master: Boolean): Fu[Pov] =
      val level = cai.level(profile, settings.drawPersonality)
      for
        pov <- config.copy(level = level).pov(me).map(Processor.titled(_, title)) // chessmen: M-246
        _ <- gameRepo.insertDenormalized(pov.game)
        _ <- cai.newPersona(
          pov.gameId.value,
          level,
          aiWhite = pov.color.black,
          origin = "finish",
          from = none,
          startPly = pov.game.ply.value,
          opponentBand = rating.map(cai.strengthBand),
          clock = none,
          startFen = fen.value.some,
          opponentRating = rating,
          counted = false,
          playLink = s"finish:$code".some,
          profileKey = Option.when(defense)(cai.FinishDefense)
        )
        _ = onStart.exec(pov.gameId)
      yield
        lila.log("chessmenAi").info:
          s"cmai t=${java.time.Instant.now} ev=start game=${pov.gameId} who=${if me.isDefined then "member" else "guest"} " +
            s"origin=finish code=$code profile=${if defense then cai.FinishDefense else cai.profileOf(level)} master=$master unrated"
        pov
    user match
      case Some(u) if defense =>
        userApi.withPerf(u, lila.rating.PerfType.Rapid).flatMap: me =>
          start(me.some, cai.profiles.size, me.perf.intRating.value.some, master = false)
      case None if defense => start(none, cai.profiles.size, none, master = false)
      case Some(u) =>
        for
          me <- userApi.withPerf(u, lila.rating.PerfType.Rapid)
          rating = me.perf.intRating.value
          master = fixed.fold(cai.master.applies(u.id.value, rating))(_ > cai.profiles.size)
          profile = fixed.fold(if master then cai.profiles.size else settings.profileForRating(rating))(clamp)
          pov <- start(me.some, profile, rating.some, master)
        yield pov
      case None =>
        start(none, fixed.filter(_ <= cai.profiles.size).fold(settings.guestProfile)(clamp), none, master = false)

  def apiAi(config: ApiAiConfig)(using me: Me): Fu[Pov] = for
    me <- userApi.withPerf(me, config.perfType)
    pov <- config.pov(me.some)
    _ <- gameRepo.insertDenormalized(pov.game)
    _ = onStart.exec(pov.gameId)
  yield pov

  def hook(
      config: HookConfig,
      sri: lila.core.socket.Sri,
      sid: Option[SessionId],
      blocking: lila.core.pool.Blocking,
      aiFallback: Boolean = false, // chessmen: TASK #011 phase 2
      multi: Boolean = false, // chessmen: multi-time-control Quick Pairing
      aiWait: Boolean = true
  )(using me: Option[UserWithPerfs]): Fu[Processor.HookResult] =
    import Processor.HookResult.*
    config.hook(sri, me, sid, blocking) match
      case Left(hook) =>
        fuccess:
          Bus.pub(SetupBus.AddHook(hook.copy(aiFallback = aiFallback, multi = multi, aiWait = aiWait)))
          Created(hook.id)
      case Right(Some(seek)) => me.fold(fuccess(Refused))(u => createSeekIfAllowed(seek, u.id))
      case _ => fuccess(Refused)

  def createSeekIfAllowed(seek: Seek, owner: UserId): Fu[Processor.HookResult] =
    gameApi.countNowPlaying(owner).map { nbPlaying =>
      import Processor.HookResult.*
      if lila.core.game.maxPlaying <= nbPlaying
      then Refused
      else
        Bus.pub(SetupBus.AddSeek(seek))
        Created(seek.id)
    }

object Processor:

  // chessmen: M-246, a new game with the site's title (lila.core.game.ChessmenTitle), before it is stored
  def titled(pov: Pov, title: Option[String]): Pov =
    title.fold(pov)(t => pov.copy(game = pov.game.copy(metadata = pov.game.metadata.copy(title = t.some))))

  enum HookResult:
    case Created(id: String)
    case Refused
