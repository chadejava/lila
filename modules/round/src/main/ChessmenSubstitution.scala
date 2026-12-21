package lila.round

import chess.{ ByColor, Color, Rated }

import lila.core.chessmenAi as cai
import lila.core.game.{ GameRepo, IdGenerator }
import lila.game.{ AnonCookie, Event }

/* chessmen: AI Player substitution (TASK #020 phase 1, lila-fork/docs/reports/TASK_020_AI_SUBSTITUTION_INVESTIGATION.md).
 *
 * When a player of a Quick Pairing game stays offline longer than the grace period of the speed, the round
 * actor ends the game exactly as "Claim victory" does (Finisher.rageQuit: Timeout, the remaining player wins,
 * playban RageQuit, ratings as usual), then the remaining player is sent to a linked casual continuation:
 * the same game state (all moves, so castling, en passant, repetition and the fifty-move count are exact; the
 * clocks as they are, nothing reset), the same player ids (so the same anonymous names), and the departed side
 * played by an AI Player whose profile comes from the departed player's hidden rating. The departed player finds
 * the original game finished and has no access to the continuation. AI moves never touch the original game. */
final private class ChessmenSubstitution(gameRepo: GameRepo, onStart: lila.core.game.OnStart)(using Executor)(
    using idGenerator: IdGenerator
):

  /* can the remaining player (opposite of gone) be given an AI continuation? */
  def eligible(game: Game, gone: Color): Boolean = rejection(game, gone).isEmpty

  /* why not: the first rule that fails, for the diagnostic log (TASK #020 QA 2026-12-16) */
  def rejection(game: Game, gone: Color): Option[String] =
    val s = cai.substitution
    if !s.enabled then "disabled".some
    else if !game.playable then "not-playable".some
    else if !game.hasClock || game.isCorrespondence then "no-clock".some
    else if !game.variant.standard || game.fromPosition then "variant-or-position".some
    else if !game.nonAi then "ai-game".some
    else if !(game.sourceIs(_.Pool) || game.sourceIs(_.Lobby)) then
      s"source-${game.source.fold("none")(_.name)}".some
    else if game.playedPlies.value < s.minPlies then s"plies-${game.playedPlies.value}-below-${s.minPlies}".some
    else if !game.clock.exists(_.remainingTime(gone).centis > 0) then "no-time-left".some
    else if !cai.allowsAi(game.id.value, (!gone).white) then
      (if cai.isMixedKnown(game.id.value) then "remaining-player-people-only" else "not-in-mixed-registry").some
    else if !cai.canStartGame then "no-ai-capacity".some
    else none

  def logRejection(game: Game, gone: Color, reason: String): Unit =
    lila.log("chessmenAi").info:
      s"cmai t=${java.time.Instant.now} ev=substitute-refused game=${game.id} " +
        s"tc=${game.clock.so(_.config.show)} plies=${game.playedPlies} gone=${gone.name} reason=$reason"

  def logPending(game: Game, gone: Color): Unit =
    lila.log("chessmenAi").info:
      s"cmai t=${java.time.Instant.now} ev=substitute-pending game=${game.id} " +
        s"tc=${game.clock.so(_.config.show)} plies=${game.playedPlies} gone=${gone.name} grace=${graceMillis(game) / 1000}s"

  def graceMillis(game: Game): Long =
    game.clock.fold(Long.MaxValue)(c => cai.substitution.graceMillis(cai.speedOf(c.config)))

  def continuation(game: Game, gone: Color): Fu[Game] =
    val departed = game.player(gone)
    val settings = cai.settings
    val remaining = game.player(!gone)
    // the clocks as they are now: the running side's thinking time so far is taken off (Clock.stop: no
    // increment), then the clock runs again from now. The old timer must not be copied: it is stored relative
    // to createdAt, and createdAt is new (QA 2026-12-16: game 1VTNgals gave White 5:01 instead of 4:15).
    // createdAt is one second earlier so the stored timer is never 0 (0 reads as "clock not started").
    val created = nowInstant.minusSeconds(1)
    val clock = game.clock.map(_.stop.start)
    for
      // CM-P011: relief for the remaining member after a losing streak
      reliefLosses <- remaining.userId.fold(fuccess(none[Int]))(cai.reliefFor(gameRepo, _))
      // chessmen: CM-P047, a roaming character for the remaining member (never in relief); its rating picks the band
      roam <- (remaining.userId, remaining.rating, clock) match
        // a known rating: not lila's provisional default 1500 (the game keeps no game count)
        case (Some(u), Some(r), Some(c)) =>
          val known = r.value != 1500 || remaining.provisional.no
          cai.roamFor(gameRepo, u, cai.speedOf(c.config), r.value.some.filter(_ => known), reliefLosses)
        case _ => fuccess(none)
      profile = roam.fold(departed.rating.fold(settings.guestProfile)(r => settings.profileForRating(r.value)))(r =>
        settings.profileForRating(r._2)
      )
      level = cai.level(profile, settings.drawPersonality)
      id <- idGenerator.game
      next = game.copy(
        id = id,
        players = ByColor: c =>
          val p = game.player(c)
          if c == gone then
            p.copy(
              aiLevel = level.some,
              userId = none,
              rating = none,
              ratingDiff = none,
              provisional = chess.rating.RatingProvisional.No,
              isWinner = none,
              isOfferingDraw = false,
              berserk = false,
              name = none
            )
          else p.copy(isWinner = none, isOfferingDraw = false, ratingDiff = none),
        chess = game.chess.copy(clock = clock),
        rated = Rated.No,
        metadata = lila.core.game.newMetadata(lila.core.game.Source.Pool),
        createdAt = created
      )
      _ <- gameRepo.insertDenormalized(next)
      // TASK #024 phase 2: a new persona (new playing personality, standard strategy), stored with the original game
      // and the first AI ply, so the link survives a restart; opponent band from the remaining player's hidden rating
      _ <- cai.newPersona(
        next.id.value,
        level,
        aiWhite = gone.white,
        "substitution",
        game.id.value.some,
        game.ply.value,
        game.player(!gone).rating.map(r => cai.strengthBand(r.value)),
        clock.map(_.config),
        opponentRating = game.player(!gone).rating.map(_.value), // CM-P003: kept only with persona.log-rating
        reliefLosses = reliefLosses,
        member = game.player(!gone).userId.map(_.value), // chessmen: CM-P051, chance testers
        // chessmen: CM-P021, the master level for the remaining member
        master = roam.isEmpty &&
          game.player(!gone).userId.exists(u => cai.master.applies(u.value, game.player(!gone).rating.so(_.value))),
        character = roam.map(_._1), // CM-P047
        roam = roam.isDefined
      )
    yield
      // TASK #022 phase 0: the decision log names the original game and the first AI ply
      cai.markContinuation(next.id.value, game.id.value, game.ply.value)
      onStart.exec(next.id)
      lila.log("chessmenAi").info:
        s"cmai t=${java.time.Instant.now} ev=substitute game=${game.id} cont=${next.id} " +
          s"tc=${game.clock.so(_.config.show)} plies=${game.playedPlies} gone=${gone.name} " +
          s"profile=${cai.profileOf(level)} personality=${cai.personalityOf(level)} " +
          roam.fold("")((id, r) => s"character=$id roam=1 characterRating=$r ") + // CM-P047, server log only
          s"clocks=${clock.so(c => s"${c.remainingTime(Color.White).roundSeconds}/${c.remainingTime(Color.Black).roundSeconds}")}"
      next

  /* only the remaining player is sent to the continuation */
  def redirect(next: Game, remaining: Color): Events =
    List(Event.RedirectOwner(remaining, next.fullIdOf(remaining), AnonCookie.json(next.pov(remaining))))
