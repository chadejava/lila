package lila.lobby

import play.api.libs.json.*

import lila.common.Json.given
import lila.core.socket.Sri

/* chessmen: M-194. A new game is announced to the waiting page once, over its live connection ("redirect" to the
 * page's socket id). A page that was asleep or reconnecting at that moment (a phone in the background) missed it,
 * kept waiting and searched again, so every search made one more game nobody opened. Now the waiting page also asks
 * here: when its connection comes back, when it becomes visible and every few seconds; and a member who searches
 * again while such a game exists is sent to it instead (LobbySocket, poolIn).
 * Members: their newest game of the last minutes that is not over and in which they have not moved yet (from the
 * database, so it also works after a reload or in another tab). Guests: the game announced to this page, by its
 * socket id (kept in memory for a few minutes). Nothing is logged here. */
final class ChessmenMyGame(gameRepo: lila.core.game.GameRepo, gameApi: lila.core.game.GameApi)(using Executor):

  private val freshSeconds = 10 * 60

  private val guests = lila.memo.CacheApi.scaffeine
    .expireAfterWrite(freshSeconds.seconds)
    .maximumSize(10_000)
    .build[String, JsObject]()

  // the same payload as the "redirect" message of LobbySocket
  def redirectOf(pov: Pov): JsObject =
    Json
      .obj("id" -> pov.fullId, "url" -> s"/${pov.fullId}")
      .add("cookie" -> gameApi.anonCookieJson(pov))

  private[lobby] def announced(sri: Sri, pov: Pov): Unit =
    if pov.player.userId.isEmpty then guests.put(sri.value, redirectOf(pov))

  def ofGuest(sri: String): Option[JsObject] =
    Option.when(sri.nonEmpty && sri.length <= 32)(sri).flatMap(s => Option(guests.getIfPresent(s)))

  // Quick Pairing or a seek; a game against a person the opponent left is aborted by lila, so it is not playable
  def ofMember(userId: UserId): Fu[Option[JsObject]] =
    gameRepo
      .chessmenUnstarted(userId, nowInstant.minusSeconds(freshSeconds), 3)
      .map:
        _.view
          .filter(g => g.sourceIs(_.Pool) || g.sourceIs(_.Lobby))
          .flatMap(g => Pov(g, userId))
          .find(p => p.game.playable && !p.game.playerHasMoved(p.color))
          .map(redirectOf)
