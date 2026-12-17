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
