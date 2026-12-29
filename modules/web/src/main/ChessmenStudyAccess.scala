package lila.web

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyReadables.*
import play.api.libs.ws.DefaultBodyWritables.*
import play.api.libs.ws.StandaloneWSClient

import lila.core.chessmenStudy.Access
import lila.memo.CacheApi.invalidate

/* chessmen: M-291, Study on Play. Who is a coach's student, an assistant coach or an admin lives only in the
 * chess.men site (SSCH). lila asks <chessmen.site-url>/api/coach/study-access with a pass signed by its hand-over key
 * (act "study-access", the person's number) and keeps the answer one minute in memory. No answer within 3 seconds,
 * a refused pass or any error gives `none` (no coach, no student, no admin): a coach's study is then not shown,
 * and the failure is not kept, so the next page asks again.
 * Answer: {"ok":true,"admin":false,"coach":true,"coaches":["1001004714"],"assists":[],"names":{"1001004714":"Ray"}} */
final class ChessmenStudyAccess(
    ws: StandaloneWSClient,
    direct: Option[(String, String)],
    cacheApi: lila.memo.CacheApi
)(using Executor):

  private val logger = lila.log("chessmen")
  private val path = "/api/coach/study-access"

  private val cache = cacheApi[String, Option[Access]](4096, "chessmen.studyAccess"):
    _.expireAfterWrite(1.minute).buildAsyncFuture(fetch)

  def of(number: String): Fu[Access] =
    if !number.matches("[0-9]{6,15}") then fuccess(lila.core.chessmenStudy.none)
    else
      cache
        .get(number)
        .map:
          case Some(a) => a
          case None =>
            cache.invalidate(number) // a failure is not kept
            lila.core.chessmenStudy.none

  private def fetch(number: String): Fu[Option[Access]] =
    ChessmenHandover.make(number, Some("study-access")) match
      case None => fuccess(none)
      case Some(pass) =>
        val body = Map("pass" -> Seq(pass))
        val viaDirect = direct.map((url, host) => ws.url(s"${url.stripSuffix("/")}$path").withVirtualHost(host))
        val viaSite = Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$path"))
        def attempt(rs: List[play.api.libs.ws.StandaloneWSRequest]): Fu[Option[Access]] = rs match
          case Nil => fuccess(none)
          case r :: more =>
            r.withRequestTimeout(3.seconds)
              .post(body)
              .map: res =>
                if res.status == 200 then read(Json.parse(res.body[String]))
                else none
              .recover { case _: Exception => none }
              .flatMap:
                case None if more.nonEmpty => attempt(more)
                case found =>
                  if found.isEmpty then logger.info(s"Study access of a member not answered by the site")
                  fuccess(found)
        attempt(viaDirect.toList ::: viaSite.toList)

  private def numbers(js: JsValue, key: String): Set[String] =
    (js \ key).asOpt[List[String]].orZero.filter(_.matches("[0-9]{6,15}")).toSet

  private def read(js: JsValue): Option[Access] =
    (js \ "ok")
      .asOpt[Boolean]
      .filter(identity)
      .map: _ =>
        Access(
          admin = (js \ "admin").asOpt[Boolean] | false,
          coach = (js \ "coach").asOpt[Boolean] | false,
          coaches = numbers(js, "coaches"),
          assists = numbers(js, "assists"),
          names = (js \ "names")
            .asOpt[Map[String, String]]
            .orZero
            .collect { case (n, name) if n.matches("[0-9]{6,15}") => n -> name.trim.take(60) }
        )
