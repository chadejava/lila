package lila.web

import java.security.{ KeyFactory, PrivateKey, SecureRandom, Signature }
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyReadables.*
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String // chessmen: M-191, the level request's body
import play.api.libs.ws.StandaloneWSClient

import lila.core.chessmenAi as cai
import lila.db.dsl.{ *, given }

/* chessmen: CM-P054, playground settings kept by the chess.men site (SSCH) and changed by admins through the site's
 * admin tools: the tester lists (master level, planted chances, characters) and a fixed list of switches
 * (`switches` below, each with its allowed values; anything else is ignored).
 *
 * Every `refresh` (60 s) lila asks the site (GET <chessmen.site-url>/api/play/settings) with a pass signed by its
 * own settings key (chessmen.settings.key-id / private-key; a key pair only for this, one per environment; act
 * "settings", aud = the site's name as in the hand-over). The answer replaces only the tester lists and switches it
 * names; one the site does not send (or with a value not allowed) keeps the config file's value. The last good answer is saved in the database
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
  private val base = Base(cai.chance, cai.master, cai.characters, cai.settings, cai.relief, cai.substitution, cai.roam, cai.style)

  // chessmen: M-186, the four level borders (cai.Settings.bands: the lowest rating of casual, intermediate, advanced
  // and expert), steps of 50; together they must rise and stay below ai.master.from, else the last good ones stay
  private val borderKeys = List("ai.casual.from", "ai.intermediate.from", "ai.advanced.from", "ai.expert.from")
  private val borderValues: Set[String] = (300 to 2350 by 50).map(_.toString).toSet
  @volatile private var refusedBorders = ""

  // the fixed list of switches and their allowed values (the same list as the chess.men site's catalog)
  private val switches: Map[String, Set[String]] =
    val onOff = Set("on", "off")
    Map(
      "ai.enabled" -> onOff,
      "ai.defense" -> onOff,
      "ai.master.enabled" -> onOff,
      "ai.master.from" -> Set("2000", "2100", "2200", "2300", "2400"),
      "ai.chance.enabled" -> onOff,
      "ai.chance.max-rounds" -> Set("1", "2", "3"),
      "ai.relief.enabled" -> onOff,
      "ai.substitution.enabled" -> onOff,
      "character.roam.enabled" -> onOff,
      "character.roam.share" -> Set("0.10", "0.25", "0.50"),
      // chessmen: M-191, easier games per member (the site decides) and the time-loss rule
      "ai.style.enabled" -> onOff,
      "ai.timewin.cp" -> Set("0", "200", "300", "400", "500"),
      "ai.resign.members" -> onOff, // chessmen: M-221
      "study.enabled" -> onOff // chessmen: M-294, Study on Play (the site uses the same setting for its Study links)
    ) ++ borderKeys.map(_ -> borderValues) ++ base.characters.keys.map(id => s"character.$id.enabled" -> onOff)

  @volatile private var current: Map[String, String] = Map.empty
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
    cai.setLevelAsker(askLevel) // chessmen: M-191
    cai.setGuestAsker(askGuest) // chessmen: M-398
    loadSaved()
    summon[Scheduler].scheduleWithFixedDelay(5.seconds, conf.refresh): () =>
      refresh()

  /* what the playground uses now, for the log and checks */
  def status: JsObject = Json.obj(
    "override" -> conf.overrideConfig,
    "enabled" -> conf.enabled,
    "lastAnswer" -> lastAnswer.map(_.toString),
    "settings" -> current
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

  /* chessmen: M-191, asks the site for a member's level plan (POST <site>/api/play/level); the pass (act "level")
   * carries the SHA-256 of the body, so the body cannot be changed on the way. One attempt, at most `levelTimeout`:
   * no answer = no plan (lila then uses today's rule). */
  private val levelPath = "/api/play/level"

  /* chessmen: M-398, the guest win target: the same signed request with "guest": the guest's state (the site's own
   * JSON text, kept by lila) and the guest's new results; the answer is the level and the new state. */
  private def askGuest(speed: String, state: String, games: List[cai.LevelGame]): Fu[Option[cai.GuestAnswer]] =
    val body = Json.stringify(
      Json.obj(
        "guest" -> true,
        "speed" -> speed,
        "state" -> state,
        "games" -> games.map(x => Json.obj("sp" -> x.speed, "r" -> x.result, "k" -> x.key, "t" -> x.at))
      )
    )
    val req = direct
      .map((url, host) => ws.url(s"${url.stripSuffix("/")}$levelPath").withVirtualHost(host))
      .orElse(Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$levelPath")))
    (req, pass("level", Some(sha256(body)))) match
      case (Some(r), Some(p)) =>
        r.withRequestTimeout(levelTimeout)
          .addHttpHeaders("X-Chessmen-Pass" -> p, "Content-Type" -> "application/json")
          .post(body)
          .map: res =>
            if res.status != 200 then none
            else
              Json.parse(res.body[String]).asOpt[JsObject].filter(js => (js \ "ok").asOpt[Boolean].contains(true)).flatMap {
                js =>
                  for
                    pick <- (js \ "level").asOpt[String].filter(_.matches("member-[a-z0-9-]{2,40}"))
                    st <- (js \ "state").asOpt[String].filter(_.length <= 4000)
                  yield cai.GuestAnswer(pick, st)
              }
          .recover { case e: Exception =>
            logger.info(s"Guest level from chess.men not read: ${e.getClass.getSimpleName}")
            none
          }
      case _ => fuccess(none)
  private val levelTimeout = 700.millis
  private def askLevel(q: cai.LevelAsk): Fu[Option[cai.Plan]] =
    val body = Json.stringify(
      Json.obj(
        "member" -> q.member,
        "speed" -> q.speed,
        "rating" -> q.rating,
        "losses" -> q.losses,
        "last" -> q.last,
        "history" -> q.history.map((g, s, e) => Json.obj("g" -> g, "s" -> s, "e" -> e)),
        // chessmen: M-219, the recent results for the site's win target
        "games" -> q.games.map(x => Json.obj("sp" -> x.speed, "r" -> x.result, "k" -> x.key, "t" -> x.at))
      )
    )
    val req = direct
      .map((url, host) => ws.url(s"${url.stripSuffix("/")}$levelPath").withVirtualHost(host))
      .orElse(Chessmen.siteUrl.map(u => ws.url(s"${u.stripSuffix("/")}$levelPath")))
    (req, pass("level", Some(sha256(body)))) match
      case (Some(r), Some(p)) =>
        r.withRequestTimeout(levelTimeout)
          .addHttpHeaders("X-Chessmen-Pass" -> p, "Content-Type" -> "application/json")
          .post(body)
          .map: res =>
            if res.status != 200 then
              logger.info(s"Level plan from chess.men: status ${res.status}")
              none
            else
              Json.parse(res.body[String]).asOpt[JsObject].filter(js => (js \ "ok").asOpt[Boolean].contains(true)).flatMap {
                js =>
                  for
                    st <- (js \ "style").asOpt[String].filter(Set("relaxed", "balanced", "challenge"))
                    why <- (js \ "why").asOpt[String].filter(Set("normal", "plan", "losses", "target"))
                    // chessmen: M-219, the win target's level: a member tbase profile key, never a character
                    pick = (js \ "level").asOpt[String].filter(_.matches("member-[a-z0-9-]{2,40}"))
                    if why != "target" || pick.isDefined
                  yield cai.Plan(
                    st,
                    why,
                    (js \ "g").asOpt[Int].getOrElse(0).atLeast(0),
                    (js \ "s").asOpt[Int].getOrElse(0).atLeast(0).atMost(2),
                    pick = pick.filter(_ => why == "target")
                  )
              }
          .recover { case e: Exception =>
            logger.info(s"Level plan from chess.men not read: ${e.getClass.getSimpleName}")
            none
          }
      case _ => fuccess(none)

  private def sha256(s: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8")).map("%02x".format(_)).mkString

  /* Applies the answer's tester lists and switches; true when it was readable. What the answer does not have (or
   * has with a value not allowed) keeps the config file's value. */
  private def apply(js: JsObject, from: String): Boolean =
    (js \ "settings").asOpt[JsObject] match
      case None => false
      case Some(s) =>
        val lists: Map[String, Set[String]] = s.fields.collect {
          case (k, JsArray(items)) if knownList(k) =>
            k -> items.toList.flatMap(_.asOpt[String]).map(_.trim.toLowerCase).filter(_.matches("[0-9]{6,15}")).toSet
        }.toMap
        val sw: Map[String, String] = s.fields.collect {
          case (k, JsString(v)) if switches.get(k).exists(_.contains(v.trim)) => k -> v.trim
        }.toMap
        def on(k: String, default: Boolean) = sw.get(k).fold(default)(_ == "on")
        def int(k: String, default: Int) = sw.get(k).flatMap(_.toIntOption).getOrElse(default)
        def dbl(k: String, default: Double) = sw.get(k).flatMap(_.toDoubleOption).getOrElse(default)
        if !conf.overrideConfig then
          val masterFrom = int("ai.master.from", base.master.from)
          val asked = borderKeys.zip(base.settings.bands).map((k, d) => int(k, d)).toVector
          val bands =
            if asked.zip(asked.drop(1)).forall(_ < _) && asked.lastOption.forall(_ < masterFrom) then
              refusedBorders = ""
              asked
            else
              val text = asked.mkString("/")
              if refusedBorders != text then
                refusedBorders = text
                logger.warn(
                  s"Settings from chess.men: level borders $text refused (each must be higher than the one before, the last below ai.master.from $masterFrom); ${cai.settings.bands.mkString("/")} stay"
                )
              cai.settings.bands
          cai.setSettings(
            base.settings.copy(
              enabled = on("ai.enabled", base.settings.enabled),
              defense = on("ai.defense", base.settings.defense),
              bands = bands
            )
          )
          cai.setMaster(
            base.master.copy(
              enabled = on("ai.master.enabled", base.master.enabled),
              from = int("ai.master.from", base.master.from),
              testers = lists.getOrElse("testers.master", base.master.testers)
            )
          )
          // an empty chance list would mean "everyone": the site refuses it, and so does lila
          cai.setChance(
            base.chance.copy(
              enabled = on("ai.chance.enabled", base.chance.enabled),
              maxRounds = int("ai.chance.max-rounds", base.chance.maxRounds),
              testers = lists.get("testers.chance").filter(_.nonEmpty).getOrElse(base.chance.testers)
            )
          )
          cai.setRelief(base.relief.copy(enabled = on("ai.relief.enabled", base.relief.enabled)))
          cai.setSubstitution(base.substitution.copy(enabled = on("ai.substitution.enabled", base.substitution.enabled)))
          // a character switched off is also out of roaming (cai.roamCandidates takes only enabled characters)
          cai.setCharacters(
            base.characters.values.toList.map: c =>
              c.copy(
                enabled = on(s"character.${c.id}.enabled", c.enabled),
                testers = lists.getOrElse(s"testers.character.${c.id}", c.testers)
              )
          )
          cai.setRoam(
            base.roam.copy(
              enabled = on("character.roam.enabled", base.roam.enabled),
              share = dbl("character.roam.share", base.roam.share)
            )
          )
          cai.setStyle( // chessmen: M-191
            base.style.copy(
              enabled = on("ai.style.enabled", base.style.enabled),
              timeWinCp = int("ai.timewin.cp", base.style.timeWinCp),
              resignMembers = on("ai.resign.members", base.style.resignMembers)
            )
          )
        // chessmen M-294: Study on Play follows the chess.men setting; without it the config file decides
        Chessmen.setStudy(on("study.enabled", Chessmen.studyFromConfig))
        val now = lists.view.mapValues(_.toList.sorted.mkString("[", ",", "]")).toMap ++ sw
        if now != current then
          logger.info(
            s"Settings from chess.men ($from, version ${(js \ "version").asOpt[Int].getOrElse(0)}): " +
              now.toList.sortBy(_._1).map((k, v) => s"$k=$v").mkString(" ")
          )
          current = now
        true

  private def knownList(k: String) =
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

  // chessmen: M-191, act "level" with the body's hash for the level plan
  private def pass(act: String = "settings", bodyHash: Option[String] = None): Option[String] =
    for
      (kid, k) <- key
      aud <- ChessmenHandover.siteAudience
    yield
      val iat = java.time.Instant.now.getEpochSecond
      val json = Json.obj("iat" -> iat, "exp" -> (iat + 60), "nonce" -> nonce(), "kid" -> kid, "aud" -> aud, "act" -> act) ++
        bodyHash.fold(Json.obj())(h => Json.obj("body" -> h))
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

  private case class Base(
      chance: cai.Chance,
      master: cai.Master,
      characters: Map[String, cai.Character],
      settings: cai.Settings,
      relief: cai.Relief,
      substitution: cai.Substitution,
      roam: cai.Roam,
      style: cai.Style // chessmen: M-191
  )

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
