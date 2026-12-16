package lila.lobby

import lila.core.socket.{ Sri, Sris }

private case class SaveSeek(msg: SetupBus.AddSeek)
private case class RemoveHook(hookId: String)
private case class RemoveSeek(seekId: String)
private case class RemoveHooks(hooks: Set[Hook])
private case class CancelHook(sri: Sri)
// chessmen: a guest's cancel the page waits for; answered in order with the joins (TASK #005 phase 2b)
// chessmen: tc = stop only the search for that clock (multi-time-control Quick Pairing), else all of them
private case class CancelHookAck(
    sri: Sri,
    reason: String,
    promise: Promise[CancelResult],
    tc: Option[String] = None
)
case class CancelResult(paired: Boolean, url: Option[String])
private case class JoinFailed(sris: List[Sri])
private case class CancelSeek(seekId: String, user: LobbyUser)
private case class BiteHook(hookId: String, sri: Sri, user: Option[LobbyUser])
private case class BiteSeek(seekId: String, user: LobbyUser)
private case class JoinHook(sri: Sri, hook: Hook, game: Game, creatorColor: Color)
// chessmen: a guest's search got an AI Player (TASK #011 phase 2); AiJoinFailed: the search goes on
private case class AiJoined(sri: Sri, hook: Hook, game: Game, humanColor: Color)
private case class AiJoinFailed(hook: Hook)
private case class JoinSeek(userId: UserId, seek: Seek, game: Game, creatorColor: Color)
private case class HookSub(member: LobbySocket.Member, value: Boolean)
private case class AllHooksFor(member: LobbySocket.Member, hooks: Seq[Hook])
private case class LeaveBatch(sris: Iterable[Sri])
private case object LeaveAll
private case object Resync
private case class HookIds(ids: Iterable[String])

private case class GetSrisP(promise: Promise[Sris])

enum SetupBus:
  case AddHook(hook: Hook)
  case AddSeek(seek: Seek)
