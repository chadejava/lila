package lila.fishnet

import java.io.{ BufferedReader, InputStreamReader, OutputStreamWriter }
import java.util.concurrent.{ ArrayBlockingQueue, LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicLong }

/* chessmen: a small fixed pool of local Stockfish processes for Chess Intelligence opponents in Quick Pairing
 * (TASK #011 phase 2). Not fishnet: no queue in Redis, no clients, no analysis. Each process searches one
 * position at a time with one thread, MultiPV lines, no pondering, and is free again at "bestmove": the AI's
 * thinking time is waited elsewhere, without an engine. Requests wait in one bounded queue; a full queue
 * refuses at once. A process that dies or stops answering is killed and started again.
 *
 * Lines are reported for the side to move (UCI scores).
 */
final class ChessmenEnginePool(
    binary: String,
    processes: Int,
    hashMb: Int,
    queueSize: Int,
    nice: Int
):

  import ChessmenEnginePool.*

  private val log = lila.log("chessmenAi")
  private val queue = ArrayBlockingQueue[Job](queueSize.atLeast(1))
  private val busy = AtomicInteger(0)
  private val restarts = AtomicInteger(0)
  private val searches = AtomicLong(0)
  private val aliveFlags = Array.fill(processes.atLeast(1) + 1)(false)
  // the engine's own name and version ("id name" at start), for the CI decision log (TASK #022 phase 0)
  @volatile private var engineId = "unknown"

  /* Candidate moves of a position. `position` is the UCI position command's argument: "startpos moves ..."
   * (standard castling, e1g1) or "fen ...". CM-P021: with `nodes`, the search also stops after that many nodes.
   * chessmen: CM-P022b, with `searchMoves` only those moves are searched (UCI searchmoves). */
  def search(
      position: String,
      multiPv: Int,
      movetimeMs: Int,
      nodes: Option[Int] = None,
      searchMoves: List[String] = Nil
  ): Fu[Result] =
    val p = Promise[Result]()
    if !queue.offer(Job(position, multiPv, movetimeMs, nowMillis, p, nodes, searchMoves)) then
      fufail(Exception("engine queue full"))
    else p.future

  def queueLength: Int = queue.size
  def busyWorkers: Int = busy.get
  def aliveWorkers: Int = aliveFlags.count(identity)
  def restartCount: Int = restarts.get
  def searchCount: Long = searches.get
  def size: Int = processes
  def queueCapacity: Int = queueSize
  def engineName: String = engineId
  def hash: Int = hashMb

  private def nowMillis = System.currentTimeMillis

  private def workerLoop(n: Int): Unit =
    var engine: Option[Engine] = None
    while true do
      val job = queue.take()
      busy.incrementAndGet()
      try
        if engine.forall(!_.isAlive) then
          engine.foreach(_.kill())
          engine = startEngine(n)
        engine match
          case None => job.promise.tryFailure(Exception("engine could not start"))
          case Some(e) =>
            val waited = nowMillis - job.queuedAt
            val started = nowMillis
            e.run(job) match
              case Right(lines) =>
                searches.incrementAndGet()
                job.promise.trySuccess(
                  Result(lines.lines, lines.depth, (nowMillis - started).toInt, waited.toInt)
                )
              case Left(Rejected(err)) =>
                // the engine refused the position (a wrong input, not a broken engine): no restart, no retry
                log.warn(s"engine $n: $err")
                if !e.ready() then
                  e.kill()
                  engine = None
                  restarts.incrementAndGet()
                job.promise.tryFailure(BadInput(err))
              case Left(err) =>
                log.warn(s"engine $n: $err, restarting")
                e.kill()
                engine = None
                restarts.incrementAndGet()
                job.promise.tryFailure(Exception(err))
      catch
        case e: Throwable =>
          log.warn(s"engine $n: ${e.getMessage}")
          engine.foreach(_.kill())
          engine = None
          restarts.incrementAndGet()
          job.promise.tryFailure(e)
      finally busy.decrementAndGet()

  private def startEngine(n: Int): Option[Engine] =
    try
      val cmd = if nice > 0 then List("nice", "-n", nice.toString, binary) else List(binary)
      val proc = ProcessBuilder(cmd*).redirectErrorStream(true).start()
      val e = Engine(n, proc)
      e.send("uci")
      if !e.waitFor("uciok", 10000, l => if l.startsWith("id name ") then engineId = l.drop(8).trim) then
        e.kill()
        None
      else
        e.send("setoption name Threads value 1")
        e.send(s"setoption name Hash value ${hashMb.atLeast(1)}")
        e.send("setoption name Ponder value false")
        e.send("setoption name UCI_Chess960 value false")
        e.send("isready")
        if e.waitFor("readyok", 10000) then
          aliveFlags(n) = true
          Some(e)
        else
          e.kill()
          None
    catch
      case e: Exception =>
        log.warn(s"engine $n cannot start $binary: ${e.getMessage}")
        None

  private final class Engine(n: Int, proc: Process):
    private val out = OutputStreamWriter(proc.getOutputStream)
    private val lines = LinkedBlockingQueue[String]()
    private def readAll(): Unit =
      val in = BufferedReader(InputStreamReader(proc.getInputStream))
      try
        var l = in.readLine()
        while l != null do
          lines.put(l)
          l = in.readLine()
      catch case _: Exception => ()
    private val reader = Thread(() => readAll(), s"chessmen-engine-$n-out")
    reader.setDaemon(true)
    reader.start()

    def isAlive = proc.isAlive
    def kill(): Unit =
      aliveFlags(n) = false
      proc.destroyForcibly()

    def send(cmd: String): Unit =
      out.write(cmd + "\n")
      out.flush()

    def waitFor(prefix: String, ms: Long, seen: String => Unit = _ => ()): Boolean =
      val end = System.currentTimeMillis + ms
      var found = false
      while !found && System.currentTimeMillis < end do
        val l = lines.poll(end - System.currentTimeMillis, TimeUnit.MILLISECONDS)
        if l != null then
          seen(l)
          if l.startsWith(prefix) then found = true
      found

    /* after a refused position: is the engine still answering? */
    def ready(): Boolean =
      lines.clear()
      send("stop")
      send("isready")
      waitFor("readyok", 2000)

    def run(job: Job): Either[String, Lines] =
      lines.clear()
      send(s"setoption name MultiPV value ${job.multiPv.atLeast(1).atMost(64)}") // CM-P039: the chance search may ask for all moves
      send(s"position ${job.position}")
      // chessmen: CM-P021, a node limit as well (whichever comes first)
      // chessmen: CM-P022b, searchmoves: only the named moves
      val only = if job.searchMoves.isEmpty then "" else job.searchMoves.mkString(" searchmoves ", " ", "")
      send(
        job.nodes.fold(s"go movetime ${job.movetimeMs.atLeast(10)}")(n =>
          s"go nodes ${n.atLeast(1)} movetime ${job.movetimeMs.atLeast(10)}"
        ) + only
      )
      val end = System.currentTimeMillis + job.movetimeMs + 5000
      val best = scala.collection.mutable.Map.empty[Int, (Int, Line)] // multipv -> (depth, line)
      var done = false
      var error = Option.empty[String]
      while !done && error.isEmpty do
        val left = end - System.currentTimeMillis
        if left <= 0 then error = Some("no bestmove in time")
        else
          val l = lines.poll(left, TimeUnit.MILLISECONDS)
          if l == null then error = Some("no bestmove in time")
          // Stockfish refuses a bad position with this line and then ignores "go": stop waiting at once
          else if l.startsWith("info string") && l.contains("ERROR") then error = Some(Rejected(l.drop(12)))
          else if l.startsWith("bestmove") then done = true
          else if l.startsWith("info ") && l.contains(" multipv ") && l.contains(" pv ") then
            parseInfo(l).foreach: (pv, depth, line) =>
              if best.get(pv).forall(_._1 <= depth) then best(pv) = depth -> line
      error match
        case Some(e) => Left(e)
        case None =>
          // the last complete depth: every line reported at it, else what each line reached
          val ordered = best.toList.sortBy(_._1).map(_._2)
          if ordered.isEmpty then Left("no lines")
          else Right(Lines(ordered.map(_._2), ordered.map(_._1).min))

  // started last: every field above exists before a worker runs
  (1 to processes.atLeast(1)).foreach: i =>
    val t = Thread(() => workerLoop(i), s"chessmen-engine-$i")
    t.setDaemon(true)
    t.start()

object ChessmenEnginePool:

  // reply: the opponent's answer Stockfish expects (the line's second move), for the AI's thinking rhythm
  // chessmen: CM-P039, pv: the line's first moves (at most 8), for tbase's chance searches
  case class Line(uci: String, cp: Option[Int], mate: Option[Int], reply: Option[String] = None, pv: List[String] = Nil)
  case class Lines(lines: List[Line], depth: Int)
  case class Result(lines: List[Line], depth: Int, searchMs: Int, queueMs: Int)
  case class Job(
      position: String,
      multiPv: Int,
      movetimeMs: Int,
      queuedAt: Long,
      promise: Promise[Result],
      nodes: Option[Int] = None,
      searchMoves: List[String] = Nil
  )

  /* the input was wrong (the engine refused the position, CI refused the request): trying again cannot help */
  final class BadInput(msg: String) extends Exception(msg)

  /* the engine's error text for a refused position */
  object Rejected:
    private val prefix = "engine rejected the position: "
    def apply(msg: String): String = prefix + msg
    def unapply(err: String): Option[String] = Option.when(err.startsWith(prefix))(err)

  private val Depth = """ depth (\d+)""".r.unanchored
  private val MultiPv = """ multipv (\d+)""".r.unanchored
  private val Cp = """ score cp (-?\d+)""".r.unanchored
  private val Mate = """ score mate (-?\d+)""".r.unanchored
  private val Pv = """ pv ([a-h][1-8][a-h][1-8][qrbn]?)(?: ([a-h][1-8][a-h][1-8][qrbn]?))?""".r.unanchored

  private val UciMove = """[a-h][1-8][a-h][1-8][qrbn]?""".r
  /* chessmen: CM-P039, the line's moves after " pv " (at most 8) */
  def pvOf(l: String): List[String] =
    val i = l.indexOf(" pv ")
    if i < 0 then Nil
    else l.substring(i + 4).split(' ').iterator.takeWhile(m => UciMove.matches(m)).take(8).toList

  // "info depth 12 seldepth 20 multipv 1 score cp 22 ... pv e2e4 c7c5 ..."; bound scores are skipped
  def parseInfo(l: String): Option[(Int, Int, Line)] =
    if l.contains(" lowerbound") || l.contains(" upperbound") then None
    else
      for
        depth <- l match { case Depth(d) => d.toIntOption; case _ => None }
        pv <- l match { case MultiPv(d) => d.toIntOption; case _ => None }
        (uci, reply) <- l match { case Pv(m, r) => Some(m -> Option(r)); case _ => None }
        line <- l match
          case Mate(m) => m.toIntOption.map(x => Line(uci, None, Some(x), reply, pvOf(l)))
          case Cp(c) => c.toIntOption.map(x => Line(uci, Some(x), None, reply, pvOf(l)))
          case _ => None
      yield (pv, depth, line)
