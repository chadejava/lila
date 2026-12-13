package controllers

import org.apache.pekko.util.ByteString
import play.api.libs.json.*
import play.api.mvc.*

import lila.app.{ *, given }
import lila.web.ChessmenServerApi

/* chessmen: server-to-server API for Chess Stream, /api/chessmen/... (docs/COACHING_DESIGN.md §4).
 * Every action here is signed by Chess Stream (ChessmenServerApi); no cookie, no CSRF, no OAuth. */
final class ChessmenApi(env: Env) extends LilaController(env):

  private val maxBody = 1024 * 1024 // 1 MB: PGN chapters

  /* The body is read as bytes, because the signature covers its exact SHA-256. */
  private def Signed(f: Context ?=> ByteString => Fu[Result]): EssentialAction =
    AnonBodyOf(parse.byteString(maxBody)): body =>
      val req = ctx.req
      if !ChessmenServerApi.configured then NotFound(jsonError("Not available."))
      else
        ChessmenServerApi.check(req.method, req.uri, req.headers.get, body.toArray) match
          case Left(why) =>
            lila.log("chessmen").info(s"Server API refused ${req.method} ${req.path}: $why")
            Unauthorized(jsonError("Signature not accepted."))
          case Right(_) => f(body)

  /* Connection test for Chess Stream: echoes the method and the body's SHA-256. */
  def ping = Signed: body =>
    JsonOk(
      Json.obj(
        "ok" -> true,
        "method" -> ctx.req.method,
        "bodySha256" -> ChessmenServerApi.sha256Hex(body.toArray)
      )
    )
