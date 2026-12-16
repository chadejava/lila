package lila.pool

import java.util.concurrent.ConcurrentHashMap

/* chessmen: multi-time-control Quick Pairing. A member may search several pools at once; each pool is its own
 * actor with its own waves, so two pools could pair the same member at the same moment. Before a pool makes a
 * game it claims its players here, across all pools: the first claim wins, a later one within the window fails
 * and that pool keeps the couple searching (and the paired player then leaves every other pool). Never two
 * games at a time from Quick Pairing. */
private object PoolClaims:

  private val window = 10_000L // ms; also refuses a re-join right after a game was made (client repeating)
  private val claims = ConcurrentHashMap[UserId, java.lang.Long]()

  private def fresh(at: java.lang.Long | Null, now: Long) = at != null && at.longValue > now - window

  def recent(userId: UserId): Boolean = fresh(claims.get(userId), nowMillis)

  def tryClaim(userIds: List[UserId]): Boolean = synchronized:
    val now = nowMillis
    if userIds.exists(u => fresh(claims.get(u), now)) then false
    else
      userIds.foreach(claims.put(_, now))
      if claims.size > 2000 then claims.entrySet.removeIf(e => !fresh(e.getValue, now))
      true
