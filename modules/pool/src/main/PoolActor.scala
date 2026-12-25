package lila.pool

import org.apache.pekko.actor.*
import org.apache.pekko.pattern.pipe
import scalalib.ThreadLocalRandom

import lila.core.pool.{ HookThieve, PoolFrom, PoolMember }
import lila.core.socket.Sris

final private class PoolActor(
    config: PoolConfig,
    hookThieve: HookThieve,
    gameStarter: GameStarter,
    leaveOthers: (lila.core.pool.PoolConfigId, Iterable[UserId]) => Unit // chessmen
) extends Actor:

  import PoolActor.*

  var members = Vector.empty[PoolMember]

  private var lastPairedUserIds = Set.empty[UserId]

  // chessmen: searches being logged (waitLog): user -> (random search id, start)
  private var searches = Map.empty[UserId, (String, Instant)]
  private def endSearch(userId: UserId, ev: String, extra: String = ""): Unit =
    searches
      .get(userId)
      .foreach: (sid, start) =>
        waitLog(ev, sid, config.id.value, waitLog.since(start) + extra)
        searches = searches - userId

  // chessmen: AI fallback deadlines of the searches that allow an AI Player (TASK #011 phase 2)
  private var aiDeadlines = Map.empty[UserId, Instant]

  var nextWave: Cancellable = scala.compiletime.uninitialized

  given Executor = context.dispatcher

  def scheduleWave() =
    nextWave = context.system.scheduler.scheduleOnce(
      config.wave.every + ThreadLocalRandom.nextInt(1000).orZero.millis,
      self,
      ScheduledWave
    )

  scheduleWave()

  def receive =

    case Join(joiner) if lastPairedUserIds(joiner.userId) || PoolClaims.recent(joiner.userId) =>
    // don't pair someone twice in a row, it's probably a client error
    // chessmen: nor someone who just got a game in another pool (multi-time-control Quick Pairing)

    case Join(joiner) =>
      members.find(m => joiner.userId.is(m.userId)) match
        case None =>
          members = members :+ joiner
          if joiner.from == PoolFrom.Socket then
            val sid = ThreadLocalRandom.nextString(8)
            searches = searches + (joiner.userId -> (sid, nowInstant))
            // chessmen: one fallback deadline per search, drawn once
            val ai = lila.core.chessmenAi.settings
            val deadline = drawDeadline(joiner)
            waitLog(
              "start",
              sid,
              config.id.value,
              (if joiner.aiFallback then " mode=mixed" else " mode=people") + deadline.so(s => s" deadline=$s") +
                joiner.multi.so(" multi=1")
            )
          // #TODO #FIXME race condition. several full waves can be sent here.
          if members.sizeIs >= config.wave.players.value then self ! FullWave
        // chessmen: M-194, also when the join comes from another page (a reload, another tab): the game must be
        // announced to the page that searches now, not to the earlier one
        case Some(existing)
            if existing.ratingRange != joiner.ratingRange || (joiner.aiWait && !existing.aiWait) ||
              existing.sri != joiner.sri =>
          // chessmen: the AI fallback timer moves here when the player drops the search that had it
          val timerMoves = joiner.aiWait && !existing.aiWait
          if timerMoves then
            drawDeadline(joiner).foreach: s =>
              waitLog("ai-wait", searches.get(joiner.userId).so(_._1), config.id.value, s" deadline=$s")
          members = members.map: m =>
            if m == existing then
              m.withRange(joiner.ratingRange)
                .copy(aiWait = existing.aiWait || timerMoves, sri = joiner.sri, from = joiner.from)
            else m
        case _ => // no change
      members

    case Leave(userId, ev) =>
      members
        .find(_.userId == userId)
        .foreach: member =>
          members = members.filterNot(_ == member)
          endSearch(userId, ev) // "switch": joined another pool; "gone": page closed, Board API

    // chessmen: a cancel the player waits for. Answered in order with the waves: once answered "not
    // paired", the member is out and no later wave can pair them; "paired" = the last wave paired them.
    case LeaveAck(userId, reason, promise) =>
      members.find(_.userId == userId) match
        case Some(member) =>
          members = members.filterNot(_ == member)
          endSearch(userId, if reason == "switch" then "switch" else "cancel", s" reason=$reason")
          promise.success(false)
        case None => promise.success(lastPairedUserIds(userId) || PoolClaims.recent(userId))

    case ScheduledWave =>
      monitor.scheduled(monId).increment()
      self ! RunWave

    case FullWave =>
      monitor.full(monId).increment()
      self ! RunWave

    // chessmen: an AI fallback deadline is due (only when someone still waits for it)
    case DeadlineWave =>
      val now = nowInstant
      if aiDeadlines.exists((u, at) => !at.isAfter(now) && members.exists(_.userId == u)) then self ! RunWave

    case RunWave =>
      nextWave.cancel()
      // chessmen: CM-P051, drain mode: no pairing (people or AI); the searches stay and wait for the reopening
      if lila.core.chessmen.drain.on then scheduleWave()
      else
        // #TODO #FIXME race condition.
        hookThieve.candidates(config.clock).pipeTo(self)

    case HookThieve.PoolHooks(hooks) =>
      monitor.withRange(monId).record(members.count(_.hasRange))

      val candidates = members ++ hooks.map(_.member)

      // chessmen: a player searching several pools gets one game: both players are claimed across all pools
      // before their game is made; a couple that cannot be claimed stays in the pool (multi-time-control)
      val pairings = MatchMaking(candidates, config.id).filter(c => PoolClaims.tryClaim(c.userIds.toList))

      val pairedMembers = pairings.flatMap(_.members)

      hookThieve.stolen(
        hooks.filter: h =>
          pairedMembers.exists(m => h.member.userId.is(m.userId)),
        monId
      )

      members = members.diff(pairedMembers).map(_.incMisses)
      pairings.foreach: p =>
        val pairId = ThreadLocalRandom.nextString(8)
        p.members.foreach(m => endSearch(m.userId, "paired", s" pair=$pairId"))

      gameStarter(config, pairings)

      // chessmen: searches past their fallback deadline get an AI Player, one at a time while there is engine
      // capacity; without capacity they keep searching for a person. The actor handles one message at a
      // time, so a search ends exactly once: paired, AI, or cancelled (LeaveAck).
      aiDeadlines = aiDeadlines.filter((u, _) => members.exists(_.userId == u))
      val now = nowInstant
      val aiPaired = members
        .filter(m => aiDeadlines.get(m.userId).exists(!_.isAfter(now)))
        .filter(_ => lila.core.chessmenAi.canStartGame)
        .take(2)
        .filter(m => PoolClaims.tryClaim(List(m.userId)))
      aiPaired.foreach: m =>
        members = members.filterNot(_.userId == m.userId)
        aiDeadlines = aiDeadlines - m.userId
        endSearch(m.userId, "ai", s" pair=ai-${ThreadLocalRandom.nextString(6)}")
        gameStarter.ai(config, m)

      monitor.candidates(monId).record(candidates.size)
      monitor.paired(monId).record(pairedMembers.size)
      monitor.missed(monId).record(members.size)
      pairings.foreach: p =>
        monitor.ratingDiff(monId).record(p.ratingDiff.value)

      lastPairedUserIds = pairedMembers.view.map(_.userId).toSet ++ aiPaired.map(_.userId)
      leaveOthers(config.id, lastPairedUserIds)

      scheduleWave()

    // lila-ws sends us the list of sris currently connected through WS
    // so we can cleanup members that are not connected anymore
    case Sris(sris) =>
      val (kept, gone) = members.partition: member =>
        member.from != PoolFrom.Socket || sris.contains(member.sri)
      members = kept
      gone.foreach(m => endSearch(m.userId, "gone"))

  // chessmen: one AI fallback deadline per search that allows an AI Player and runs the timer, drawn once
  private def drawDeadline(joiner: PoolMember): Option[Int] =
    val deadline = (joiner.aiFallback && joiner.aiWait)
      .so(lila.core.chessmenAi.settings.drawDeadlineSeconds(lila.core.chessmenAi.speedOf(config.clock)))
    deadline.foreach: s =>
      aiDeadlines = aiDeadlines + (joiner.userId -> nowInstant.plusSeconds(s))
      // a wave of its own at the deadline: waves come only every 18-40 s, so waiting for the next one
      // made the AI Player up to a whole wave late. The wave still tries people first.
      context.system.scheduler.scheduleOnce(s.seconds + 100.millis, self, DeadlineWave)
    deadline

  val monitor = lila.mon.lobby.pool.wave
  val monId = config.id.value.replace('+', '_')

private object PoolActor:

  case class Join(member: PoolMember) extends AnyVal
  case class Leave(userId: UserId, ev: String = "gone") // chessmen: ev for the waiting log
  case class LeaveAck(userId: UserId, reason: String, promise: Promise[Boolean])

  case object ScheduledWave
  case object FullWave
  case object DeadlineWave // chessmen
  case object RunWave
