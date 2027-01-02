package lila.round

import chess.rating.glicko.{ Glicko, Player as GlickoPlayer }
import chess.{ ByColor, Color, Outcome, Status }
import play.api.Configuration
import scalalib.actor.AsyncActorSequencer

import lila.core.chessmenAi as cai
import lila.core.perf.UserWithPerfs
import lila.db.dsl.{ *, given }
import lila.rating.GlickoExt.cap
import lila.rating.PerfExt.{ addOrReset, toGlickoPlayer }
import lila.rating.RatingRegulator
import lila.user.UserApi

/* chessmen: CM-P004 (lila-fork/docs/reports/CM-P004_INTERNAL_RATING_DESIGN.md), switch
 * chessmen.internal-rating.enabled (off by default).
 *
 * One hidden rating per speed (lila's Glicko-2, user_perf). lila rates only rated games; chess.men forces friend
 * challenges, rematches, AI games and substitutions to casual, so without this they never move a rating. Here every
 * completed casual game between two members, or between a member and a Chess Intelligence AI Player, updates the
 * hidden rating as well. The game itself stays casual: nothing is written into it (no rating diff), so the players
 * see exactly what they saw before.
 *
 * Each AI difficulty profile (e.g. member-casual, expert) has its own Glicko-2 rating per speed in
 * chessmen_ai_rating, seeded from the CI-REVIEW estimates and updated from results. One record per game in
 * chessmen_internal_rating (counted or the reason it was not), so a game is never counted twice and an admin can
 * see before and after. Neither collection holds a user id or a name.
 *
 * Not counted: rated games (lila's own path), aborted or unfinished games, fewer than minPlies half-moves, endings
 * other than mate/resign/stalemate/draw/time, variants and From Position (Queen Odds starts from a position),
 * guests, bots, marked accounts, lila's own AI levels, and games the AI resigned for a technical failure.
 * A relief game counts for the AI too (chessmen: M-220, CL Lab M-217 A4: every game counts, easier ones included;
 * before, it updated only the member). An unrated game (persona counted = false, CM-P049) updates neither. */
final class ChessmenInternalRating(
    aiColl: Coll,
    logColl: Coll,
    userApi: UserApi,
    settings: ChessmenInternalRating.Settings,
    memberCounted: UserId => Funit = _ => funit // chessmen: legal-move dots follow the rating (ChessmenBoardDots)
)(using Executor, Scheduler):

  import ChessmenInternalRating.*

  private val queue = AsyncActorSequencer(
    maxSize = Max(512),
    timeout = 10.seconds,
    name = "chessmenInternalRating",
    lila.mon.asyncActorMonitor.full
  )

  def enabled = settings.enabled

  // CM-P006: the ladder levels' ratings (shared across speeds) for the level choice in lila.core.chessmenAi
  private val ladderLoaded: Funit =
    if !settings.enabled then funit
    else
      aiColl
        .list[Bdoc](bdoc("speed" -> sharedSpeed))
        .map:
          _.foreach: d =>
            for
              k <- d.string("key")
              r <- d.getAsOpt[Double]("r")
              dev <- d.getAsOpt[Double]("d")
            do cai.setLadderMeasured(k, r, dev)
        .recover { case e: Exception => cmLog.warn("chessmen internal rating: ladder ratings not loaded", e) }

  // chessmen: CM-P047, the characters' own ratings per speed, for the roaming choice in lila.core.chessmenAi
  private val charactersLoaded: Funit =
    if !settings.enabled then funit
    else
      aiColl
        .list[Bdoc](bdoc("key" -> bdoc("$regex" -> "^character-")))
        .map:
          _.foreach: d =>
            for
              k <- d.string("key")
              r <- d.getAsOpt[Double]("r")
            do cai.setCharacterRating(k, r)
        .recover { case e: Exception => cmLog.warn("chessmen internal rating: character ratings not loaded", e) }

  /* called by the Finisher for every finished, non-aborted game; never fails the game's end */
  def apply(game: Game, users: ByColor[Option[UserWithPerfs]]): Unit =
    if settings.enabled && game.rated.no then
      val technical = cai.isTechnical(game.id.value)
      val personaFu =
        if cai.isCi(game.aiLevel) then cai.personaOf(game.id.value).recover { case _: Exception => none }
        else fuccess(none)
      personaFu
        .flatMap: persona =>
          val who = users.map(_.map(u => Who(u.id, u.user.isBot, u.user.lame)))
          // chessmen: M-191, the AI's last evaluation, for the time-loss rule
          val aiEval = cai.takeAiEval(game.id.value)
          decide(game, who, persona, technical, settings.minPlies, settings.aiMinPlies, aiEval = aiEval) match
            case Left(TimeWin) =>
              cmLog.info(s"chessmen internal rating ${game.id}: won on the board, lost on time (AI eval ${aiEval | 0})")
              queue(skip(game, TimeWin).flatMap(_ => cai.markTimeWin(game.id.value)))
            case Left(reason) => queue(skip(game, reason))
            case Right(sides) => queue(update(game, sides, persona.flatMap(_.relief)))
        .recover { case e: Exception => cmLog.warn(s"chessmen internal rating ${game.id}", e) }

  private def skip(game: Game, reason: String): Funit =
    logColl
      .exists(bid(game.id))
      .flatMap: done =>
        (!done).so:
          logColl.insert
            .one(
              bdoc(
                "_id" -> game.id,
                "at" -> nowInstant,
                "speed" -> game.perfKey.value,
                "plies" -> game.playedPlies.value,
                "status" -> game.status.toString,
                "counted" -> false,
                "reason" -> reason
              )
            )
            .void

  private def update(game: Game, sides: ByColor[Side], relief: Option[cai.ReliefInfo] = none): Funit =
    val pk = game.perfKey
    logColl
      .exists(bid(game.id))
      .flatMap: done =>
        (!done).so:
          for
            white <- load(sides.white, pk)
            black <- load(sides.black, pk)
            before = ByColor(white, black)
            outcome <- game.outcome.fold(fufail[Outcome]("no outcome"))(fuccess)
            after <- Future.fromTry(compute(pk, before.map(_.player), outcome, game.variant))
            sw <- save(game, pk, white, after.white)
            sb <- save(game, pk, black, after.black)
            saved = ByColor(sw, sb)
            _ <- logColl.insert.one(
              bdoc(
                "_id" -> game.id,
                "at" -> nowInstant,
                "speed" -> pk.value,
                "plies" -> game.playedPlies.value,
                "status" -> game.status.toString,
                "winner" -> game.winnerColor.map(_.name),
                "counted" -> true,
                "white" -> saved.white,
                "black" -> saved.black,
                // CM-P011: a relief game (the member is rated, the AI is not)
                "relief" -> Option.when(relief.isDefined)(true),
                "reliefLosses" -> relief.map(_.losses)
              )
            )
            // chessmen: an "auto" member's legal-move dots follow the new rating (never fails the record)
            _ <- List(sides.white, sides.black)
              .collect { case Side.Member(id) => id }
              .sequentiallyVoid(id => memberCounted(id).recover { case e: Exception => cmLog.warn(s"board dots $id", e) })
          yield cmLog.info(
            s"chessmen internal rating ${game.id} ${pk.value} " +
              s"white ${saved.white.string("kind").orZero} ${saved.white.int("before").orZero}->${saved.white.int("after").orZero} " +
              s"black ${saved.black.string("kind").orZero} ${saved.black.int("before").orZero}->${saved.black.int("after").orZero}"
          )

  private def load(side: Side, pk: PerfKey): Fu[Loaded] = side match
    case Side.Member(id) => userApi.perfOf(id, pk).map(p => Loaded.Member(id, p))
    case Side.Ai(key, counts) =>
      aiColl
        .one[Bdoc](bid(aiId(key, pk)))
        .map: doc =>
          val seed = settings.seedOf(key, aiSpeed(key, pk))
          val player = doc
            .flatMap: d =>
              for
                r <- d.getAsOpt[Double]("r")
                dev <- d.getAsOpt[Double]("d")
                v <- d.getAsOpt[Double]("v")
              yield GlickoPlayer(Glicko(r, dev, v), d.getAsOpt[Int]("nb").orZero, d.getAsOpt[Instant]("at"))
            .getOrElse(seedPlayer(seed, settings.seedDeviation))
          Loaded.Ai(key, counts, seed, player)

  private def save(game: Game, pk: PerfKey, before: Loaded, after: Glicko): Fu[Bdoc] = before match
    case Loaded.Member(id, perf) =>
      val next = perf.addOrReset(lila.mon.round.error.glicko, s"chessmen game ${game.id}")(after, game.movedAt)
      userApi
        .setPerf(id, pk, next)
        .inject(
          bdoc(
            "kind" -> "member",
            "before" -> perf.glicko.intRating.value,
            "after" -> next.glicko.intRating.value,
            "rdBefore" -> perf.glicko.deviation.toInt,
            "rd" -> next.glicko.deviation.toInt,
            "nb" -> next.nb
          )
        )
    case Loaded.Ai(key, counts, seed, player) =>
      val next = aiNext(player.glicko, after)
      val write =
        if !counts then funit
        else
          val settled = cai.ladder.settledDeviation
          val switched = isLadder(key) && player.glicko.deviation >= settled && next.deviation < settled
          if switched then
            // CM-P006: from now on this level is chosen by its measured rating instead of its target
            cmLog.info(
              s"chessmen ladder switch $key: measured ${next.intRating.value} (deviation ${next.deviation.toInt}) " +
                s"replaces target ${settings.seedOf(key, aiSpeed(key, pk))} after game ${game.id}"
            )
          if isLadder(key) then cai.setLadderMeasured(key, next.rating, next.deviation)
          if key.startsWith("character-") then cai.setCharacterRating(key, next.rating) // CM-P047
          aiColl.update
            .one(
              bid(aiId(key, pk)),
              set(
                "key" -> key,
                "speed" -> aiSpeed(key, pk),
                "r" -> next.rating,
                "d" -> next.deviation,
                "v" -> next.volatility,
                "seed" -> seed,
                "at" -> game.movedAt
              ) ++ inc("nb" -> 1) ++ (if switched then bdoc("$min" -> bdoc("settledAt" -> game.movedAt)) else bdoc()),
              upsert = true
            )
            .void
      write.inject(
        bdoc(
          "kind" -> "ai",
          "key" -> key,
          "before" -> player.glicko.intRating.value,
          "after" -> (if counts then next else player.glicko).intRating.value,
          "rdBefore" -> player.glicko.deviation.toInt,
          "rd" -> (if counts then next else player.glicko).deviation.toInt,
          "updated" -> counts
        )
      )

object ChessmenInternalRating:

  private val cmLog = lila.log("chessmen")

  // CM-P004 seeds (CI-REVIEW-20261218 estimates), approved by Chacha; config chessmen.internal-rating.ai-seeds overrides
  val defaultSeeds: Map[String, Int] = Map(
    // chessmen: M-220, CL Lab M-217 A4 (blitz; bullet below as "key:bullet"; rapid and classical use blitz)
    "member-rookie" -> 100, // chessmen: M-394, the lowest win-target level (Rookie's approved strength)
    "member-beginner" -> 450,
    "member-easy" -> 800, // chessmen: M-230, CL Lab M-228 (was 1100 / 1150)
    "member-easy:bullet" -> 850,
    "member-casual" -> 1350, // M-230 (was 1250 / 1300)
    "member-casual:bullet" -> 1400,
    "member-intermediate" -> 1516,
    "member-intermediate:bullet" -> 1635,
    "member-advanced" -> 1795,
    "member-advanced:bullet" -> 1897,
    "member-expert" -> 1950,
    "member-expert:bullet" -> 2074,
    "member-master" -> 2447, // CM-P021
    "member-master:bullet" -> 2632,
    "member-improver-500" -> 500,
    "member-improver-650" -> 650,
    "member-improver-800" -> 800,
    "member-improver-950" -> 985, // M-230 (was 950)
    "member-improver-950:bullet" -> 1035,
    "member-improver-1100" -> 1165, // M-230
    "member-improver-1100:bullet" -> 1215,
    "beginner" -> 1300,
    "casual" -> 1600,
    "intermediate" -> 1900,
    "advanced" -> 2200,
    "expert" -> 2500
  ) ++ cai.Ladder.defaultTargets.zipWithIndex.map((t, i) => cai.Ladder.key(i + 1) -> t) ++ // CM-P006: seeds = targets
    cai.Character.seeds // CM-P028: a character's strength per speed (Lichess - 300)

  case class Settings(
      enabled: Boolean = false,
      seeds: Map[String, Int] = defaultSeeds,
      seedDeviation: Double = 350,
      minPlies: Int = 4, // the members' ratings
      aiMinPlies: Int = 10 // CM-P006: the AI's own rating only from games of at least this many half-moves
  ):
    // an event prefix that has no seed of its own (e.g. pulung-expert) starts from the plain profile's seed
    // chessmen: M-220, a seed of its own per speed ("member-easy:bullet") comes first
    def seedOf(key: String, speed: String = ""): Int =
      seeds
        .get(s"$key:$speed")
        .orElse(seeds.get(key))
        .orElse(seeds.get(key.drop(key.lastIndexOf('-') + 1)))
        .getOrElse(1500)

  object Settings:
    def load(c: Configuration): Settings =
      val base = "chessmen.internal-rating"
      c.getOptional[Configuration](base)
        .fold(Settings()): s =>
          val seeds = s
            .getOptional[Configuration]("ai-seeds")
            .fold(Map.empty[String, Int]): m =>
              m.subKeys.toList.flatMap(k => m.getOptional[Int](k).map(k -> _)).toMap
          Settings(
            enabled = s.getOptional[Boolean]("enabled").getOrElse(false),
            seeds = defaultSeeds ++ seeds,
            seedDeviation = s.getOptional[Int]("seed-deviation").fold(350d)(_.toDouble),
            minPlies = s.getOptional[Int]("min-plies").getOrElse(4),
            aiMinPlies = s.getOptional[Int]("ai-min-plies").getOrElse(10)
          )

  case class Who(id: UserId, bot: Boolean, lame: Boolean)

  enum Side:
    case Member(id: UserId)
    case Ai(key: String, counts: Boolean) // counts = false: the AI's own rating stays as it is (relief game)

  private enum Loaded:
    case Member(id: UserId, perf: lila.core.perf.Perf)
    case Ai(key: String, counts: Boolean, seed: Int, glickoPlayer: GlickoPlayer)
    def player: GlickoPlayer = this match
      case Member(_, perf) => perf.toGlickoPlayer
      case Ai(_, _, _, p) => p

  // chessmen: M-191, the reason logged for "won on the board, lost on time" (not counted)
  val TimeWin = "time-win"

  val countedStatuses: Set[Status] = Set(
    Status.Mate,
    Status.Resign,
    Status.Stalemate,
    Status.Timeout,
    Status.Draw,
    Status.Outoftime,
    Status.InsufficientMaterialClaim
  )

  // CM-P006: the ladder levels share one rating across speeds for now ("all"); other profiles have one per speed
  val sharedSpeed = "all"
  // chessmen: M-140, the rating steps too (one rating across speeds, measured for the step choice)
  def isLadder(key: String) = cai.Ladder.levelOf(key).isDefined || cai.steps.has(key)
  def aiSpeed(key: String, pk: PerfKey) = if isLadder(key) then sharedSpeed else pk.value
  def aiId(key: String, pk: PerfKey) = s"$key:${aiSpeed(key, pk)}"

  def seedPlayer(seed: Int, deviation: Double = 350) =
    GlickoPlayer(Glicko(seed.toDouble, deviation, lila.rating.Glicko.defaultVolatility), 0, None)

  /* which sides a finished casual game rates, or why it is not counted */
  def decide(
      game: Game,
      users: ByColor[Option[Who]],
      persona: Option[cai.Persona],
      technical: Boolean,
      minPlies: Int,
      aiMinPlies: Int = 0,
      masterExcluded: Set[String] = cai.master.aiRatingExcluded, // CM-P023
      aiEval: Option[Int] = None, // chessmen: M-191, the AI's last evaluation (centipawns, from the AI's side)
      timeWinCp: Int = cai.style.timeWinCp // chessmen: M-191, 0 = off
  ): Either[String, ByColor[Side]] =
    val aiCounts = game.playedPlies.value >= aiMinPlies // shorter: the member counts, the AI does not
    if game.rated.yes then Left("rated")
    else if game.aborted || !game.finished then Left("not-finished")
    else if !countedStatuses(game.status) then Left(s"status-${game.status.toString.toLowerCase}")
    else if game.playedPlies.value < minPlies then Left("short")
    else if !game.variant.standard then Left(if game.variant.fromPosition then "from-position" else "variant")
    else if technical then Left("technical")
    else
      def side(c: Color): Either[String, Side] =
        val p = game.player(c)
        p.aiLevel match
          case Some(level) =>
            if !cai.is(level) then Left("not-ci")
            else
              persona match
                // chessmen: CM-P049 correction, an unrated game (e.g. a thematic game from Practice)
                case Some(pe) if !pe.counted => Left("unrated")
                case Some(pe) if pe.strategy != cai.Persona.baselineStrategy => Left("strategy")
                case Some(pe) if pe.startFen.isDefined => Left("from-position")
                case pe =>
                  val key = pe.fold(cai.profileOf(level))(_.difficulty)
                  // chessmen: CM-P039, nor in a game with a planted chance (it still counts for the member)
                  // chessmen: M-220, relief and easier games count for the AI too
                  Right(Side.Ai(key, counts = aiCounts && !pe.exists(_.chances > 0)))
          case None =>
            users(c) match
              case None => Left("guest")
              case Some(w) if w.bot => Left("bot")
              case Some(w) if w.lame => Left("marked")
              case Some(w) => Right(Side.Member(w.id))
      for
        white <- side(Color.White)
        black <- side(Color.Black)
        _ <- (white, black) match
          case (Side.Ai(_, _), Side.Ai(_, _)) => Left("ai-vs-ai")
          case _ => Right(())
        // chessmen: M-191, a member who lost on time to the AI while clearly ahead at the AI's last evaluation: the
        // shown result stays, the hidden ratings (member and AI level) do not change
        _ <- game.winnerColor match
          case Some(w)
              if timeWinCp > 0 && game.status == Status.Outoftime && aiEval.exists(_ <= -timeWinCp) &&
                (ByColor(white, black)(w) match { case Side.Ai(_, _) => true; case _ => false }) &&
                (ByColor(white, black)(!w) match { case Side.Member(_) => true; case _ => false }) =>
            Left(TimeWin)
          case _ => Right(())
      yield
        // CM-P023: the master level's own rating ignores the games of the excluded accounts (the member still counts)
        val member = List(white, black).collectFirst { case Side.Member(id) => id.value }
        def keep(s: Side): Side = s match
          case Side.Ai(key, true) if key == cai.Master.key && member.exists(masterExcluded) => Side.Ai(key, false)
          case other => other
        ByColor(keep(white), keep(black))

  /* lila's own Glicko-2 computation for one game, with its regulator (both sides are people for the regulator) */
  def compute(
      pk: PerfKey,
      before: ByColor[GlickoPlayer],
      outcome: Outcome,
      variant: chess.variant.Variant
  ): scala.util.Try[ByColor[Glicko]] =
    PerfsUpdater
      .withCalculator(variant)
      .computeGame(chess.rating.glicko.Game(before, outcome), skipDeviationIncrease = true)
      .map: computed =>
        RatingRegulator(pk, before.map(_.glicko), computed.map(_.glicko), ByColor(false, false))

  // the AI's next rating: lila's per-game limit and caps, never below 400 nor above 4000
  def aiNext(before: Glicko, computed: Glicko): Glicko =
    val delta = lila.rating.Glicko.maxRatingDelta.toDouble
    computed
      .copy(
        rating = computed.rating
          .atMost(before.rating + delta)
          .atLeast(before.rating - delta)
          .atMost(lila.rating.Glicko.maxRating.value.toDouble)
      )
      .cap
