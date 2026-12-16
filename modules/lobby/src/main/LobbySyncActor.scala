package lila.lobby

import scalalib.ThreadLocalRandom
import scalalib.actor.SyncActor

import lila.common.Bus
import lila.core.pool.{ HookThieve, IsClockCompatible }
import lila.core.socket.{ Sri, Sris }
import lila.mon.extensions.*

final private class LobbySyncActor(
    seekApi: SeekApi,
    biter: Biter,
    gameApi: lila.core.game.GameApi,
    hasCurrentPlayban: lila.core.playban.HasCurrentPlayban,
    poolApi: lila.core.pool.PoolApi,
    onStart: lila.core.game.OnStart
)(using Executor, IsClockCompatible)
    extends SyncActor:

  import LobbySyncActor.*

  private val hookRepo = new HookRepo

  private var remoteDisconnectAllAt = nowInstant

  private var socket: SyncActor = new SyncActor:
    val process = { case msg =>
      println(s"stub trouper received: $msg")
    }

  // chessmen: sockets whose seek was just joined (game being created): sri -> (when, game url once known).
  // A cancel arriving after the join is answered "paired", so the page opens the game instead.
  private var justPaired = Map.empty[Sri, (Instant, Option[String])]
  private def markPaired(sri: Sri, url: Option[String]) =
    val cutoff = nowInstant.minusSeconds(60)
    justPaired = justPaired.filter(_._2._1.isAfter(cutoff)) + (sri -> (nowInstant, url))

  // chessmen: AI fallback deadlines of guest searches that allow an AI Player: hook id -> deadline (TASK #011)
  private var aiDeadlines = Map.empty[String, Instant]

  private def tc(hook: Hook) = hook.clock.show
  private def logEnd(hook: Hook, ev: String, extra: String = "") =
    if hook.user.isEmpty then waitLog(ev, hook.id, tc(hook), waitLog.since(hook.createdAt) + extra)

  val process: SyncActor.Receive =

    // solve circular reference
    case SetSocket(actor) => socket = actor

    case msg @ SetupBus.AddHook(hook) =>
      lila.mon.lobby.hook.create.increment()
      // chessmen: a guest's further time control arriving after one of their searches was already paired:
      // dropped, never a second game (multi-time-control Quick Pairing)
      if hook.multi && justPaired.contains(hook.sri) then
        if hook.user.isEmpty then waitLog("late", hook.id, tc(hook), " ev=after-paired")
      else
        justPaired = justPaired - hook.sri // a new search: an earlier pairing no longer answers its cancel
        // chessmen: searches for several clocks live side by side; one for the same clock is replaced
        def replaced(h: Hook) = !(hook.multi && h.multi) || h.clock == hook.clock
        hookRepo
          .bySriAll(hook.sri)
          .filter(replaced)
          .foreach: h =>
            logEnd(h, "switch")
            remove(h)
        hook.sid.so: sid =>
          hookRepo.bySidAll(sid).filter(replaced).foreach(remove)
        addHook(msg)

    case msg @ SetupBus.AddSeek(seek) =>
      lila.mon.lobby.seek.create.increment()
      findCompatible(seek).foreach:
        case Some(s) => this ! BiteSeek(s.id, seek.user)
        case None => this ! SaveSeek(msg)

    case SaveSeek(msg) =>
      seekApi.insert(msg.seek)
      socket ! msg

    case CancelHook(sri) =>
      hookRepo.bySriAll(sri).foreach(remove) // chessmen: all searches of the socket (multi-time-control)

    // chessmen: tc = only the search for that clock, the others go on (multi-time-control Quick Pairing)
    case CancelHookAck(sri, reason, promise, tc) =>
      val all = hookRepo.bySriAll(sri)
      all.filter(h => tc.forall(_ == h.clock.show)) match
        case hooks if hooks.nonEmpty =>
          hooks.foreach: hook =>
            logEnd(hook, if reason == "switch" then "switch" else "cancel", s" reason=$reason")
            remove(hook)
          promise.success(CancelResult(paired = false, url = None))
        case _ if all.nonEmpty => promise.success(CancelResult(paired = false, url = None))
        case _ =>
          promise.success:
            justPaired.get(sri) match
              case Some((_, url)) => CancelResult(paired = true, url = url)
              case None => CancelResult(paired = false, url = None)

    case JoinFailed(sris) => justPaired = justPaired -- sris

    case CancelSeek(seekId, user) =>
      seekApi.removeBy(seekId, user.id)
      socket ! RemoveSeek(seekId)

    case BiteHook(hookId, sri, user) =>
      NoPlayban(user):
        biteHook(hookId, sri, user)

    case BiteSeek(seekId, user) =>
      NoPlayban(user.some):
        gameApi.countNowPlaying(user.id).foreach { nbPlaying =>
          if lila.core.game.maxPlaying > nbPlaying then
            lila.mon.lobby.seek.join.increment()
            seekApi
              .find(seekId)
              .foreach:
                _.foreach: seek =>
                  biter(seek, user).foreach(this.!)
        }

    case msg @ JoinHook(sri, hook, game, creatorColor) =>
      markPaired(hook.sri, s"/${game.pov(creatorColor).fullId}".some)
      markPaired(sri, s"/${game.pov(!creatorColor).fullId}".some)
      onStart.exec(game.id)
      socket ! msg
      remove(hook)

    case msg @ JoinSeek(_, seek, game, _) =>
      onStart.exec(game.id)
      seekApi.archive(seek, game.id)
      socket ! msg
      socket ! RemoveSeek(seek.id)

    // chessmen: the AI game exists: redirect the guest; a cancel now answers "paired" with its url
    case msg @ AiJoined(sri, _, game, humanColor) =>
      markPaired(sri, s"/${game.pov(humanColor).fullId}".some)
      onStart.exec(game.id)
      socket ! msg

    // the AI game could not be created: the search goes on, without a second AI attempt
    case AiJoinFailed(hook) =>
      justPaired = justPaired - hook.sri
      if hookRepo.bySriAll(hook.sri).isEmpty then
        hookRepo.save(hook.copy(aiFallback = false))
        socket ! SetupBus.AddHook(hook)

    case LeaveAll => remoteDisconnectAllAt = nowInstant

    case Tick(promise) =>
      hookRepo.truncateIfNeeded()
      aiFallback()
      socket
        .ask[Sris](GetSrisP.apply)
        .chronometer
        .logIfSlow(100, logger): r =>
          s"GetSris size=${r.sris.size}"
        .mon(lila.mon.lobby.socket.getSris)
        .result
        .logFailure(logger, err => s"broom cannot get sris from socket: $err")
        .foreach(this ! WithPromise(_, promise))

    case WithPromise(Sris(sris), promise) =>
      poolApi.setOnlineSris(Sris(sris))
      val fewSecondsAgo = nowInstant.minusSeconds(5)
      if remoteDisconnectAllAt.isBefore(fewSecondsAgo)
      then
        this ! RemoveHooks:
          hookRepo
            .notInSris(sris)
            .filter: h =>
              !h.boardApi && h.createdAt.isBefore(fewSecondsAgo)
            .toSet ++ hookRepo.hooksToCleanup

      lila.mon.lobby.socket.member.update(sris.size)
      lila.mon.lobby.hook.size.record(hookRepo.size)
      lila.mon.actor.queueSize("lobby").update(queueSize)
      promise.success(())

    case RemoveHooks(hooks) =>
      hooks.foreach: h =>
        logEnd(h, "gone")
        remove(h)

    case Resync => socket ! HookIds(hookRepo.ids)

    case HookSub(member, true) =>
      socket ! AllHooksFor(member, hookRepo.filter(biter.showHookTo(_, member)).toSeq)

    case HookThieve.HookBus.GetCandidates(clock, promise) =>
      promise.success(HookThieve.PoolHooks(hookRepo.poolCandidates(clock)))

    case HookThieve.HookBus.StolenHookIds(ids) =>
      hookRepo.byIds(ids.toSet).foreach(remove)

  private def addHook(msg: SetupBus.AddHook): Unit =
    val hook = msg.hook
    (!hook.compatibleWithPools).so(findCompatible(hook)) match
      case Some(h) =>
        val pairId = ThreadLocalRandom.nextString(8)
        if hook.user.isEmpty then
          waitLog("start", hook.id, tc(hook))
          waitLog("paired", hook.id, tc(hook), s" wait=0.0 pair=$pairId")
        // chessmen: the joining search is never saved, so its own mixed choice is passed on (TASK #020 QA)
        biteHook(h.id, hook.sri, hook.user, pairId, hook.aiFallback.some)
        publishRemoveHook(hook)
      case None =>
        hookRepo.save(msg.hook)
        if hook.user.isEmpty then
          // chessmen: the AI deadline is drawn once and logged with the start (checked every 2 s by Tick)
          val deadline = (hook.aiFallback && hook.aiWait).so:
            lila.core.chessmenAi.settings.drawDeadlineSeconds(lila.core.chessmenAi.speedOf(hook.clock))
          deadline.foreach(s => aiDeadlines = aiDeadlines + (hook.id -> nowInstant.plusSeconds(s)))
          waitLog(
            "start",
            hook.id,
            tc(hook),
            (if hook.aiFallback then " mode=mixed" else " mode=people") + deadline.so(s => s" deadline=$s") +
              hook.multi.so(" multi=1")
          )
        socket ! msg

  /* chessmen: guest searches past their fallback deadline get an AI Player while there is engine capacity
   * (TASK #011 phase 2). Runs inside the actor: the hook is removed here, so a human pairing, an AI pairing and
   * a confirmed cancel can never all happen for one search. */
  private def aiFallback(): Unit =
    aiDeadlines = aiDeadlines.filter((id, _) => hookRepo.byId(id).isDefined)
    val now = nowInstant
    aiDeadlines
      .filter((_, at) => !at.isAfter(now))
      .keys
      .take(2)
      .flatMap(hookRepo.byId)
      .foreach: hook =>
        if lila.core.chessmenAi.canStartGame then
          aiDeadlines = aiDeadlines - hook.id
          remove(hook)
          removeOthers(hook.sri) // chessmen: the guest's other time controls (multi-time-control)
          markPaired(hook.sri, None)
          logEnd(hook, "ai", s" pair=ai-${ThreadLocalRandom.nextString(6)}")
          val joined = biter.ai(hook)
          joined.foreach(this.!)
          joined.failed.foreach: e =>
            logger.warn(s"AI game for hook ${hook.id}: ${e.getMessage}")
            this ! AiJoinFailed(hook)

  private def NoPlayban(user: Option[LobbyUser])(f: => Unit): Unit =
    user
      .so(u => hasCurrentPlayban(u.id))
      .foreach:
        if _ then () else f

  private def biteHook(
      hookId: String,
      sri: Sri,
      user: Option[LobbyUser],
      pairId: String = ThreadLocalRandom.nextString(8),
      joinerAi: Option[Boolean] = None
  ) =
    hookRepo.byId(hookId).foreach { hook =>
      // chessmen: whether the joining player's own search allowed an AI Player (TASK #020); a search that
      // found a waiting one at once was never saved, so it comes as joinerAi (QA 2026-12-16: every
      // substitution for the second player was refused as People only)
      val joinerMixed = joinerAi | hookRepo.bySri(sri).exists(_.aiFallback)
      remove(hook)
      // chessmen: every other search of both players ends (multi-time-control Quick Pairing)
      removeOthers(hook.sri)
      removeOthers(sri)
      // chessmen: from here on, a cancel by either player is answered "paired"
      markPaired(hook.sri, None)
      markPaired(sri, None)
      logEnd(hook, "paired", s" pair=$pairId")
      val joined = biter(hook, sri, user)
      joined.foreach: j =>
        val creatorWhite = j.creatorColor.white
        lila.core.chessmenAi.setMixed(
          j.game.id.value,
          white = if creatorWhite then hook.aiFallback else joinerMixed,
          black = if creatorWhite then joinerMixed else hook.aiFallback
        )
      joined.foreach(this.!)
      joined.failed.foreach(_ => this ! JoinFailed(List(hook.sri, sri)))
    }

  // chessmen: a player who just got a game stops all their other searches (multi-time-control Quick Pairing)
  private def removeOthers(sri: Sri): Unit =
    hookRepo
      .bySriAll(sri)
      .foreach: h =>
        logEnd(h, "elsewhere")
        remove(h)

  private def findCompatible(hook: Hook): Option[Hook] =
    hookRepo.filter(_.compatibleWith(hook)).find { existing =>
      biter.canJoin(existing, hook.user) &&
      !(existing.user, hook.user).tupled
        .so: (u1, u2) =>
          recentlyAbortedUserIdPairs.exists(u1.id, u2.id)
    }

  def registerAbortedGame(g: Game) = recentlyAbortedUserIdPairs.register(g)

  private object recentlyAbortedUserIdPairs:
    private val cache = scalalib.cache.ExpireSetMemo[String](1.hour)
    private def makeKey(u1: UserId, u2: UserId) = String:
      if u1.value < u2.value then s"$u1/$u2" else s"$u2/$u1"

    def register(g: Game) =
      for
        w <- g.whitePlayer.userId
        b <- g.blackPlayer.userId
        if g.sourceIs(_.Lobby)
      do cache.put(makeKey(w, b))
    def exists(u1: UserId, u2: UserId) = cache.get(makeKey(u1, u2))

  private def findCompatible(seek: Seek): Fu[Option[Seek]] =
    seekApi
      .forUser(seek.user)
      .map:
        _.find(_.compatibleWith(seek))

  private def remove(hook: Hook) =
    if hookRepo.exists(hook) then
      hookRepo.remove(hook)
      socket ! RemoveHook(hook.id)
      publishRemoveHook(hook)

  private def publishRemoveHook(hook: Hook): Unit =
    Bus.publishDyn(RemoveHook(hook.id), s"hookRemove:${hook.id}")

private object LobbySyncActor:

  case class SetSocket(actor: SyncActor)

  private case class Tick(promise: Promise[Unit])

  private case class WithPromise[A](value: A, promise: Promise[Unit])

  def start(
      broomPeriod: FiniteDuration,
      resyncIdsPeriod: FiniteDuration
  )(makeActor: () => LobbySyncActor)(using ec: Executor, scheduler: Scheduler) =
    val actor = makeActor()
    Bus.subscribeActor[HookThieve.HookBus](actor)
    Bus.subscribeActor[SetupBus](actor)
    scheduler.scheduleWithFixedDelay(15.seconds, resyncIdsPeriod)(() => actor ! Resync)
    lila.common.LilaScheduler(
      "LobbySyncActor",
      _.Every(broomPeriod),
      _.AtMost(10.seconds),
      _.Delay(7.seconds)
    ):
      actor.ask[Unit](Tick.apply)
    actor
