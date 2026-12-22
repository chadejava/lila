package lila.web

import java.security.{ KeyFactory, MessageDigest, PublicKey, Signature }
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/* chessmen: signed server requests from Chess Stream (docs/COACHING_DESIGN.md §4.1, COACHING_SERVER_API.md).
 *
 * Chess Stream signs each request to /api/chessmen/... with its PRIVATE key; lila checks it with Chess Stream's
 * PUBLIC key (config chessmen.server-api.key-id + chessmen.server-api.public-key, PEM). lila holds no secret.
 *
 * Headers: X-Chessmen-Key (key id), X-Chessmen-Time (epoch seconds), X-Chessmen-Nonce (random, 16-64 chars of
 * [A-Za-z0-9_-]), X-Chessmen-Signature (base64url RSA-SHA256 of the text below).
 * Signed text, lines joined by "\n":
 *   CM1 / METHOD / path with query, as sent / time / nonce / key id / hex SHA-256 of the body bytes */
object ChessmenServerApi:

  @volatile private var keys: Map[String, PublicKey] = Map.empty

  // a second key pair may be listed while the sender switches keys: both are accepted
  def load(kid: Option[String], pem: Option[String], nextKid: Option[String] = None, nextPem: Option[String] = None): Unit =
    def one(k: Option[String], p: Option[String]) = (for
      k <- k.filter(_.nonEmpty)
      p <- p.flatMap(readPem)
    yield k -> p).toList
    keys = (one(kid, pem) ++ one(nextKid, nextPem)).toMap
    lila
      .log("chessmen")
      .info(s"Server API (Chess Stream): ${if keys.isEmpty then "off, no public key" else keys.keys.mkString(", ")}")

  def configured = keys.nonEmpty

  val maxSkewSeconds = 60L

  private def readPem(pem: String): Option[PublicKey] =
    scala.util
      .Try:
        val body = pem
          .replace("-----BEGIN PUBLIC KEY-----", "")
          .replace("-----END PUBLIC KEY-----", "")
          .replaceAll("\\s", "")
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder.decode(body)))
      .toOption

  // a nonce is accepted once; remembered while its time could still pass the clock check
  private val used = ConcurrentHashMap[String, Long]()

  private def markUsed(nonce: String, now: Long): Boolean =
    if used.size > 10000 then used.entrySet.removeIf(_.getValue < now - 2 * maxSkewSeconds)
    Option(used.putIfAbsent(nonce, now)).isEmpty

  def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  def signedText(method: String, uri: String, time: String, nonce: String, kid: String, body: Array[Byte]) =
    List("CM1", method.toUpperCase, uri, time, nonce, kid, sha256Hex(body)).mkString("\n")

  /* Right(key id) when the request is signed by a known key, within the clock window, with an unused nonce.
   * Left = why not (for the log; the caller answers 401 without details). */
  def check(method: String, uri: String, header: String => Option[String], body: Array[Byte]): Either[String, String] =
    val now = java.time.Instant.now.getEpochSecond
    (header("X-Chessmen-Key"), header("X-Chessmen-Time"), header("X-Chessmen-Nonce"), header("X-Chessmen-Signature")) match
      case (Some(kid), Some(time), Some(nonce), Some(sig)) =>
        val key = keys.get(kid)
        val t = time.toLongOption
        if key.isEmpty then Left("unknown key")
        else if !nonce.matches("[A-Za-z0-9_-]{16,64}") then Left("bad nonce")
        else if !t.exists(x => math.abs(now - x) <= maxSkewSeconds) then Left("time out of window")
        else if !verify(key.get, signedText(method, uri, time, nonce, kid, body), sig) then Left("bad signature")
        else if !markUsed(nonce, now) then Left("nonce already used")
        else Right(kid)
      case _ => Left("missing headers")

  private def verify(key: PublicKey, text: String, sig: String): Boolean =
    scala.util
      .Try:
        val s = Signature.getInstance("SHA256withRSA")
        s.initVerify(key)
        s.update(text.getBytes("UTF-8"))
        s.verify(Base64.getUrlDecoder.decode(sig))
      .getOrElse(false)
