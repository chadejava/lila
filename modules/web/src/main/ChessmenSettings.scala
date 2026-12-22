package lila.web

import java.security.{ KeyFactory, PrivateKey, SecureRandom, Signature }
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyReadables.*
import play.api.libs.ws.StandaloneWSClient

import lila.core.chessmenAi as cai
import lila.db.dsl.{ *, given }

/* chessmen: CM-P054, playground settings kept by the chess.men site (SSCH) and changed by admins through the admin
 * MCP: the tester lists now (master level, planted chances, characters), switches later.
 *
 * Every `refresh` (60 s) lila asks the site (GET <chessmen.site-url>/api/play/settings) with a pass signed by its
 * own settings key (chessmen.settings.key-id / private-key; a key pair only for this, one per environment; act
 * "settings", aud = the site's name as in the hand-over). The answer replaces only the tester lists it names; a
 * list the site does not send keeps the config file's value. The last good answer is saved in the database
 * (chessmen_setting_cache), so lila keeps the last known values when the site cannot be reached, also right after
 * a restart; only without any answer does it use the config file.
 *
 * Emergency: chessmen.settings.override = true ignores the site's settings and uses the config file's values (and
 * asks the site nothing). Off unless chessmen.settings.enabled. */
final class ChessmenSettings(
    ws: StandaloneWSClient,
    coll: Coll,
    conf: ChessmenSettings.Config,
    direct: Option[(String, String)]
)(using Executor, Scheduler):

  import ChessmenSettings.*

  private val logger = lila.log("chessmen")
  private val path = "/api/play/settings"

  // the config file's values, as the AI module loaded them at start (lila.fishnet.Env is built before this module)
  private val base = Base(cai.chance, cai.master, cai.characters)

  @volatile private var current: Map[String, Set[String]] = Map.empty
  @volatile private var lastAnswer: Option[Instant] = None
  @volatile private var staleWarned = false
  private val startedAt = nowInstant

  private val key: Option[(String, PrivateKey)] =
    for
      kid <- conf.keyId.filter(_.nonEmpty)
      pem <- conf.privateKey
      k <- readPrivate(pem)
    yield kid -> k

  if conf.overrideConfig then
    logger.warn("Settings: OVERRIDE on: the chess.men settings are ignored, the config file's values are used")
  else if !conf.enabled then logger.info("Settings from chess.men: off")
  else if key.isEmpty || ChessmenHandover.siteAudience.isEmpty || Chessmen.siteUrl.isEmpty then
    logger.warn("Settings from chess.men: not set up (settings key, site name or site address missing)")
  else
    logger.info(s"Settings from chess.men: on, every ${conf.refresh.toSeconds} s")
    loadSaved()
    summon[Scheduler].scheduleWithFixedDelay(5.seconds, conf.refresh): () =>
      refresh()

  /* what the playground uses now, for the log and checks */
  def status: JsObject = Json.obj(
    "override" -> conf.overrideConfig,
    "enabled" -> conf.enabled,
    "lastAnswer" -> lastAnswer.map(_.toString),
    "settings" -> current.view.mapValues(_.toList.sorted).toMap
  )

  private def refresh(): Unit =
    fetch()
      .map:
        case Some(js) =>
          lastAnswer = Some(nowInstant)
          staleWarned = false
          if apply(js, "site") then save(js)
        case None => warnIfStale()
      .recover { case e: Exception =>
        logger.info(s"Settings from chess.men not read: ${e.getMessage}")
        warnIfStale()
      }

  private def warnIfStale(): Unit =
    // 15 minutes without an answer, counted from the last answer or from the start
    val old = lastAnswer.getOrElse(startedAt).isBefore(nowInstant.minusMinutes(15))
    if old && !staleWarned then
      staleWarned = true
      logger.warn(
        s"Settings from chess.men: no answer for 15 minutes or more, the last known values stay (${lastAnswer.fold("none since start")(_.toString)})"
      )

  /* the site on the local network first (chessmen.site-direct), then its public address; a fresh pass per attempt,
   * because the site accepts each pass once */
  private def fetch(): Fu[Option[JsObject]] =
    val viaDirect = direct.map((url, host) => ws.url(s"${url.stripSuffix("/")}$path").withVirtualHost(host))
    val viaSite = Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$path"))
    def attempt(reqs: List[play.api.libs.ws.StandaloneWSRequest]): Fu[Option[JsObject]] = reqs match
      case Nil => fuccess(none)
      case r :: rest =>
        pass() match
          case None => fuccess(none)
          case Some(p) =>
            r.withRequestTimeout(10.seconds)
              .addHttpHeaders("X-Chessmen-Pass" -> p)
              .get()
              .map: res =>
                if res.status == 200 then
                  Json.parse(res.body[String]).asOpt[JsObject].filter(js => (js \ "ok").asOpt[Boolean].contains(true))
                else
                  logger.info(s"Settings from chess.men: status ${res.status}")
                  none
              .recover { case _: Exception => none }
              .flatMap:
                case None if rest.nonEmpty => attempt(rest)
                case found => fuccess(found)
    attempt(viaDirect.toList ::: viaSite.toList)

  /* Applies the answer's tester lists; true when it was readable. Lists not in the answer keep the config file. */
  private def apply(js: JsObject, from: String): Boolean =
    (js \ "settings").asOpt[JsObject] match
      case None => false
      case Some(s) =>
        val lists: Map[String, Set[String]] = s.fields.collect {
          case (k, JsArray(items)) if knownKey(k) =>
            k -> items.toList.flatMap(_.asOpt[String]).map(_.trim.toLowerCase).filter(_.matches("[0-9]{6,15}")).toSet
        }.toMap
        if !conf.overrideConfig then
          cai.setMaster(base.master.copy(testers = lists.getOrElse("testers.master", base.master.testers)))
          // an empty chance list would mean "everyone": the site refuses it, and so does lila
          cai.setChance(
            base.chance.copy(testers = lists.get("testers.chance").filter(_.nonEmpty).getOrElse(base.chance.testers))
          )
          cai.setCharacters(
            base.characters.values.toList.map: c =>
              c.copy(testers = lists.getOrElse(s"testers.character.${c.id}", c.testers))
          )
        if lists != current then
          logger.info(
            s"Settings from chess.men ($from, version ${(js \ "version").asOpt[Int].getOrElse(0)}): " +
              lists.toList.sortBy(_._1).map((k, v) => s"$k=${v.toList.sorted.mkString("[", ",", "]")}").mkString(" ")
          )
          current = lists
        true

  private def knownKey(k: String) =
    k == "testers.master" || k == "testers.chance" ||
      (k.startsWith("testers.character.") && base.characters.contains(k.stripPrefix("testers.character.")))

  private def save(js: JsObject): Unit =
    coll.update
      .one(bid("current"), bdoc("json" -> Json.stringify(js), "at" -> nowInstant), upsert = true)
      .recover { case e: Exception => logger.info(s"Settings cache not saved: ${e.getMessage}") }

  private def loadSaved(): Unit =
    coll
      .one[Bdoc](bid("current"))
      .map:
        _.flatMap(_.getAsOpt[String]("json")).flatMap(s => Json.parse(s).asOpt[JsObject]).foreach: js =>
          if lastAnswer.isEmpty then apply(js, "saved copy")
      .recover { case e: Exception => logger.info(s"Settings cache not read: ${e.getMessage}") }

  /* ---------- the pass: base64url(JSON) "." base64url(RSA-SHA256), as the hand-over (ChessmenHandover) ---------- */

  private def pass(): Option[String] =
    for
      (kid, k) <- key
      aud <- ChessmenHandover.siteAudience
    yield
      val iat = java.time.Instant.now.getEpochSecond
      val json = Json.obj("iat" -> iat, "exp" -> (iat + 60), "nonce" -> nonce(), "kid" -> kid, "aud" -> aud, "act" -> "settings")
      val head = b64(Json.stringify(json).getBytes("UTF-8"))
      val s = Signature.getInstance("SHA256withRSA")
      s.initSign(k)
      s.update(head.getBytes("US-ASCII"))
      s"$head.${b64(s.sign())}"

object ChessmenSettings:

  case class Config(
      enabled: Boolean,
      overrideConfig: Boolean,
      keyId: Option[String],
      privateKey: Option[String],
      refresh: FiniteDuration
  )

  private case class Base(chance: cai.Chance, master: cai.Master, characters: Map[String, cai.Character])

  private val random = SecureRandom()
  private val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
  private def nonce(): String = (1 to 32).map(_ => chars(random.nextInt(chars.length))).mkString
  private def b64(bytes: Array[Byte]) = Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  private def readPrivate(pem: String): Option[PrivateKey] =
    scala.util
      .Try:
        val body = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "")
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder.decode(body)))
      .toOption
