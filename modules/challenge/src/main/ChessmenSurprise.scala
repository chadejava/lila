package lila.challenge

import lila.db.dsl.{ *, given }

/* chessmen: "Surprise me" friend challenges (Challenge a friend, 2026-12-15). The server picks the
 * position (controllers.Setup.friend); until the game starts, nobody sees it: the challenge page,
 * its JSON and the notification show "Surprise position" instead of the board and FEN.
 * Marked challenge ids are kept in memory for the views and in the collection chessmen_surprise
 * (removed after 7 days, longer than any open challenge) so a restart keeps the surprise. */
object ChessmenSurprise:

  private val ids = scala.collection.concurrent.TrieMap.empty[String, Unit]
  @volatile private var coll: Option[Coll] = None

  def is(id: ChallengeId): Boolean = ids.contains(id.value)
  def is(c: Challenge): Boolean = is(c.id)

  def mark(id: ChallengeId)(using Executor): Funit =
    ids.put(id.value, ())
    coll.so(_.insert.one(bdoc("_id" -> id.value, "at" -> nowInstant)).void.recoverDefault)

  private[challenge] def init(c: Coll)(using Executor): Funit =
    coll = c.some
    val since = nowInstant.minusDays(7)
    for
      _ <- c.delete.one(bdoc("at" -> bdoc("$lt" -> since))).void.recoverDefault
      docs <- c.find(bdoc(), bdoc("_id" -> true).some).cursor[Bdoc]().list(5000).recoverDefault
    yield docs.foreach(_.string("_id").foreach(ids.put(_, ())))
