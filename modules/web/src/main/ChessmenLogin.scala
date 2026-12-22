package lila.web

import java.security.{ KeyFactory, PublicKey, SecureRandom, Signature }
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

import play.api.libs.json.*

/* chessmen: sign-in with Google, Lichess or Chess.com through Raynoe (docs/LOGIN_DESIGN.md and
 * LOGIN_RAYNOE_NOTES.md in the lila-fork notes).
 *
 * Raynoe does the provider handshake and sends the visitor back with a signed "pass":
 *   base64url(JSON) "." base64url(RSA-SHA256 signature of the text before the dot)
 *   JSON = {"n":"9990000101","iat":..,"exp":..,"nonce":"<state>","kid":"cm-2026-12"}
 * lila holds only Raynoe's PUBLIC key (config chessmen.login.public-key, PEM): it can check a pass but never
 * make one, so lila holds no sign-in credential. No email ever reaches lila; the account name is the number. */
object ChessmenLogin:

  // the public keys lila accepts, by key id ("kid"); a second key can be added while Raynoe changes keys
  @volatile private var keys: Map[String, PublicKey] = Map.empty

  def load(kid: Option[String], pem: Option[String]): Unit =
    keys = (for
      k <- kid.filter(_.nonEmpty)
      p <- pem.flatMap(readPem)
    yield Map(k -> p)).getOrElse(Map.empty)
    if keys.isEmpty then lila.log("chessmen").info("Provider sign-in: no Raynoe public key configured")

  def configured = keys.nonEmpty

  private def readPem(pem: String): Option[PublicKey] =
    scala.util
      .Try:
        val body = pem
          .replace("-----BEGIN PUBLIC KEY-----", "")
          .replace("-----END PUBLIC KEY-----", "")
          .replaceAll("\\s", "")
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder.decode(body)))
      .toOption

  private def nowSeconds: Long = java.time.Instant.now.getEpochSecond

  private val random = SecureRandom()
  private val stateChars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

  /* the random value lila sends to Raynoe and keeps in the visitor's browser (cookie) */
  def newState: String = (1 to 32).map(_ => stateChars(random.nextInt(stateChars.length))).mkString

  val stateCookie = "cm_login"

  // a nonce is accepted once; kept until the pass would have expired anyway
  private val used = ConcurrentHashMap[String, Long]()

  private def markUsed(nonce: String, exp: Long): Boolean =
    val now = nowSeconds
    if used.size > 10000 then used.entrySet.removeIf(_.getValue < now)
    Option(used.putIfAbsent(nonce, exp)).isEmpty

  /* The chess.men number when the pass is valid: signature by a known key, not expired, nonce = the state
   * kept in the visitor's browser, never used before. Left = why not (for the log, never shown in detail).
   * Right also carries the optional language hint "lang" (a lila language code such as "id-ID", from the
   * player's country flag at Lichess or Chess.com), used only when the account is created. */
  def check(pass: String, expectedState: String): Either[String, (String, Option[String])] =
    pass.split('.') match
      case Array(head, sig) =>
        val payload = scala.util.Try(Json.parse(Base64.getUrlDecoder.decode(head))).toOption.flatMap(_.asOpt[JsObject])
        val number = payload.flatMap(p => (p \ "n").asOpt[String])
        val exp = payload.flatMap(p => (p \ "exp").asOpt[Long])
        val nonce = payload.flatMap(p => (p \ "nonce").asOpt[String])
        val key = payload.flatMap(p => (p \ "kid").asOpt[String]).flatMap(keys.get)
        val lang = payload.flatMap(p => (p \ "lang").asOpt[String]).filter(_.matches("[a-z]{2,3}-[A-Z]{2}"))
        if payload.isEmpty then Left("unreadable pass")
        else if key.isEmpty then Left("unknown key")
        else if !verify(key.get, head, sig) then Left("bad signature")
        else if !exp.exists(_ > nowSeconds) then Left("expired")
        else if !nonce.contains(expectedState) || expectedState.isEmpty then Left("state does not match")
        else if !number.exists(_.matches("[0-9]{6,15}")) then Left("bad number")
        else if !markUsed(nonce.get, exp.get) then Left("already used")
        else Right(number.get -> lang)
      case _ => Left("unreadable pass")

  private def verify(key: PublicKey, head: String, sig: String): Boolean =
    scala.util
      .Try:
        val s = Signature.getInstance("SHA256withRSA")
        s.initVerify(key)
        s.update(head.getBytes("US-ASCII"))
        s.verify(Base64.getUrlDecoder.decode(sig))
      .getOrElse(false)
