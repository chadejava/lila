package lila.web

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyReadables.*
import play.api.libs.ws.DefaultBodyWritables.*
import play.api.libs.ws.StandaloneWSClient
import play.api.mvc.{ Cookie, RequestHeader }

/* chessmen: M-389, daily limits. Before a puzzle or an endgame position opens, lila asks the chess.men site the general
 * question "may this player have another one today?" (<chessmen.site-url>/api/play/allow, a pass signed by the
 * hand-over key, act "allow"). Nothing about membership types, plans or prices lives in lila: the site decides.
 * The player: their chess.men number, or a guest (number 000000 and g, a hash of the cm_day cookie: a random token
 * only for this count, so the same browser counts as the same guest, no tracking beyond that). No answer within
 * 3 seconds or any error: allowed (the player continues). Answer: {"ok":true,"allowed":false,"limit":10}. */
final class ChessmenAllow(ws: StandaloneWSClient, direct: Option[(String, String)])(using Executor):

  private val logger = lila.log("chessmen")
  private val path = "/api/play/allow"
  private val guestNumber = "000000"

  private val dayCookie = "cm_day"
  private val tokenRegex = "[A-Za-z0-9_-]{24,64}".r

  /* A guest's count token: the cm_day cookie, or a new one (the cookie to set then). Host-only, one year. */
  def guestToken(req: RequestHeader): (String, Option[Cookie]) =
    req.cookies.get(dayCookie).map(_.value).filter(tokenRegex.matches) match
      case Some(t) => t -> none
      case None =>
        val t = ChessmenGuest.newToken()
        t -> Cookie(
          dayCookie,
          t,
          maxAge = Some(365 * 24 * 3600),
          path = "/",
          domain = none,
          secure = req.secure,
          httpOnly = true,
          sameSite = Cookie.SameSite.Lax.some
        ).some

  /* None = allowed; Some(limit) = today's limit is reached (for the calm sentence).
   * number: the member's chess.men number; guest: the guest's token (guestToken) when not signed in. */
  def check(number: Option[String], guest: Option[String], req: RequestHeader, kind: String, item: String): Fu[Option[Int]] =
    val member = number.filter(_.matches("[0-9]{6,15}"))
    val guestKey = if member.isDefined then none else guest.map(t => ChessmenGuest.hash(s"allow:$t").take(32))
    val tz = req.cookies.get("cm_tz").map(_.value).filter(_.matches("-?[0-9]{1,3}"))
    if member.isEmpty && guestKey.isEmpty then fuccess(none)
    else
      val extra = Json.obj("k" -> kind, "i" -> item.take(40)) ++
        guestKey.fold(Json.obj())(g => Json.obj("g" -> g)) ++ tz.fold(Json.obj())(t => Json.obj("tz" -> t))
      ChessmenHandover.make(member | guestNumber, Some("allow"), extra) match
        case None => fuccess(none)
        case Some(pass) =>
          val body = Map("pass" -> Seq(pass))
          val viaDirect = direct.map((url, host) => ws.url(s"${url.stripSuffix("/")}$path").withVirtualHost(host))
          val viaSite = Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$path"))
          def attempt(rs: List[play.api.libs.ws.StandaloneWSRequest]): Fu[Option[Option[Int]]] = rs match
            case Nil => fuccess(none)
            case r :: more =>
              r.withRequestTimeout(3.seconds)
                .post(body)
                .map: res =>
                  if res.status != 200 then none
                  else
                    val js = Json.parse(res.body[String])
                    (js \ "ok").asOpt[Boolean].filter(identity).map: _ =>
                      if (js \ "allowed").asOpt[Boolean].contains(false) then (js \ "limit").asOpt[Int].filter(_ > 0).orElse(0.some)
                      else none
                .recover { case _: Exception => none }
                .flatMap:
                  case None if more.nonEmpty => attempt(more)
                  case found => fuccess(found)
          attempt(viaDirect.toList ::: viaSite.toList).map:
            case Some(answer) => answer
            case None =>
              logger.info("Daily limit not answered by the site: allowed")
              none
