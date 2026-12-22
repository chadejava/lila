package lila.web

import java.security.{ KeyFactory, PrivateKey, PublicKey, SecureRandom, Signature }
import java.security.spec.{ PKCS8EncodedKeySpec, X509EncodedKeySpec }
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

import play.api.libs.json.*

/* chessmen: sign-in hand-over between the playground and the chess.men C# site (docs/HANDOVER_DESIGN.md
 * in the lila-fork notes). A player signed in on one site follows a link to the other and arrives signed in.
 *
 * The sending site makes a short "hand-over pass" in the same format as Raynoe's pass:
 *   base64url(JSON) "." base64url(RSA-SHA256 signature of the text before the dot)
 *   JSON = {"n":"9990000101","iat":..,"exp":..,"nonce":"<random>","kid":"<key id>","aud":"<receiving site>"}
 * valid for one minute, accepted once, only by the site named in "aud" (site names as at Raynoe:
 * dev / play for the playground, web / home for the C# site).
 *
 * A sign-out pass has "act":"signout": the other site then signs out the same player too (and only them).
 * Impersonation (admins only): "act":"impersonate" with "t" = the player to view as, from the C# site;
 * "act":"impersonate-stop" in both directions. The receiving site still checks the admin's own permission.
 * Each site signs with its own private key and checks the other's passes with the other's public key.
 * lila's private key lives only in the server config (chessmen.handover.private-key), never in the code. */
object ChessmenHandover:

  // incoming: the C# site's public keys, by key id
  @volatile private var keys: Map[String, PublicKey] = Map.empty
  // outgoing: lila's own key
  @volatile private var own: Option[(String, PrivateKey)] = None
  // this playground's name ("aud" of incoming passes) and the C# site's name ("aud" of outgoing passes)
  @volatile private var selfName: Option[String] = None
  @volatile private var siteName: Option[String] = None

  def load(
      self: Option[String],
      site: Option[String],
      inKid: Option[String],
      inPem: Option[String],
      outKid: Option[String],
      outPem: Option[String],
      inNextKid: Option[String] = None, // chessmen: a second site key, accepted while the site switches keys
      inNextPem: Option[String] = None
  ): Unit =
    selfName = self
    siteName = site
    def one(k: Option[String], p: Option[String]) = (for
      k <- k.filter(_.nonEmpty)
      p <- p.flatMap(readPublic)
    yield k -> p).toList
    keys = (one(inKid, inPem) ++ one(inNextKid, inNextPem)).toMap
    own = for
      k <- outKid.filter(_.nonEmpty)
      p <- outPem.flatMap(readPrivate)
    yield k -> p
    lila.log("chessmen").info:
      s"Sign-in hand-over: in ${if keys.nonEmpty && selfName.isDefined then "on" else "off"}, " +
        s"out ${if own.isDefined && siteName.isDefined then "on" else "off"}"

  def canReceive = keys.nonEmpty && selfName.isDefined
  // CM-P054: the C# site's name, also the audience of lila's settings requests (ChessmenSettings)
  def siteAudience: Option[String] = siteName
  def canSend = own.isDefined && siteName.isDefined

  private def pemBody(pem: String, kind: String) =
    pem.replace(s"-----BEGIN $kind-----", "").replace(s"-----END $kind-----", "").replaceAll("\\s", "")

  private def readPublic(pem: String): Option[PublicKey] =
    scala.util
      .Try:
        KeyFactory
          .getInstance("RSA")
          .generatePublic(X509EncodedKeySpec(Base64.getDecoder.decode(pemBody(pem, "PUBLIC KEY"))))
      .toOption

  private def readPrivate(pem: String): Option[PrivateKey] =
    scala.util
      .Try:
        KeyFactory
          .getInstance("RSA")
          .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder.decode(pemBody(pem, "PRIVATE KEY"))))
      .toOption

  private def nowSeconds: Long = java.time.Instant.now.getEpochSecond
  private val lifetime = 60L
  private val random = SecureRandom()
  private val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
  private def newNonce: String = (1 to 32).map(_ => chars(random.nextInt(chars.length))).mkString
  private def b64(bytes: Array[Byte]) = Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  /* A pass for the C# site, for the signed-in player with this chess.men number;
   * act = Some("signout") for a sign-out pass. */
  private val reserved = Set("n", "iat", "exp", "nonce", "kid", "aud", "act")

  def make(number: String, act: Option[String] = None, extra: JsObject = Json.obj()): Option[String] =
    for
      (kid, key) <- own
      aud <- siteName
      if number.matches("[0-9]{6,15}")
    yield
      val iat = nowSeconds
      val json =
        Json.obj("n" -> number, "iat" -> iat, "exp" -> (iat + lifetime), "nonce" -> newNonce, "kid" -> kid, "aud" -> aud) ++
          act.fold(Json.obj())(a => Json.obj("act" -> a)) ++
          JsObject(extra.fields.filterNot(f => reserved(f._1))) // CM-P037: an assignment result's fields
      val head = b64(Json.stringify(json).getBytes("UTF-8"))
      val s = Signature.getInstance("SHA256withRSA")
      s.initSign(key)
      s.update(head.getBytes("US-ASCII"))
      s"$head.${b64(s.sign())}"

  // a nonce is accepted once; kept until the pass would have expired anyway
  private val used = ConcurrentHashMap[String, Long]()

  private def markUsed(nonce: String, exp: Long): Boolean =
    val now = nowSeconds
    if used.size > 10000 then used.entrySet.removeIf(_.getValue < now)
    Option(used.putIfAbsent(nonce, exp)).isEmpty

  /* The chess.men number of a valid incoming pass of this kind (act None = sign-in, Some("signout")).
   * Left = why not (for the log only). */
  def check(pass: String, act: Option[String] = None): Either[String, String] =
    checkPayload(pass, act).map(p => (p \ "n").as[String])

  /* An impersonation pass: (admin number, number of the player to view as). */
  def checkImpersonate(pass: String): Either[String, (String, String)] =
    checkPayload(pass, Some("impersonate")).flatMap: p =>
      (p \ "t").asOpt[String].filter(_.matches("[0-9]{6,15}")) match
        case Some(t) => Right((p \ "n").as[String] -> t)
        case None => Left("bad target")

  /* chessmen: CM-P037 A3, a coach's lesson assignment opened from chess.men: (number, lesson key, attempt ticket).
   * The pass is accepted once, like every pass; the caller checks the number against the signed-in player. */
  def checkLesson(pass: String): Either[String, (String, String, String)] =
    checkPayload(pass, Some("lesson")).flatMap: p =>
      val key = (p \ "k").asOpt[String].filter(_.matches("[A-Za-z0-9_-]{3,40}"))
      val ticket = (p \ "t").asOpt[String].filter(_.matches("[A-Za-z0-9_-]{32,64}"))
      (key, ticket) match
        case (Some(k), Some(t)) => Right(((p \ "n").as[String], k, t))
        case _ => Left("bad lesson or ticket")

  private def checkPayload(pass: String, act: Option[String]): Either[String, JsObject] =
    pass.split('.') match
      case Array(head, sig) =>
        val payload = scala.util.Try(Json.parse(Base64.getUrlDecoder.decode(head))).toOption.flatMap(_.asOpt[JsObject])
        def str(k: String) = payload.flatMap(p => (p \ k).asOpt[String])
        def num(k: String) = payload.flatMap(p => (p \ k).asOpt[Long])
        val key = str("kid").flatMap(keys.get)
        val (iat, exp, now) = (num("iat"), num("exp"), nowSeconds)
        if payload.isEmpty then Left("unreadable pass")
        else if key.isEmpty then Left("unknown key")
        else if !verify(key.get, head, sig) then Left("bad signature")
        else if !(str("aud").isDefined && str("aud") == selfName) then Left("not for this site")
        else if str("act") != act then Left("wrong kind of pass")
        else if !exp.exists(_ > now) then Left("expired")
        else if !(iat.isDefined && iat.get <= now + 30 && exp.get - iat.get <= 120) then Left("bad lifetime")
        else if !str("nonce").exists(_.matches("[A-Za-z0-9_-]{16,64}")) then Left("bad nonce")
        else if !str("n").exists(_.matches("[0-9]{6,15}")) then Left("bad number")
        else if !markUsed(str("nonce").get, exp.get) then Left("already used")
        else Right(payload.get)
      case _ => Left("unreadable pass")

  private def verify(key: PublicKey, head: String, sig: String): Boolean =
    scala.util
      .Try:
        val s = Signature.getInstance("SHA256withRSA")
        s.initVerify(key)
        s.update(head.getBytes("US-ASCII"))
        s.verify(Base64.getUrlDecoder.decode(sig))
      .getOrElse(false)

  /* Only a path on the same site: "/" or "/x...", never "//host" or a backslash. Up to 2000 characters: CM-P037 A3
   * sends a coach's lesson with its signed lesson pass (/lesson/<key>?t=<pass>, about 700 characters). */
  def safeNext(next: Option[String]): String =
    next
      .map(_.trim)
      .filter(n => n.length <= 2000 && n.matches("/([^/\\\\].*)?") && !n.exists(_.isControl))
      .getOrElse("/")
