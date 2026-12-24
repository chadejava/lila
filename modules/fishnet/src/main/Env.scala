package lila.fishnet

import com.softwaremill.macwire.*
import com.softwaremill.tagging.*
import io.lettuce.core.*
import org.apache.pekko.actor.*
import play.api.Configuration
import play.api.libs.ws.StandaloneWSClient

import lila.common.Bus
import lila.common.autoconfig.*
import lila.common.config.given
import lila.core.config.*

@Module
private class FishnetConfig(
    @ConfigName("offline_mode") val offlineMode: Boolean,
    @ConfigName("client_min_version") val clientMinVersion: String,
    @ConfigName("redis.uri") val redisUri: String,
    val explorerEndpoint: String,
    val explorerOauthToken: Secret
)

@Module
final class Env(
    appConfig: Configuration,
    uciMemo: lila.core.game.UciMemo,
    requesterApi: lila.analyse.RequesterApi,
    getSinglePvEval: lila.tree.CloudEval.GetSinglePvEval,
    gameRepo: lila.core.game.GameRepo,
    gameApi: lila.core.game.GameApi,
    analysisRepo: lila.analyse.AnalysisRepo,
    userApi: lila.core.user.UserApi,
    db: lila.db.Db,
    cacheApi: lila.memo.CacheApi,
    settingStore: lila.memo.SettingStore.Builder,
    ws: StandaloneWSClient,
    sink: lila.analyse.Analyser,
    shutdown: org.apache.pekko.actor.CoordinatedShutdown
)(using Executor, ActorSystem, Scheduler, org.apache.pekko.stream.Materializer, lila.core.config.RateLimit):

  private val config = appConfig.get[FishnetConfig]("fishnet")(using AutoConfig.loader)

  private lazy val analysisColl = db(CollName("fishnet_analysis"))

  private lazy val redis = FishnetRedis(
    RedisClient.create(RedisURI.create(config.redisUri)),
    "fishnet-in",
    "fishnet-out",
    shutdown
  )

  private lazy val clientVersion = Client.ClientVersion(config.clientMinVersion)

  private lazy val repo = new FishnetRepo(
    analysisColl = analysisColl,
    clientColl = db(CollName("fishnet_client")),
    cacheApi = cacheApi
  )

  private lazy val monitor: Monitor = wire[Monitor]

  private lazy val evalCache = wire[FishnetEvalCache]

  private lazy val analysisBuilder = wire[AnalysisBuilder]

  private lazy val apiConfig = FishnetApi.Config(offlineMode = config.offlineMode)

  private lazy val socketExists: GameId => Fu[Boolean] = id =>
    Bus.ask[Boolean, lila.core.round.SocketExists](lila.core.round.SocketExists(id, _))

  lazy val api: FishnetApi = wire[FishnetApi]

  lazy val openingBookDepth = settingStore[Int](
    "fishnetOpeningBookDepth",
    default = 0,
    text = "Fishnet: use opening explorer until ply".some
  ).taggedWith[FishnetOpeningBook.Depth]

  private lazy val openingBook: FishnetOpeningBook = wire[FishnetOpeningBook]

  lazy val player = wire[FishnetPlayer]

  private val limiter = wire[FishnetLimiter]

  lazy val analyser = wire[Analyser]

  lazy val awaiter = wire[FishnetAwaiter]

  wire[Cleaner]

  private def disable(keyOrUser: String) =
    repo.toKey(keyOrUser).flatMap(repo.enableClient(_, v = false))

  lila.common.Cli.handle():
    case "fishnet" :: "client" :: "create" :: name :: Nil =>
      userApi
        .enabledById(UserStr(name))
        .map(_.exists(_.marks.clean))
        .flatMap:
          if _ then
            api.createClient(UserStr(name).id).map { client =>
              Bus.pub(lila.core.fishnet.NewKey(client.userId, client.key.value))
              s"Created key: ${client.key.value} for: $name"
            }
          else fuccess("User missing, closed, or banned")
    case "fishnet" :: "client" :: "delete" :: key :: Nil =>
      repo.toKey(key).flatMap(repo.deleteClient).inject("done!")
    case "fishnet" :: "client" :: "enable" :: key :: Nil =>
      repo.toKey(key).flatMap(repo.enableClient(_, v = true)).inject("done!")
    case "fishnet" :: "client" :: "disable" :: key :: Nil => disable(key).inject("done!")

  Bus.sub[lila.core.mod.MarkCheater]:
    case lila.core.mod.MarkCheater(userId, true) => disable(userId.value)
  Bus.sub[lila.core.mod.MarkBooster]:
    case lila.core.mod.MarkBooster(userId, true) => disable(userId.value)
  Bus.sub[lila.core.mod.Shadowban]:
    case lila.core.mod.Shadowban(userId, true) => disable(userId.value)

  Bus.sub[lila.core.fishnet.Bus]:
    case lila.core.fishnet.Bus.GameRequest(id) =>
      analyser(id, Work.Sender(userId = UserId.lichess, ip = none, mod = false, system = true))
    case req: lila.core.fishnet.Bus.StudyChapterRequest => analyser.study(req)
    case req: lila.core.fishnet.Bus.StudyChapterDelete => analysisRepo.removeChapters(req.chapterIds)
    case req: lila.core.fishnet.Bus.StudyChapterOrphan => analysisRepo.setOrphans(req.chapterIds)

  /* chessmen: Chess Intelligence opponents in Quick Pairing (TASK #011 phase 2): their moves come from a local
   * Stockfish pool and Chess Intelligence on tbase, never from fishnet. Config block chessmen.ai-fallback, off
   * unless enabled = true; the stockfish path must be set. lila-fork/docs/CHESS_INTELLIGENCE.md section 10. */
  private val aiConf = appConfig.getOptional[Configuration]("chessmen.ai-fallback") | Configuration.empty
  private def aiInt(k: String, d: Int) = aiConf.getOptional[Int](k) | d
  // the CI decision log (TASK #022 phase 0, lila-fork/docs/CI_OBSERVABILITY.md): off unless decision-log.enabled
  private val ciLogConf = aiConf.getOptional[Configuration]("decision-log") | Configuration.empty
  private lazy val chessmenCiLog = ChessmenCiLog(
    db(CollName("chessmen_ci_move")),
    db(CollName("chessmen_ci_game")),
    db(CollName("chessmen_ci_config")),
    db(CollName("chessmen_ci_meta")),
    enabled = ciLogConf.getOptional[Boolean]("enabled") | false,
    retentionDays = (ciLogConf.getOptional[Int]("retention-days") | 180).atLeast(1),
    maxPending = (ciLogConf.getOptional[Int]("max-pending") | 256).atLeast(1)
  )
  // the per-game AI persona (TASK #024 phase 2, lila-fork/docs/CHESS_INTELLIGENCE.md): off unless persona.enabled
  private val personaConf = aiConf.getOptional[Configuration]("persona") | Configuration.empty
  private lazy val chessmenCiPersona = ChessmenCiPersona(db(CollName("chessmen_ci_persona")))
  val chessmenAi: Option[ChessmenAiPlayer] =
    for
      binary <- aiConf.getOptional[String]("stockfish").filter(_.nonEmpty)
      ci <- appConfig.getOptional[String]("chessmen.practice-api").filter(_.startsWith("https://"))
    yield
      val pool = ChessmenEnginePool(
        binary,
        processes = aiInt("processes", 2),
        hashMb = aiInt("hash-mb", 16),
        queueSize = aiInt("queue", 16),
        nice = aiInt("nice", 5)
      )
      val direct =
        for
          url <- appConfig.getOptional[String]("chessmen.practice-api-direct").filter(_.startsWith("http"))
          host <- appConfig.getOptional[String]("chessmen.practice-api-host").filter(_.nonEmpty)
        yield url.replace("/chessmen.ashx", "/ci.ashx") -> host.some
      // chessmen: an isolated dev tbase (TASK #027) replaces every other CI endpoint, no public fallback
      val ciOnly =
        for
          url <- aiConf.getOptional[String]("ci-direct").filter(_.startsWith("http"))
          host = aiConf.getOptional[String]("ci-host").filter(_.nonEmpty)
        yield url -> host
      ChessmenAiPlayer(
        pool,
        ws,
        uciMemo,
        ciOnly.fold(direct.toList :+ (ci.replace("/chessmen.ashx", "/ci.ashx") -> none))(List(_)),
        maxGames = aiInt("max-games", 20),
        multiPv = aiInt("multipv", 10),
        searchMs = Map(
          "bullet" -> aiInt("search-ms.bullet", 100),
          "blitz" -> aiInt("search-ms.blitz", 200),
          "rapid" -> aiInt("search-ms.rapid", 300),
          "classical" -> aiInt("search-ms.classical", 300)
        ),
        attempts = aiInt("attempts", 4),
        diagnostics = aiConf.getOptional[Boolean]("diagnostics") | false,
        ciLog = chessmenCiLog,
        personas = chessmenCiPersona,
        lilaEnv = appConfig.getOptional[String]("chessmen.env").map(_.trim.toLowerCase).filter(_.nonEmpty) | "prod",
        // chessmen: CM-P052, a tbase premove the line already approved is played without a search (off unless configured)
        premoveFast = aiConf.getOptional[Boolean]("premove-fast") | false
      )

  locally:
    import lila.core.chessmenAi as cai
    def window(k: String, d: (Int, Int)) =
      aiConf.getOptional[Seq[Int]](s"window.$k") match
        case Some(Seq(lo, hi)) if lo >= 0 && hi >= lo => lo -> hi
        case _ => d
    val defaults = cai.Settings()
    cai.setSettings(
      cai.Settings(
        enabled = chessmenAi.isDefined && (aiConf.getOptional[Boolean]("enabled") | false),
        notice = aiConf.getOptional[Boolean]("notice") | false,
        reveal = aiConf.getOptional[Boolean]("reveal") | false,
        defense = aiConf.getOptional[Boolean]("defense") | false,
        windows = defaults.windows.map((k, d) => k -> window(k, d)),
        bands = aiConf.getOptional[Seq[Int]]("bands").filter(_.size == 4).fold(defaults.bands)(_.toVector),
        guestProfile = aiInt("guest-profile", defaults.guestProfile).atLeast(1).atMost(5),
        personalityWeights = aiConf
          .getOptional[Seq[Double]]("personality-weights")
          .filter(w => w.size == 5 && w.forall(_ >= 0) && w.sum > 0)
          .fold(defaults.personalityWeights)(_.toVector)
      )
    )
    // TASK #024 phase 2: persona records and the ci block. playing-mix: per strength profile (1-5) a list of
    // "key@version:weight"; a profile without one plays balanced@1 (the only playing personality in phase 2)
    val idRx = "^[a-z][A-Za-z0-9]{0,31}@[1-9][0-9]{0,3}$".r
    val mix: Map[Int, Vector[(String, Double)]] =
      (1 to 5).toList.flatMap { prof =>
        personaConf
          .getOptional[Seq[String]](s"playing-mix.$prof")
          .map(_.toVector.flatMap { e =>
            e.split(':') match
              case Array(id, w) if idRx.matches(id) => w.toDoubleOption.filter(_ >= 0).map(id -> _)
              case _ => None
          })
          .filter(_.nonEmpty)
          .map(prof -> _)
      }.toMap
    cai.setPersonaSettings(
      cai.PersonaSettings(
        enabled = chessmenAi.isDefined && (personaConf.getOptional[Boolean]("enabled") | false),
        sendCi = personaConf.getOptional[Boolean]("send-ci") | true,
        maxEvalHistory = (personaConf.getOptional[Int]("max-eval-history") | 80).atLeast(0).atMost(400),
        openingPlies = (personaConf.getOptional[Int]("opening-plies") | 80).atLeast(0).atMost(400),
        logRating = personaConf.getOptional[Boolean]("log-rating") | false, // CM-P003
        playingMix = mix
      )
    )
    if cai.personaSettings.enabled then cai.setPersonaStore(chessmenCiPersona)
    // TASK #035: a temporary event strength (chessmen.ai-fallback.event { prefix, from, to }, ISO-8601 UTC); the
    // window decides, so the event starts and ends without a restart. Off unless all three are valid.
    val eventConf = aiConf.getOptional[Configuration]("event") | Configuration.empty
    def instant(k: String) =
      eventConf.getOptional[String](k).flatMap(v => scala.util.Try(java.time.Instant.parse(v.trim)).toOption)
    cai.setEvent:
      for
        prefix <- eventConf.getOptional[String]("prefix").map(_.trim).filter("^[a-z][a-z0-9]{0,15}-$".r.matches)
        from <- instant("from")
        to <- instant("to")
        if to.isAfter(from) && cai.personaSettings.enabled
      yield cai.Event(prefix, from, to)
    cai.event.foreach(e => lila.log("chessmenAi").info(s"AI event strength: $e"))
    // CM-P006: the member strength ladder (chessmen.ai-fallback.ladder { enabled, offset, targets, settled-deviation })
    val ladderConf = aiConf.getOptional[Configuration]("ladder") | Configuration.empty
    cai.setLadder:
      cai.Ladder(
        enabled = cai.personaSettings.enabled && (ladderConf.getOptional[Boolean]("enabled") | false),
        offset = (ladderConf.getOptional[Int]("offset") | 150).atLeast(0).atMost(600),
        targets = ladderConf
          .getOptional[Seq[Int]]("targets")
          .map(_.toVector)
          .filter(t => t.nonEmpty && t.sizeIs <= 9)
          .getOrElse(cai.Ladder.defaultTargets),
        settledDeviation = (ladderConf.getOptional[Int]("settled-deviation") | 100).toDouble
      )
    if cai.ladder.enabled then lila.log("chessmenAi").info(s"AI strength ladder: ${cai.ladder}")
    // chessmen: M-140, rating steps (chessmen.ai-fallback.steps { enabled, from, to, offset, levels = [{ key, target }],
    // relief-below, settled-deviation }); a key must be a tbase profile key
    val stepsConf = aiConf.getOptional[Configuration]("steps") | Configuration.empty
    val keyOk = "^[a-z][a-z0-9-]{1,63}$".r
    val stepLevels = stepsConf
      .getOptional[Seq[Configuration]]("levels")
      .getOrElse(Nil)
      .flatMap: c =>
        for
          k <- c.getOptional[String]("key").map(_.trim).filter(keyOk.matches)
          t <- c.getOptional[Int]("target")
        yield k -> t
      .toVector
    cai.setSteps:
      cai.Steps(
        enabled = cai.personaSettings.enabled && (stepsConf.getOptional[Boolean]("enabled") | false) && stepLevels.nonEmpty,
        from = stepsConf.getOptional[Int]("from") | 0,
        to = stepsConf.getOptional[Int]("to") | 0,
        offset = (stepsConf.getOptional[Int]("offset") | 120).atLeast(0).atMost(600),
        levels = stepLevels,
        reliefBelow = stepsConf.getOptional[String]("relief-below").map(_.trim).filter(keyOk.matches),
        settledDeviation = (stepsConf.getOptional[Int]("settled-deviation") | 100).toDouble
      )
    if cai.steps.enabled then lila.log("chessmenAi").info(s"AI rating steps: ${cai.steps}")
    // CM-P011: relief after a losing streak (chessmen.ai-fallback.relief { enabled, losses, window-hours, steps, min-plies })
    val reliefConf = aiConf.getOptional[Configuration]("relief") | Configuration.empty
    cai.setRelief:
      cai.Relief(
        enabled = cai.personaSettings.enabled && (reliefConf.getOptional[Boolean]("enabled") | false),
        losses = (reliefConf.getOptional[Int]("losses") | 2).atLeast(1).atMost(10),
        windowHours = (reliefConf.getOptional[Int]("window-hours") | 24).atLeast(1).atMost(168),
        steps = (reliefConf.getOptional[Int]("steps") | 1).atLeast(1).atMost(6),
        minPlies = (reliefConf.getOptional[Int]("min-plies") | 4).atLeast(0)
      )
    if cai.relief.enabled then lila.log("chessmenAi").info(s"AI relief on: ${cai.relief}")
    // chessmen: CM-P039, planted chances (chessmen.ai-fallback.chance { enabled, relief-from, max-rounds })
    val chanceConf = aiConf.getOptional[Configuration]("chance") | Configuration.empty
    cai.setChance:
      cai.Chance(
        enabled = cai.personaSettings.enabled && (chanceConf.getOptional[Boolean]("enabled") | false),
        reliefFrom = (chanceConf.getOptional[Int]("relief-from") | 2000).atLeast(0),
        maxRounds = (chanceConf.getOptional[Int]("max-rounds") | 3).atLeast(1).atMost(4),
        // CM-P051: only these members get chances (empty: everyone)
        testers = (chanceConf.getOptional[Seq[String]]("testers") | Nil).map(_.trim.toLowerCase).filter(_.nonEmpty).toSet
      )
    if cai.chance.enabled then lila.log("chessmenAi").info(s"AI chances on: ${cai.chance}")
    // chessmen: M-184, the welcome AI for a guest's first games (chessmen.ai-fallback.welcome { enabled, second-rate,
    // normal-from, chances }); the live switches ai.welcome.* from the chess.men site replace these values
    val welcomeConf = aiConf.getOptional[Configuration]("welcome") | Configuration.empty
    cai.setWelcome:
      cai.Welcome(
        enabled = welcomeConf.getOptional[Boolean]("enabled") | false,
        secondRate = (welcomeConf.getOptional[Double]("second-rate") | 0.75).atLeast(0.3).atMost(1.0),
        normalFrom = (welcomeConf.getOptional[Int]("normal-from") | 3).atLeast(1).atMost(10),
        chances = welcomeConf.getOptional[Boolean]("chances") | true // M-189
      )
    cai.setWelcomeCounter: key =>
      import lila.db.dsl.*
      import reactivemongo.api.bson.{ BSONDateTime, BSONDocument }
      val now = System.currentTimeMillis
      val fresh = now - 30L * 24 * 3600 * 1000 // a guest unseen for 30 days starts again (the TTL index forgets them)
      val coll = db(CollName("chessmen_welcome"))
      coll
        .findAndUpdateSimplified[Bdoc](
          selector = BSONDocument("_id" -> key),
          update = BSONDocument("$inc" -> BSONDocument("n" -> 1), "$set" -> BSONDocument("at" -> BSONDateTime(now))),
          fetchNewObject = false,
          upsert = true
        )
        .flatMap:
          case Some(old) if old.getAsOpt[BSONDateTime]("at").exists(_.value >= fresh) =>
            fuccess((old.int("n") | 0) + 1)
          case Some(_) =>
            coll.update.one(BSONDocument("_id" -> key), BSONDocument("$set" -> BSONDocument("n" -> 1))).inject(1)
          case None => fuccess(1)
    if cai.welcome.enabled then lila.log("chessmenAi").info(s"AI welcome on: ${cai.welcome}")
    // chessmen: M-191, easier games per member (the chess.men site decides) and the time-loss rule
    // (chessmen.ai-fallback.style { enabled, timewin-cp }); the live switches ai.style.enabled and ai.timewin.cp replace them
    val styleConf = aiConf.getOptional[Configuration]("style") | Configuration.empty
    cai.setStyle:
      cai.Style(
        enabled = styleConf.getOptional[Boolean]("enabled") | false,
        timeWinCp = (styleConf.getOptional[Int]("timewin-cp") | 0).atLeast(0).atMost(2000)
      )
    // CM-P021: the master level (chessmen.ai-fallback.master { enabled, from, testers, multipv, nodes {..}, search-ms {..},
    // clock-divisor, min-search-ms }); off unless configured, needs persona records
    val masterConf = aiConf.getOptional[Configuration]("master") | Configuration.empty
    val masterDefaults = cai.Master()
    cai.setMaster:
      cai.Master(
        enabled = cai.personaSettings.enabled && (masterConf.getOptional[Boolean]("enabled") | false),
        from = (masterConf.getOptional[Int]("from") | masterDefaults.from).atLeast(0),
        testers = (masterConf.getOptional[Seq[String]]("testers") | Nil).map(_.trim.toLowerCase).filter(_.nonEmpty).toSet,
        multiPv = (masterConf.getOptional[Int]("multipv") | masterDefaults.multiPv).atLeast(1).atMost(10),
        nodes = masterDefaults.nodes.map: (k, d) =>
          k -> (masterConf.getOptional[Int](s"nodes.$k") | d).atLeast(10000).atMost(20000000),
        searchMs = masterDefaults.searchMs.map: (k, d) =>
          k -> (masterConf.getOptional[Int](s"search-ms.$k") | d).atLeast(50).atMost(10000),
        clockDivisor = (masterConf.getOptional[Int]("clock-divisor") | masterDefaults.clockDivisor).atLeast(5),
        minSearchMs = (masterConf.getOptional[Int]("min-search-ms") | masterDefaults.minSearchMs).atLeast(20),
        aiRatingExcluded =
          (masterConf.getOptional[Seq[String]]("ai-rating-excluded") | Nil).map(_.trim.toLowerCase).filter(_.nonEmpty).toSet,
        mix = (masterConf.getOptional[Double]("mix") | 1.0).atLeast(0.0).atMost(1.0) // chessmen: M-146
      )
    if cai.master.enabled then lila.log("chessmenAi").info(s"AI master level on: ${cai.master}")
    // CM-P028: the characters (chessmen.ai-fallback.character.<id> { enabled, testers, strengths }); off unless
    // configured. CM-P040b: every <id> in the config is a character (no fixed list in code)
    val charConf = aiConf.getOptional[Configuration]("character") | Configuration.empty
    cai.setCharacters:
      charConf.subKeys.toList.sorted
        .filter: id =>
          cai.Character.validId(id) || { lila.log("chessmenAi").warn(s"AI character id ignored: $id"); false }
        .map: id =>
          val c = charConf.getOptional[Configuration](id) | Configuration.empty
          val sc = c.getOptional[Configuration]("strengths") | Configuration.empty
          val configured =
            cai.Character.speeds.flatMap(s => sc.getOptional[Int](s).filter(r => r >= 100 && r <= 3500).map(s -> _)).toMap
          cai.Character(
            id = id,
            enabled = cai.personaSettings.enabled && (c.getOptional[Boolean]("enabled") | false),
            testers = (c.getOptional[Seq[String]]("testers") | Nil).map(_.trim.toLowerCase).filter(_.nonEmpty).toSet,
            strengths =
              if configured.nonEmpty then configured else cai.Character.defaultStrengths.getOrElse(id, Map.empty)
          )
    cai.characters.values.filter(_.enabled).foreach(c => lila.log("chessmenAi").info(s"AI character on: $c"))
    // CM-P047: roaming characters in Quick Pairing and substitution (chessmen.character.roam); off unless configured
    val roamConf = appConfig.getOptional[Configuration]("chessmen.character.roam") | Configuration.empty
    val roamDefaults = cai.Roam()
    val selfConf = roamConf.getOptional[Configuration]("self") | Configuration.empty
    cai.setRoam(
      cai.Roam(
        enabled = cai.personaSettings.enabled && (roamConf.getOptional[Boolean]("enabled") | false),
        share = (roamConf.getOptional[Double]("share") | roamDefaults.share).atLeast(0d).atMost(1d),
        window = (roamConf.getOptional[Int]("window") | roamDefaults.window).atLeast(1).atMost(100),
        range = (roamConf.getOptional[Int]("range") | roamDefaults.range).atLeast(0).atMost(1000),
        characters = (roamConf.getOptional[Seq[String]]("characters") | Nil).map(_.trim).filter(cai.Character.validId).toList,
        // id -> the member numbers of the real person behind it ("9990000103" or ["9990000103", ...])
        self = selfConf.subKeys.toList.map: id =>
          val v = selfConf.underlying.getValue(id).unwrapped
          val numbers = v match
            case l: java.util.List[?] => l.toArray.toList.map(_.toString)
            case x => List(x.toString)
          id -> numbers.map(_.trim.toLowerCase).filter(_.nonEmpty).toSet
        .toMap
      )
    )
    if cai.roam.enabled then lila.log("chessmenAi").info(s"AI character roaming on: ${cai.roam}")
    chessmenAi.foreach(p => cai.setCapacity(() => p.capacity()))
    // AI Player substitution for abandoned Quick Pairing games (TASK #020 phase 1); off unless configured
    val subConf = appConfig.getOptional[Configuration]("chessmen.ai-substitution") | Configuration.empty
    val subDefaults = cai.Substitution()
    cai.setSubstitution(
      cai.Substitution(
        enabled = chessmenAi.isDefined && (subConf.getOptional[Boolean]("enabled") | false),
        graceSeconds = subDefaults.graceSeconds.map: (k, d) =>
          k -> (subConf.getOptional[Int](s"grace.$k") | d).atLeast(5).atMost(600),
        minPlies = (subConf.getOptional[Int]("min-plies") | subDefaults.minPlies).atLeast(2)
      )
    )
    if cai.substitution.enabled then lila.log("chessmenAi").info(s"AI substitution on: ${cai.substitution}")
    if cai.settings.enabled then lila.log("chessmenAi").info(s"AI fallback on: ${cai.settings}")

  Bus.sub[lila.core.fishnet.FishnetMoveRequest]: req =>
    // chessmen: Chess Intelligence opponents never go to fishnet
    if lila.core.chessmenAi.isCi(req.game.aiLevel) then chessmenAi.foreach(_(req.game))
    else player(req.game)

  Bus.sub[lila.core.game.FinishGame]: fin =>
    chessmenAi.foreach(_.finished(fin.game))
