package lila.challenge
import play.api.libs.json.*

import lila.common.Json.given
import lila.core.i18n.Translate
import lila.core.id.GameFullId
import lila.core.socket.{ SocketVersion, userLag }
import lila.game.JsonView.given
import lila.ui.Icon

final class JsonView(
    baseUrl: lila.core.config.BaseUrl,
    getLightUser: lila.core.LightUser.GetterSyncFallback,
    getLagRating: userLag.GetLagRating,
    isOnline: lila.core.socket.IsOnline
):

  import Challenge.*

  private given OWrites[Challenger.Registered] = OWrites: r =>
    Json.toJsObject(getLightUser(r.id)) ++
      Json
        .obj("rating" -> r.rating.int)
        .add("provisional" -> r.rating.provisional)
        .add("online" -> isOnline.exec(r.id))
        .add("lag" -> getLagRating(r.id))

  def apply(a: AllChallenges)(using Translate): JsObject =
    Json.obj(
      "in" -> a.in.map(apply(Direction.In.some)),
      "out" -> a.out.map(apply(Direction.Out.some)),
      "reasons" -> JsObject(Challenge.DeclineReason.allExceptBot.map: r =>
        r.key -> JsString(r.trans.txt()))
    )

  def websiteAndLichobile(
      challenge: Challenge,
      socketVersion: SocketVersion,
      direction: Option[Direction]
  )(using Translate) =
    Json.obj(
      "challenge" -> apply(direction)(challenge),
      "socketVersion" -> socketVersion
    )

  def apiAndMobile(
      challenge: Challenge,
      socketVersion: Option[SocketVersion],
      direction: Option[Direction],
      fullId: Option[GameFullId] = none
  )(using Translate) =
    apply(direction)(challenge)
      .add("socketVersion" -> socketVersion)
      .add("fullId" -> fullId)

  private given OWrites[Challenge.Open] = Json.writes

  def apply(direction: Option[Direction])(c: Challenge)(using Translate): JsObject =
    Json
      .obj(
        "id" -> c.id,
        "url" -> s"$baseUrl/game/${c.id}",
        "status" -> c.status.name,
        // chessmen: no accounts or ratings in challenges when players are anonymous
        "challenger" -> c.challengerUser.ifTrue(!lila.core.chessmen.anonymous),
        "destUser" -> c.destUser.ifTrue(!lila.core.chessmen.anonymous),
        "variant" -> c.variant,
        "rated" -> c.rated,
        "speed" -> c.speed.key,
        "timeControl" -> c.timeControl.match
          case TimeControl.Clock(clock) =>
            Json.obj(
              "type" -> "clock",
              "limit" -> clock.limitSeconds,
              "increment" -> clock.incrementSeconds,
              "show" -> clock.show
            )
          case TimeControl.Correspondence(d) =>
            Json.obj(
              "type" -> "correspondence",
              "daysPerTurn" -> d
            )
          case TimeControl.Unlimited => Json.obj("type" -> "unlimited")
        ,
        "color" -> c.colorChoice.toString.toLowerCase,
        "finalColor" -> c.finalColor.toString.toLowerCase,
        "perf" -> Json.obj(
          "icon" -> iconOf(c),
          "name" -> c.perfType.trans
        )
      )
      .add("rematchOf" -> c.rematchOf)
      .add("direction" -> direction.map(_.name))
      // chessmen: a "Surprise me" position stays hidden until the game starts
      .add("initialFen" -> c.initialFen.filterNot(_ => ChessmenSurprise.is(c)))
      .add(
        "surprise" -> ChessmenSurprise
          .is(c)
          .option(lila.core.chessmen.text(summon[Translate].lang.language, "play.surprise.label"))
      )
      .add("declineReason" -> c.declineReason.map(_.trans.txt()))
      .add("declineReasonKey" -> c.declineReason.map(_.key))
      .add("open" -> c.open)
      .add("rules" -> c.nonEmptyRules)

  def all(challenges: AllChallenges)(using Translate) = Json.obj(
    "in" -> challenges.in.map(apply(Direction.In.some)),
    "out" -> challenges.out.map(apply(Direction.Out.some))
  )

  private def iconOf(c: Challenge): Icon =
    if c.variant == chess.variant.FromPosition
    then Icon.Feather
    else c.perfType.icon
