package lila.pool

import org.apache.pekko.actor.*

import lila.core.pool.{ PoolConfigId, PoolMember }
import lila.core.socket.Sris

final class PoolApi(
    val configs: List[PoolConfig],
    hookThieve: HookThieve,
    gameStarter: GameStarter,
    hasCurrentPlayban: lila.core.playban.HasCurrentPlayban,
    rageSitOf: lila.core.playban.RageSitOf,
    system: ActorSystem
)(using Executor)
    extends lila.core.pool.PoolApi:
  import PoolActor.*

  private val actors: Map[PoolConfigId, ActorRef] = configs
    .map: config =>
      config.id -> system
        .actorOf(
          Props(PoolActor(config, hookThieve, gameStarter, leaveOthers)),
          name = s"pool-${config.id}"
        )
    .toMap

  val poolPerfKeys: Map[PoolConfigId, PerfKey] = configs
    .map: config =>
      config.id -> config.perfKey
    .toMap

  def join(poolId: PoolConfigId, member: PoolMember): Unit =
    hasCurrentPlayban(member.userId).foreach:
      case false =>
        actors.foreach: (id, actor) =>
          if id == poolId then
            rageSitOf(member.userId).foreach: rageSit =>
              actor ! Join(member.copy(rageSitCounter = rageSit.counterView))
          else if !member.multi then actor ! Leave(member.userId, "switch")
      case _ =>

  // chessmen: players just paired in one pool leave all the other pools (multi-time-control Quick Pairing)
  private def leaveOthers(from: PoolConfigId, userIds: Iterable[UserId]): Unit =
    if userIds.nonEmpty then
      actors.foreach: (id, actor) =>
        if id != from then userIds.foreach(u => actor ! Leave(u, "elsewhere"))

  def leave(poolId: PoolConfigId, userId: UserId) = sendTo(poolId, Leave(userId))

  // chessmen: see lila.core.pool.PoolApi.leaveAck
  def leaveAck(poolId: PoolConfigId, userId: UserId, reason: String): Fu[Boolean] =
    actors
      .get(poolId)
      .fold(fuFalse): actor =>
        val promise = Promise[Boolean]()
        actor ! LeaveAck(userId, reason, promise)
        promise.future

  def poolOf(clock: chess.Clock.Config): Option[PoolConfigId] =
    configs.find(_.clock == clock).map(_.id)

  def setOnlineSris(ids: Sris): Unit = actors.values.foreach(_ ! ids)

  private def sendTo(poolId: PoolConfigId, msg: Any) =
    actors.get(poolId).foreach(_ ! msg)
