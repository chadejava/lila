package lila.fishnet

import java.util.concurrent.ConcurrentHashMap
import reactivemongo.api.bson.*

import lila.core.chessmenAi as cai
import lila.core.chessmenAi.Persona
import lila.db.dsl.{ *, given }

/* chessmen: the per-game AI persona (TASK #024 phase 2, lila-fork/docs/CHESS_INTELLIGENCE.md "Persona").
 *
 * One document per AI game in chessmen_ci_persona (_id = game id), written once when the game is created and never
 * changed: strength and thinking personality (aiLevel), playing personality, strategy, algorithm, tbase's settings
 * version, origin (new game, rematch, substitution) with the game it came from, the first AI ply, the opponent's
 * strength band (1-5 or unknown: no identity, no rating number). No retention cleanup: about 300 bytes per game.
 *
 * create is idempotent: the first record of a game is kept ($setOnInsert, a duplicate key counts as success), and the
 * cache answers with the kept one. get reads the database once per game after a restart, then the cache. */
final class ChessmenCiPersona(coll: Coll)(using Executor) extends lila.core.chessmenAi.PersonaStore:

  private val log = lila.log("chessmenAi")
  private val cache = ConcurrentHashMap[String, (Persona, Long)]()

  private def nowMillis = System.currentTimeMillis

  private def remember(p: Persona): Persona =
    if cache.size > 5000 then cache.entrySet.removeIf(_.getValue._2 < nowMillis - 12 * 3600 * 1000L)
    Option(cache.putIfAbsent(p.gameId, p -> nowMillis)).fold(p)(_._1)

  def create(p: Persona): Fu[Persona] =
    val kept = remember(p)
    coll.update
      .one(bid(p.gameId), bdoc("$setOnInsert" -> ChessmenCiPersona.write(kept)), upsert = true)
      .map(_ => kept)
      .recoverWith:
        // two creations at once (a repeated rematch accept): the other one won; read what is stored
        case e: Exception if Option(e.getMessage).exists(_.contains("E11000")) => get(p.gameId).map(_ | kept)
      .map: stored =>
        log.info:
          s"cmai t=${java.time.Instant.now} ev=persona game=${stored.gameId} origin=${stored.origin} " +
            s"from=${stored.from | "-"} playing=${stored.playing} strategy=${stored.strategy} " +
            s"algorithm=${stored.algorithm} config=${stored.configVersion | "-"} firstAiPly=${stored.firstAiPly}" +
            stored.relief.so(r => s" relief=${r.losses} normal=${r.normal} played=${r.played}") +
            (if stored != p then " existing=true" else "")
        stored
      .recover { case e: Exception =>
        log.warn(s"cmai ev=persona-unsaved game=${p.gameId} error=${e.getClass.getSimpleName}")
        kept
      }

  def get(gameId: String): Fu[Option[Persona]] =
    Option(cache.get(gameId)) match
      case Some((p, _)) => fuccess(p.some)
      case None =>
        coll
          .one[Bdoc](bid(gameId))
          .map(_.flatMap(ChessmenCiPersona.read).map(remember))

  def forget(gameId: String): Unit = cache.remove(gameId)

  /* chessmen: CM-P039, one more planted chance: the only field changed after creation ($inc), the cache follows */
  def addChance(gameId: String): Funit =
    cache.computeIfPresent(gameId, (_, v) => (v._1.copy(chances = v._1.chances + 1), v._2))
    coll.update
      .one(bid(gameId), bdoc("$inc" -> bdoc("chances" -> 1)))
      .void
      .recover { case e: Exception =>
        log.warn(s"cmai ev=chance-count-unsaved game=$gameId error=${e.getClass.getSimpleName}")
      }

  /* chessmen: M-191, lost on time while winning: set once when the game ends, the cache follows */
  def markTimeWin(gameId: String): Funit =
    cache.computeIfPresent(gameId, (_, v) => (v._1.copy(timeWin = true), v._2))
    coll.update
      .one(bid(gameId), bdoc("$set" -> bdoc("timeWin" -> true)))
      .void
      .recover { case e: Exception =>
        log.warn(s"cmai ev=time-win-unsaved game=$gameId error=${e.getClass.getSimpleName}")
      }

object ChessmenCiPersona:

  def write(p: Persona): Bdoc =
    bdoc(
      "v" -> Persona.schema,
      "at" -> BSONDateTime(System.currentTimeMillis),
      "level" -> p.level,
      "strength" -> p.profile,
      "thinking" -> p.thinking,
      "aiColor" -> p.aiColor,
      "playing" -> p.playing,
      "strategy" -> p.strategy,
      "algorithm" -> p.algorithm,
      "configVersion" -> p.configVersion,
      "artifacts" -> bdoc(), // none before phase 4
      "origin" -> p.origin,
      "from" -> p.from,
      "firstAiPly" -> p.firstAiPly,
      "opponentBand" -> p.opponentBand,
      "start" -> bdoc("fen" -> p.startFen, "handicap" -> BSONNull),
      "timeControl" -> p.timeControl,
      "speed" -> p.speed,
      "rematchDepth" -> p.rematchDepth,
      "event" -> p.event, // TASK #035
      "opponentRating" -> p.opponentRating, // CM-P003, internal only
      // CM-P006: the ladder level and how it was chosen (internal only), and the resolved tbase profile key
      "ladder" -> p.ladder,
      "ladderBasis" -> p.ladderBasis.map(b =>
        bdoc("rating" -> b.rating, "goal" -> b.goal, "levelRating" -> b.levelRating, "source" -> b.source)
      ),
      "step" -> p.step, // chessmen: M-140, the rating step (tbase profile key), internal only
      "playLink" -> p.playLink, // chessmen: M-165, the chess.men play link's short name
      "welcome" -> p.welcome, // chessmen: M-184, a guest's welcome game number
      "welcomeGuest" -> p.welcomeGuest, // chessmen: M-184, the anonymous guest key (a hash)
      // chessmen: M-191, the site's level plan: style, why (normal, plan, losses), group, slot, lower level played
      "plan" -> p.plan.map(pl =>
        bdoc("style" -> pl.style, "why" -> pl.why, "g" -> pl.group, "s" -> pl.slot, "lower" -> pl.lower)
      ),
      "timeWin" -> Option.when(p.timeWin)(true),
      "difficulty" -> p.difficulty,
      // CM-P011: a relief game: the member's losses since the last win, the normal and the played difficulty
      "relief" -> p.relief.map(r =>
        bdoc("losses" -> r.losses, "normal" -> r.normal, "played" -> r.played) ++
          (if r.chance then bdoc("chance" -> true) else bdoc()) // CM-P039: a strong player's relief with chances
      ),
      "master" -> Option.when(p.master)(true), // CM-P021: only on master games
      "book" -> p.book, // chessmen: CM-P022, the opening-book persona A-F
      "character" -> p.character, // chessmen: CM-P028
      "roam" -> Option.when(p.roam)(true), // chessmen: CM-P047, a roaming character (not a tester's /ai link)
      "theme" -> p.theme, // chessmen: CM-P049 T1, a thematic game from Practice
      "easier" -> Option.when(p.easier > 0)(p.easier),
      "unrated" -> Option.when(!p.counted)(true), // chessmen: CM-P049 correction
      "assignment" -> p.assignment, // chessmen: CM-P037
      "steer" -> Option.when(p.steer.nonEmpty)(p.steer) // chessmen: CM-P037 A4
    )

  def read(d: Bdoc): Option[Persona] =
    for
      id <- d.string("_id")
      level <- d.int("level")
      color <- d.string("aiColor")
      playing <- d.string("playing")
      strategy <- d.string("strategy")
      algorithm <- d.string("algorithm")
      origin <- d.string("origin")
    yield Persona(
      gameId = id,
      level = level,
      aiColor = color,
      playing = playing,
      strategy = strategy,
      algorithm = algorithm,
      configVersion = d.string("configVersion"),
      origin = origin,
      from = d.string("from"),
      firstAiPly = d.int("firstAiPly") | 0,
      opponentBand = d.int("opponentBand"),
      startFen = d.child("start").flatMap(_.string("fen")),
      timeControl = d.string("timeControl"),
      speed = d.string("speed") | "rapid",
      rematchDepth = d.int("rematchDepth") | 0,
      event = d.string("event"),
      opponentRating = d.int("opponentRating"),
      ladder = d.int("ladder"),
      step = d.string("step"), // chessmen: M-140
      playLink = d.string("playLink"), // chessmen: M-165
      welcome = d.int("welcome"), // chessmen: M-184
      welcomeGuest = d.string("welcomeGuest"),
      plan = d
        .child("plan")
        .flatMap: pl =>
          for
            st <- pl.string("style")
            why <- pl.string("why")
          yield cai.Plan(st, why, pl.int("g") | 0, pl.int("s") | 0, pl.getAsOpt[Boolean]("lower") | false),
      timeWin = d.getAsOpt[Boolean]("timeWin") | false,
      ladderBasis = d
        .child("ladderBasis")
        .flatMap: b =>
          for
            r <- b.int("rating")
            g <- b.int("goal")
            lr <- b.int("levelRating")
            s <- b.string("source")
          yield cai.LadderBasis(r, g, lr, s),
      relief = d
        .child("relief")
        .flatMap: r =>
          for
            n <- r.int("losses")
            normal <- r.string("normal")
            played <- r.string("played")
          yield cai.ReliefInfo(n, normal, played, r.getAsOpt[Boolean]("chance") | false),
      master = d.getAsOpt[Boolean]("master") | false, // CM-P021
      book = d.getAsOpt[String]("book"), // chessmen: CM-P022
      character = d.getAsOpt[String]("character").filter(cai.Character.ids.contains), // chessmen: CM-P028
      roam = d.getAsOpt[Boolean]("roam") | false, // chessmen: CM-P047
      theme = d.getAsOpt[String]("theme"), // chessmen: CM-P049 T1
      easier = d.int("easier") | 0,
      counted = !(d.getAsOpt[Boolean]("unrated") | false), // chessmen: CM-P049 correction
      assignment = d.getAsOpt[String]("assignment"), // chessmen: CM-P037
      steer = d.getAsOpt[List[String]]("steer") | Nil, // chessmen: CM-P037 A4
      chances = d.int("chances") | 0 // chessmen: CM-P039, written by addChance
    )
