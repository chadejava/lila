package lila.pool

import chess.ByColor

import lila.common.Bus
import lila.core.game.{ GameRepo, IdGenerator, NewPlayer, Source }
import lila.core.pool.{ Pairing, Pairings }

final private class GameStarter(
    userApi: lila.core.user.UserApi,
    gameRepo: GameRepo,
    newPlayer: NewPlayer,
    idGenerator: IdGenerator,
    onStart: GameId => Unit
)(using Executor, Scheduler):

  private val workQueue = scalalib.actor.AsyncActorSequencer(
    maxSize = Max(64),
    timeout = 10.seconds,
    name = "gameStarter",
    lila.mon.asyncActorMonitor.full
  )

  def apply(pool: PoolConfig, couples: Vector[MatchMaking.Couple]): Funit =
    couples.nonEmpty.so:
      val userIds = couples.flatMap(_.userIds)
      workQueue:
        for
          (perfs, ids) <- userApi.perfOf(userIds, pool.perfKey).zip(idGenerator.games(couples.size))
          pairingOpts <- couples.zip(ids).parallel(one(pool, perfs).tupled)
        yield
          val pairings = pairingOpts.flatten.toList
          for
            pairing <- pairings
            (sri, _) <- pairing.players.toList
          do Bus.publishDyn(pairing, s"hookRemove:$sri")
          Bus.pub(Pairings(pairings))

  /* chessmen: a Quick Pairing game with a Chess Intelligence opponent (TASK #011 phase 2): casual, same clock,
   * profile from the member's hidden rating for this time control, a timing personality drawn once. */
  def ai(pool: PoolConfig, member: lila.core.pool.PoolMember): Funit =
    workQueue:
      import lila.core.chessmenAi as cai
      for
        perfs <- userApi.perfOf(List(member.userId), pool.perfKey)
        id <- idGenerator.game
        perf <- perfs.get(member.userId).fold(fufail(s"No perf for ${member.userId}"))(fuccess)
        settings = cai.settings
        // chessmen: CM-P011 relief, M-191 the chess.men site's level plan (a plan's easier game: no roaming either)
        knownRating = perf.intRating.value.some.filter(_ => cai.knownRating(perf.nb, perf.glicko.rating, perf.glicko.deviation))
        levelPlan <- cai.levelFor(gameRepo, member.userId, cai.speedOf(pool.clock), knownRating)
        (reliefLosses, plan) = levelPlan
        noRoam = if plan.exists(_.why == "plan") then reliefLosses.orElse(0.some) else reliefLosses
        // chessmen: CM-P047, a roaming character (never in relief); its own rating picks the aiLevel band
        roam <- cai.roamFor(
          gameRepo,
          member.userId,
          cai.speedOf(pool.clock),
          knownRating,
          noRoam
        )
        // chessmen: CM-P021, the master level (strength expert in aiLevel, tbase profile member-master)
        // chessmen: M-219, the site's win target decides master too
        master = roam.isEmpty && plan
          .flatMap(_.pick)
          .fold(cai.master.applies(member.userId.value, perf.intRating.value))(_ == cai.Master.key)
        level = cai.level(
          if master then cai.profiles.size
          else settings.profileForRating(roam.fold(perf.intRating.value)(_._2)),
          settings.drawPersonality
        )
        humanColor = Color.fromWhite(java.util.concurrent.ThreadLocalRandom.current().nextBoolean())
        game = Game(
          id = id,
          chess = chess.Game(
            position = chess.variant.Standard.initialPosition,
            clock = pool.clock.toClock.some
          ),
          players = ByColor: c =>
            if c == humanColor then newPlayer(c, member.userId -> perf) else newPlayer.anon(c, level.some),
          rated = chess.Rated.No,
          status = chess.Status.Created,
          daysPerTurn = none,
          metadata = lila.core.game.newMetadata(Source.Pool)
        ).start
        _ <- gameRepo.insertDenormalized(game)
        // TASK #024 phase 2: the AI's persona, before its first move (opponent band: from the hidden rating, 1-5)
        _ <- cai.newPersona(
          game.id.value,
          level,
          aiWhite = !humanColor.white,
          "new-game",
          none,
          0,
          cai.strengthBand(perf.intRating.value).some,
          game.clock.map(_.config),
          opponentRating = perf.intRating.value.some, // CM-P003: kept only with persona.log-rating
          reliefLosses = reliefLosses,
          member = member.userId.value.some, // chessmen: CM-P051
          master = master,
          character = roam.map(_._1), // CM-P047
          roam = roam.isDefined,
          plan = plan // chessmen: M-191
        )
      yield
        onStart(game.id)
        lila.log("chessmenAi").info:
          s"cmai t=${java.time.Instant.now} ev=start game=${game.id} who=member tc=${pool.id.value} " +
            s"profile=${cai.profileOf(level)} personality=${cai.personalityOf(level)}" +
            roam.fold("")((id, r) => s" character=$id roam=1 characterRating=$r") // CM-P047, server log only
        Bus.pub:
          Pairings(
            List(
              Pairing(
                ByColor: c =>
                  if c == humanColor then member.sri -> game.fullIdOf(c)
                  else lila.core.socket.Sri("ai") -> game.fullIdOf(c)
              )
            )
          )

  private def one(pool: PoolConfig, perfs: Map[UserId, Perf])(
      couple: MatchMaking.Couple,
      id: GameId
  ): Fu[Option[Pairing]] =
    import couple.*
    (perfs.get(p1.userId), perfs.get(p2.userId)).tupled.traverse: (perf1, perf2) =>
      for
        p1White <- userApi.firstGetsWhite(p1.userId, p2.userId)
        (whitePerf, blackPerf) = if p1White then perf1 -> perf2 else perf2 -> perf1
        (whiteMember, blackMember) = if p1White then p1 -> p2 else p2 -> p1
        game = makeGame(
          id,
          pool,
          whiteMember.userId -> whitePerf,
          blackMember.userId -> blackPerf
        ).start
        _ <- gameRepo.insertDenormalized(game)
      yield
        onStart(game.id)
        // chessmen: who chose mixed matchmaking, for an AI continuation if the opponent leaves (TASK #020)
        lila.core.chessmenAi.setMixed(game.id.value, whiteMember.aiFallback, blackMember.aiFallback)
        Pairing(ByColor(whiteMember.sri -> game.fullIds.white, blackMember.sri -> game.fullIds.black))

  private def makeGame(
      id: GameId,
      pool: PoolConfig,
      whiteUser: (UserId, Perf),
      blackUser: (UserId, Perf)
  ) =
    Game(
      id = id,
      chess = chess.Game(
        position = chess.variant.Standard.initialPosition,
        clock = pool.clock.toClock.some
      ),
      players = ByColor(whiteUser, blackUser).mapWithColor((u, p) => newPlayer(u, p)),
      rated = chess.Rated.Yes,
      status = chess.Status.Created,
      daysPerTurn = none,
      metadata = lila.core.game.newMetadata(Source.Pool)
    )
