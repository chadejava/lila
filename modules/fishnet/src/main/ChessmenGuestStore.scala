package lila.fishnet

import reactivemongo.api.bson.*

import lila.core.chessmenAi as cai
import lila.db.dsl.{ *, given }

/* chessmen: M-398 (lila-fork/docs/reports/M-398_REPORT.md), the guest win target, part A.
 *
 * One document per guest in chessmen_guest_ai (M-420; M-398 used chessmen_guest), _id = the guest key (an HMAC of the random id in the guest's cookie, see
 * lila.core.chessmen.guestKey): the chess.men site's state text (level and credit per speed, the newest results; the
 * site's JSON, lila does not read it), the guest's AI games not counted yet (newest 20), updatedAt. No name, no IP, no
 * session. A TTL index removes a guest one year after their last game (chessmen/deploy/ci-log-indexes.js).
 *
 * level: the finished games among `pending` are taken out of the list atomically (two tabs never count a game twice),
 * their results go to the site with the state, and the site's answer (level, new state) is kept. No answer = None:
 * the caller plays today's guest level. started: a new game of the guest is added to `pending`. */
final class ChessmenGuestStore(coll: Coll, gameRepo: lila.core.game.GameRepo)(using Executor) extends cai.GuestStore:

  private val maxPending = 20

  def level(key: String, speed: String): Fu[Option[String]] =
    for
      doc <- coll.one[Bdoc](bid(key))
      state = doc.flatMap(_.string("state")) | ""
      pending = doc.flatMap(_.getAsOpt[List[String]]("pending")) | Nil
      games <- Future.traverse(pending)(id => gameRepo.game(GameId(id)))
      done = games.flatten.filter(counts)
      claimed <-
        if done.isEmpty then fuccess(false)
        else
          coll.update
            .one(
              bdoc("_id" -> key, "pending" -> bdoc("$all" -> done.map(_.id.value))),
              bdoc("$pull" -> bdoc("pending" -> bdoc("$in" -> done.map(_.id.value))))
            )
            .map(_.nModified == 1)
      results = if claimed then done.flatMap(result) else Nil
      answer <- cai.askGuest(speed, state, results.sortBy(-_.at))
      _ <- answer.fold(funit): a =>
        coll.update
          .one(bid(key), bdoc("$set" -> bdoc("state" -> a.state, "updatedAt" -> nowInstant)), upsert = true)
          .void
    yield answer.map(_.pick)

  def started(key: String, gameId: String): Funit =
    coll.update
      .one(
        bid(key),
        bdoc(
          "$push" -> bdoc("pending" -> bdoc("$each" -> List(gameId), "$slice" -> -maxPending)),
          "$set" -> bdoc("updatedAt" -> nowInstant)
        ),
        upsert = true
      )
      .void

  // chessmen: M-420, whose game this is (a rematch of a guest's game): the guest with the game among `pending`
  def guestOf(gameId: String): Fu[Option[String]] =
    coll.primitiveOne[String](bdoc("pending" -> gameId), "_id")

  // a finished game with at least 2 moves each (not aborted, not unstarted)
  private def counts(g: lila.core.game.Game): Boolean =
    g.finished && g.status != chess.Status.NoStart && g.ply.value >= 4

  // the guest's result: the guest is the player without an AI level
  private def result(g: lila.core.game.Game): Option[cai.LevelGame] =
    chess.Color.all.find(c => g.player(c).aiLevel.isEmpty).map: guest =>
      val r = g.winnerColor.fold(0)(w => if w == guest then 1 else -1)
      cai.LevelGame(g.clock.fold("rapid")(c => cai.speedOf(c.config)), r, "", g.movedAt.getEpochSecond)
