package lila.round

import play.api.Configuration

import lila.core.perf.UserWithPerfs
import lila.db.dsl.{ *, given }

/* chessmen: legal-move dots per member (the board's "piece destinations" preference, Pref.destination).
 *
 * chess.men decides the mode of each member (who may change it, onboarding, coaches): auto, on or off, through the
 * server API (PUT /api/chessmen/player/:number/board-dots). lila only stores the mode (chessmen_board_dots, no name)
 * and applies it to the member's preference:
 *   on / off  the dots are shown / not shown;
 *   auto      shown when the member's hidden rating is at least chessmen.board-dots.auto-from (default 1000): the
 *             highest of the bullet, blitz, rapid and classical ratings that are known (played or seeded by chess.men;
 *             a speed never played nor seeded does not count; no known rating = not shown). Checked when the mode is
 *             set and after every counted game (ChessmenInternalRating), so the dots follow the rating.
 * A member chess.men never set keeps lila's preference as it is. The preference itself is hidden from lila's own
 * preferences page (AccountPref): chess.men is the one place to change it. Guests keep lila's default (shown). */
final class ChessmenBoardDots(
    coll: Coll,
    userApi: lila.user.UserApi,
    prefApi: lila.pref.PrefApi,
    autoFrom: Int
)(using Executor):

  import ChessmenBoardDots.*

  private val cmLog = lila.log("chessmen")

  def mode(id: UserId): Fu[Option[Mode]] =
    coll.primitiveOne[String](bid(id), "mode").map(_.flatMap(Mode.apply))

  /* sets the mode and applies it; the answer: whether the dots are shown now, and the rating auto used */
  def set(id: UserId, m: Mode): Fu[Option[Applied]] =
    userApi.withPerfs(id).flatMap:
      case None => fuccess(none)
      case Some(u) =>
        for
          _ <- coll.update.one(bid(id), bdoc("mode" -> m.key, "at" -> nowInstant), upsert = true)
          a <- applyTo(u, m)
        yield a.some

  /* the current state, without changing anything */
  def state(id: UserId): Fu[Option[(Option[Mode], Applied)]] =
    userApi.withPerfs(id).flatMap:
      case None => fuccess(none)
      case Some(u) =>
        for
          m <- mode(id)
          pref <- prefApi.get(u.user)
        yield (m, Applied(pref.destination, best(u))).some

  /* after a counted game: an auto member's dots follow the new rating */
  def recheck(id: UserId): Funit =
    mode(id).flatMap:
      case Some(Mode.Auto) =>
        userApi.withPerfs(id).flatMap(_.so(applyTo(_, Mode.Auto).void))
      case _ => funit

  private def applyTo(u: UserWithPerfs, m: Mode): Fu[Applied] =
    val rating = best(u)
    val show = m match
      case Mode.On => true
      case Mode.Off => false
      case Mode.Auto => rating.exists(_ >= autoFrom)
    for
      pref <- prefApi.get(u.user)
      _ <- (pref.destination != show).so:
        cmLog.info(s"chessmen board dots ${u.user.id} ${m.key} ${rating.fold("-")(_.toString)} -> $show")
        prefApi.setPref(u.user, _.copy(destination = show))
    yield Applied(show, rating)

  private def best(u: UserWithPerfs): Option[Int] =
    speeds
      .map(u.perfs(_))
      .filter(p => p.nb > 0 || p.glicko.rating != 1500d || p.glicko.deviation < lila.rating.Glicko.maxDeviation)
      .map(_.glicko.intRating.value)
      .maxOption

object ChessmenBoardDots:

  enum Mode(val key: String):
    case Auto extends Mode("auto")
    case On extends Mode("on")
    case Off extends Mode("off")
  object Mode:
    def apply(key: String): Option[Mode] = values.find(_.key == key)

  case class Applied(shown: Boolean, rating: Option[Int])

  val speeds: List[PerfKey] = List(PerfKey.bullet, PerfKey.blitz, PerfKey.rapid, PerfKey.classical)

  def autoFrom(c: Configuration): Int =
    c.getOptional[Int]("chessmen.board-dots.auto-from").getOrElse(1000)
