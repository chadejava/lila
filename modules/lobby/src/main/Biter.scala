package lila.lobby

import chess.{ ByColor, Game as ChessGame }

import lila.core.socket.Sri
import lila.core.user.{ GameUsers, WithPerf }

final private class Biter(
    userApi: lila.core.user.UserApi,
    gameRepo: lila.core.game.GameRepo,
    newPlayer: lila.core.game.NewPlayer
)(using Executor)(using idGenerator: lila.core.game.IdGenerator):

  def apply(hook: Hook, sri: Sri, user: Option[LobbyUser]): Fu[JoinHook] =
    if canJoin(hook, user)
    then join(hook, sri, user)
    else fufail(s"$user cannot bite hook $hook")

  def apply(seek: Seek, user: LobbyUser): Fu[JoinSeek] =
    if canJoin(seek, user)
    then join(seek, user)
    else fufail(s"$user cannot join seek $seek")

  private def join(hook: Hook, sri: Sri, lobbyUserOption: Option[LobbyUser]): Fu[JoinHook] =
    for
      users <- userApi.gamePlayersAny(ByColor(lobbyUserOption.map(_.id), hook.userId), hook.perfType)
      (joiner, owner) = users.toPair
      ownerColor <- assignCreatorColor(owner, joiner, hook.color)
      game <- idGenerator.withUniqueId:
        makeGame(
          hook,
          ownerColor.fold(ByColor(owner, joiner), ByColor(joiner, owner))
        )
      _ <- gameRepo.insertDenormalized(game)
    yield
      lila.mon.lobby.hook.join.increment()
      JoinHook(sri, hook, game, ownerColor)

  private def join(seek: Seek, lobbyUser: LobbyUser): Fu[JoinSeek] =
    for
      users <- userApi
        .gamePlayersLoggedIn(ByColor(lobbyUser.id, seek.user.id), seek.perfType)
        .orFail(s"No such seek users: $seek")
      (joiner, owner) = users.toPair
      ownerColor <- assignCreatorColor(owner.some, joiner.some, TriColor.Random)
      game <- idGenerator.withUniqueId:
        makeGame(
          seek,
          ownerColor.fold(ByColor(owner, joiner), ByColor(joiner, owner)).map(some)
        )
      _ <- gameRepo.insertDenormalized(game)
    yield JoinSeek(joiner.id, seek, game, ownerColor)

  /* chessmen: a guest's Quick Pairing game with a Chess Intelligence opponent (TASK #011 phase 2): casual, the
   * search's clock, the guest profile, a timing personality drawn once, random colours. */
  def ai(hook: Hook): Fu[AiJoined] =
    import lila.core.chessmenAi as cai
    val settings = cai.settings
    val level = cai.level(settings.guestProfile, settings.drawPersonality)
    val humanColor = Color.fromWhite(java.util.concurrent.ThreadLocalRandom.current().nextBoolean())
    // chessmen: M-398, the guest win target's level (the chess.men site's answer; none = the guest profile as before)
    val guestKey = cai.guestOfSri(hook.sri.value)
    for
      pick <- guestKey.fold(fuccess(none[String]))(cai.guestLevel(_, cai.speedOf(hook.clock)))
      game <- idGenerator.withUniqueId:
        lila.core.game
          .newGame(
            chess = ChessGame(position = hook.realVariant.initialPosition, clock = hook.clock.toClock.some),
            players = ByColor: c =>
              if c == humanColor then newPlayer.anon(c) else newPlayer.anon(c, level.some),
            rated = chess.Rated.No,
            source = lila.core.game.Source.Lobby,
            pgnImport = None
          )
          .start
      _ <- gameRepo.insertDenormalized(game)
      // TASK #024 phase 2: the AI's persona, before its first move (a guest: opponent band unknown)
      _ <- cai.newPersona(
        game.id.value,
        level,
        aiWhite = !humanColor.white,
        "new-game",
        none,
        0,
        none,
        game.clock.map(_.config),
        plan = pick.map(k => cai.Plan("balanced", "target", 0, 0, pick = k.some)),
        guest = pick.isDefined
      )
      _ <- guestKey.fold(funit)(cai.guestStarted(_, game.id.value))
    yield
      lila.log("chessmenAi").info:
        s"cmai t=${java.time.Instant.now} ev=start game=${game.id} who=guest tc=${hook.clock.show} " +
          s"profile=${cai.profileOf(level)} personality=${cai.personalityOf(level)}"
      AiJoined(hook.sri, hook, game, humanColor)

  private def assignCreatorColor(
      creator: Option[WithPerf],
      joiner: Option[WithPerf],
      color: TriColor
  ): Fu[Color] =
    color match
      case TriColor.Random => userApi.firstGetsWhite(creator.map(_.id), joiner.map(_.id)).map(Color.fromWhite)
      case fixed =>
        creator.map(_.id).foreach(userApi.incColor(_, fixed.resolve()))
        fuccess(fixed.resolve())

  private def makeGame(hook: Hook, users: GameUsers) = lila.core.game
    .newGame(
      chess = ChessGame(
        position = hook.realVariant.initialPosition,
        clock = hook.clock.toClock.some
      ),
      players = users.mapWithColor(newPlayer.apply),
      rated = hook.rated,
      source = lila.core.game.Source.Lobby,
      pgnImport = None
    )
    .start

  private def makeGame(seek: Seek, users: GameUsers) = lila.core.game
    .newGame(
      chess = ChessGame(
        position = seek.realVariant.initialPosition,
        clock = none
      ),
      players = users.mapWithColor(newPlayer.apply),
      rated = seek.rated,
      source = lila.core.game.Source.Lobby,
      daysPerTurn = seek.daysPerTurn,
      pgnImport = None
    )
    .start

  def canJoin(hook: Hook, user: Option[LobbyUser]): Boolean =
    hook.isAuth == user.isDefined && user.forall: u =>
      u.marks.lame == hook.lame &&
        !hook.userId.contains(u.id) &&
        !hook.userId.so(u.blocking.value.contains) &&
        !hook.user.so(_.blocking).value.contains(u.id) &&
        hook.ratingRangeOrDefault.contains(u.ratingAt(hook.perfType))

  def canJoin(seek: Seek, user: LobbyUser): Boolean =
    seek.user.id != user.id &&
      (user.marks.lame == seek.user.marks.lame) &&
      !(user.blocking.value contains seek.user.id) &&
      !(seek.user.blocking.value contains user.id) &&
      seek.realRatingRange.forall:
        _.contains(user.ratingAt(seek.perfType))

  def showHookTo(hook: Hook, member: LobbySocket.Member): Boolean =
    hook.sri == member.sri || canJoin(hook, member.user)
