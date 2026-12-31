package lila.game

import chess.{ Clock, Speed }

import lila.db.dsl.{ *, given }

/* chessmen: filters of the player's own games page /my-games (TASK #017, controllers.Main.myGames).
 * Everything is answered from fields every game already has, with the player index ("us", "ca") narrowing
 * first; no new field, no migration:
 *   - colour: "us" is [white user id or "", black user id] (BSONHandlers), so us.0 / us.1 tell the side;
 *   - result: the winner colour "w" with the side (an AI winner has no user id, so "wid" can't be used);
 *   - speed: the clock "c" starts with the limit byte and the increment byte (BinaryFormat.clock). MongoDB
 *     can test single bits of binary data, so each speed becomes a fixed list of bit patterns over those two
 *     bytes, computed once from chess.Speed itself (the same rule lila uses everywhere). */
object ChessmenMyGames:

  enum Result:
    case Won, Lost, Draw, Aborted
  enum Side:
    case White, Black

  // M-351: reviewed = only the games reviewed with Chessmen AI (the ids come from the chess.men site)
  case class Filter(result: Option[Result], speed: Option[Speed], side: Option[Side], reviewed: Boolean = false):
    def isEmpty = result.isEmpty && speed.isEmpty && side.isEmpty && !reviewed
    def query: List[(String, String)] =
      result.map(r => "result" -> r.toString.toLowerCase).toList ++
        speed.map(s => "speed" -> s.name.toLowerCase).toList ++
        side.map(s => "color" -> s.toString.toLowerCase).toList ++
        reviewed.option("reviewed" -> "1").toList

  val speeds: List[Speed] = List(Speed.Bullet, Speed.Blitz, Speed.Rapid, Speed.Classical)

  def parse(
      result: Option[String],
      speed: Option[String],
      color: Option[String],
      reviewed: Option[String] = None
  ): Filter =
    Filter(
      result.flatMap(r => Result.values.find(_.toString.equalsIgnoreCase(r))),
      speed.flatMap(s => speeds.find(_.name.equalsIgnoreCase(s))),
      color.flatMap(c => Side.values.find(_.toString.equalsIgnoreCase(c))),
      reviewed.contains("1")
    )

  /* M-351: the newest `limit` finished games and every running game; `reviewed`: only these games. Older finished
   * games are only hidden here: they stay in the database and their links keep working. */
  def limited(base: Bdoc, newest: Option[List[GameId]], reviewed: Option[Set[String]]): Bdoc =
    val running = bdoc("s" -> bdoc("$lt" -> chess.Status.Aborted.id))
    val newestSel = newest.map(ids => or(bdoc("_id" -> bdoc("$in" -> ids)), running))
    val reviewedSel = reviewed.map(ids => bdoc("_id" -> bdoc("$in" -> ids.toList)))
    and((base :: newestSel.toList ++ reviewedSel.toList)*)

  def finished(me: UserId): Bdoc = and(Query.user(me), bdoc("s" -> bdoc("$gte" -> chess.Status.Aborted.id)))

  def selector(me: UserId, f: Filter): Bdoc =
    val asWhite = bdoc("us.0" -> me)
    val asBlack = bdoc("us.1" -> me)
    def wonBy(white: Boolean) = bdoc("w" -> white)
    val sideSel = f.side.map:
      case Side.White => asWhite
      case Side.Black => asBlack
    val resultSel = f.result.map:
      case Result.Aborted => bdoc("s" -> chess.Status.Aborted.id)
      case Result.Draw => bdoc("s" -> bdoc("$gte" -> chess.Status.Mate.id), "w" -> bdoc("$exists" -> false))
      case r =>
        val won = r == Result.Won
        f.side match
          case Some(Side.White) => wonBy(won)
          case Some(Side.Black) => wonBy(!won)
          case None => or(asWhite ++ wonBy(won), asBlack ++ wonBy(!won))
    val speedSel = f.speed.map(speedSelector)
    and((Query.user(me) :: sideSel.toList ++ resultSel.toList ++ speedSel.toList)*)

  /* The clock's first two bytes (limit, increment) for every clock that has this speed, as MongoDB bit tests:
   * byte 0 = bits 0-7, byte 1 = bits 8-15. The limit values of one increment are grouped into aligned blocks
   * (fixed high bits), so a speed needs a few hundred small tests at most; MongoDB runs them only on the
   * player's own games. */
  private val speedSelectors: Map[Speed, Bdoc] =
    def limitSeconds(b: Int) = if b <= 180 then b * 60 else (b - 180) * 15
    def blocks(values: List[Int]): List[(Int, Int)] = // (start, size), aligned, covering exactly `values`
      val set = values.toSet
      def go(v: Int, acc: List[(Int, Int)]): List[(Int, Int)] =
        if v > 255 then acc.reverse
        else if !set(v) then go(v + 1, acc)
        else
          var size = 1
          while v % (size * 2) == 0 && size * 2 <= 256 && (v until v + size * 2).forall(set) do size *= 2
          go(v + size, (v, size) :: acc)
      go(0, Nil)
    def bitTest(byte0Start: Int, byte0Size: Int, inc: Int): Bdoc =
      val fixed0 = (0 until 8).filter(bit => (1 << bit) >= byte0Size) // the block's fixed (high) bits
      val set0 = fixed0.filter(bit => (byte0Start & (1 << bit)) != 0)
      val clear0 = fixed0.filterNot(set0.contains)
      val set1 = (0 until 8).filter(bit => (inc & (1 << bit)) != 0).map(_ + 8)
      val clear1 = (0 until 8).filterNot(bit => (inc & (1 << bit)) != 0).map(_ + 8)
      bdoc("c" -> bdoc("$bitsAllSet" -> (set0 ++ set1), "$bitsAllClear" -> (clear0 ++ clear1)))
    val all = for
      inc <- 0 to 180
      b <- 0 to 255
      limit = limitSeconds(b)
      if limit > 0 || inc > 0
    yield (Speed(Clock.Config(Clock.LimitSeconds(limit), Clock.IncrementSeconds(inc))), inc, b)
    speeds
      .map: speed =>
        val tests = all
          .filter(_._1 == speed)
          .groupBy(_._2)
          .toList
          .sortBy(_._1)
          .flatMap: (inc, xs) =>
            blocks(xs.map(_._3).toList.sorted).map((start, size) => bitTest(start, size, inc))
        speed -> bdoc("$or" -> tests)
      .toMap

  def speedSelector(s: Speed): Bdoc = speedSelectors.getOrElse(s, bdoc("_id" -> "-"))
