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
      counted: Boolean = true // CM-P049 correction: false = unrated (not in the internal rating)
  )(using
      me: Me
  ): Fu[Pov] =
    import lila.core.chessmenAi as cai
    for
      me <- userApi.withPerf(me.value, config.perfType)
      rating = me.perf.intRating.value
      settings = cai.settings
      master = fixed.fold(cai.master.applies(me.user.id.value, rating))(_ > cai.profiles.size)
      profile = fixed.fold(
        math.max(1, (if master then cai.profiles.size else settings.profileForRating(rating)) - down)
      )(f => math.min(cai.profiles.size, math.max(1, f)))
      level = cai.level(profile, settings.drawPersonality)
      pov <- fen
        .fold(config)(f => config.copy(variant = chess.variant.FromPosition, fen = f.some))
        .copy(level = level)
        .pov(me.some)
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
        pinned = fixed.isDefined,
        steer = steer,
        theme = theme,
        down = if fixed.isDefined then 0 else down,
        // a FEN that is the initial position gives a standard game: no start position then
        startFen = fen.filter(_ => pov.game.variant.fromPosition).map(_.value),
        counted = counted
      )
      _ = onStart.exec(pov.gameId)
    yield
      lila.log("chessmenAi").info:
        s"cmai t=${java.time.Instant.now} ev=start game=${pov.gameId} who=member origin=assignment " +
          s"tc=${pov.game.clock.fold("-")(_.config.show)} fixed=${fixed.fold("-")(_.toString)} master=$master steer=${steer.size}" +
          theme.fold("")(t => s" theme=$t down=$down") + // CM-P049 T1
          fen.fold("")(_ => " fen=yes") + (if counted then "" else " unrated") // CM-P049 correction
      pov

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

  enum HookResult:
    case Created(id: String)
    case Refused
