package lila.core
package pool

import _root_.chess.{ ByColor, Clock, IntRating }
import alleycats.Zero
import scalalib.bus.NotBuseable

import lila.core.id.GameFullId
import lila.core.perf.PerfKey
import lila.core.rating.RatingRange
import lila.core.socket.Sri
import lila.core.user.UserMarks
import lila.core.userId.*

opaque type Blocking = Set[UserId]
object Blocking extends TotalWrapper[Blocking, Set[UserId]]:
  given Zero[Blocking] = Zero(Set.empty)

opaque type PoolConfigId = String
object PoolConfigId extends OpaqueString[PoolConfigId]

opaque type IsClockCompatible = Clock.Config => Boolean
object IsClockCompatible extends FunctionWrapper[IsClockCompatible, Clock.Config => Boolean]

enum PoolFrom:
  case Socket, Api, Hook

case class PoolMember(
    userId: UserId,
    sri: Sri,
    from: PoolFrom,
    rating: IntRating,
    provisional: Boolean,
    ratingRange: Option[RatingRange],
    marks: UserMarks,
    blocking: Blocking,
    rageSitCounter: Int = 0,
    misses: Int = 0, // how many waves they missed
    aiFallback: Boolean = false, // chessmen: an AI Player may take over after the fallback window (TASK #011)
    // chessmen: multi-time-control Quick Pairing: the player searches several pools at once (joining one does
    // not leave the others), and only one of those searches (the first picked) runs the AI fallback timer
    multi: Boolean = false,
    aiWait: Boolean = true
)

case class Pairing(players: ByColor[(Sri, GameFullId)])
case class Pairings(pairings: List[Pairing])

object HookThieve:

  enum HookBus:
    case GetCandidates(clock: Clock.Config, promise: Promise[PoolHooks])
    case StolenHookIds(ids: Vector[String])

  case class PoolHook(hookId: String, member: PoolMember) extends NotBuseable

  case class PoolHooks(hooks: Vector[PoolHook]) extends NotBuseable

trait PoolApi:
  def setOnlineSris(ids: socket.Sris): Unit
  def poolPerfKeys: Map[PoolConfigId, PerfKey]
  def join(poolId: PoolConfigId, member: PoolMember): Unit
  def leave(poolId: PoolConfigId, user: UserId): Unit
  // chessmen: leave with a confirmation, answered in order with the pool's pairing: true = already paired
  def leaveAck(poolId: PoolConfigId, user: UserId, reason: String): scala.concurrent.Future[Boolean]
  def poolOf(clock: Clock.Config): Option[PoolConfigId]
