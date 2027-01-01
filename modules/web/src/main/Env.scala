package lila.web

import com.softwaremill.macwire.*
import play.api.Configuration
import play.api.libs.ws.StandaloneWSClient

import lila.common.config.given
import lila.core.config.CollName
import lila.core.data.Strings
import lila.memo.SettingStore.Strings.given

@Module
final class Env(
    appConfig: Configuration,
    cacheApi: lila.memo.CacheApi,
    settingStore: lila.memo.SettingStore.Builder,
    ws: StandaloneWSClient,
    net: lila.core.config.NetConfig,
    getFile: lila.common.config.GetRelativeFile,
    db: lila.db.Db // chessmen: guest memory (TASK #026 phase 2B)
)(using mode: play.api.Mode, scheduler: Scheduler)(using Executor):

  val config = WebConfig.loadFrom(appConfig)
  Chessmen.load(appConfig) // chessmen: hidden features
  export config.pagerDuty as pagerDutyConfig
  export net.baseUrl

  val analyseEndpoints = WebConfig.analyseEndpoints(appConfig)
  lazy val lilaVersion = WebConfig.LilaVersion.read(appConfig)

  val manifest = wire[AssetManifest]

  val referrerRedirect = wire[ReferrerRedirect]

  val github = wire[GitHub]

  val static = wire[StaticContent]

  // chessmen: practice positions from the chess.men practice API (config chessmen.practice-api, https only)
  // chessmen.practice-api-direct + practice-api-host: the same API on the local network (no Cloudflare), tried first
  val chessmenPractice = ChessmenPracticeApi(
    ws,
    appConfig.getOptional[String]("chessmen.practice-api").filter(_.startsWith("https://")),
    for
      url <- appConfig.getOptional[String]("chessmen.practice-api-direct").filter(_.startsWith("http"))
      host <- appConfig.getOptional[String]("chessmen.practice-api-host").filter(_.nonEmpty)
    yield url -> host,
    // chessmen.practice-collections (TASK #018): curated collections on the home card, e.g. "sam-loyd"; dev only
    appConfig
      .getOptional[String]("chessmen.practice-collections")
      .toList
      .flatMap(_.split(',').toList.map(_.trim.toLowerCase).filter(_.matches("[a-z0-9-]{1,50}")))
  )

  // chessmen: CM-P037, the result of a coach's assignment game to the chess.men site (chessmen.site-url; optional
  // chessmen.site-direct + site-direct-host: the same site on the local network, tried first)
  val chessmenAssignmentReport = ChessmenAssignmentReport(
    ws,
    for
      url <- appConfig.getOptional[String]("chessmen.site-direct").filter(_.startsWith("http"))
      host <- appConfig.getOptional[String]("chessmen.site-direct-host").filter(_.nonEmpty)
    yield url -> host
  )

  // chessmen: M-291, Study on Play asks the chess.men site who is a coach's student, assistant coach or admin
  val chessmenStudyAccess = ChessmenStudyAccess(
    ws,
    for
      url <- appConfig.getOptional[String]("chessmen.site-direct").filter(_.startsWith("http"))
      host <- appConfig.getOptional[String]("chessmen.site-direct-host").filter(_.nonEmpty)
    yield url -> host,
    cacheApi
  )
  lila.core.chessmenStudy.setFetch(chessmenStudyAccess.of)

  // chessmen: M-351, My games asks the chess.men site for the player's own titles, reviewed games and game limit
  val chessmenMyGamesInfo = ChessmenMyGamesInfo(
    ws,
    for
      url <- appConfig.getOptional[String]("chessmen.site-direct").filter(_.startsWith("http"))
      host <- appConfig.getOptional[String]("chessmen.site-direct-host").filter(_.nonEmpty)
    yield url -> host
  )

  // chessmen: M-389, "may this player have another puzzle or endgame today?" (the chess.men site decides)
  val chessmenAllow = ChessmenAllow(
    ws,
    for
      url <- appConfig.getOptional[String]("chessmen.site-direct").filter(_.startsWith("http"))
      host <- appConfig.getOptional[String]("chessmen.site-direct-host").filter(_.nonEmpty)
    yield url -> host
  )

  // chessmen: CM-P054, playground settings from the chess.men site (tester lists), 60 s cache, last known values in
  // the database; chessmen.settings { enabled, override, key-id, private-key, refresh }
  val chessmenSettings = ChessmenSettings(
    ws,
    db(CollName("chessmen_setting_cache")),
    ChessmenSettings.Config(
      enabled = appConfig.getOptional[Boolean]("chessmen.settings.enabled").getOrElse(false),
      overrideConfig = appConfig.getOptional[Boolean]("chessmen.settings.override").getOrElse(false),
      keyId = appConfig.getOptional[String]("chessmen.settings.key-id"),
      privateKey = appConfig.getOptional[String]("chessmen.settings.private-key"),
      refresh = appConfig
        .getOptional[Int]("chessmen.settings.refresh-seconds")
        .getOrElse(60)
        .atLeast(15)
        .atMost(600)
        .seconds
    ),
    for
      url <- appConfig.getOptional[String]("chessmen.site-direct").filter(_.startsWith("http"))
      host <- appConfig.getOptional[String]("chessmen.site-direct-host").filter(_.nonEmpty)
    yield url -> host
  )

  // chessmen: anonymous visitor memory and the hidden guest estimate (TASK #026 phase 2B, dev only:
  // chessmen.guest.enabled; docs/GUEST_PERSONALIZATION.md)
  val chessmenGuest = ChessmenGuest(
    db(CollName("chessmen_guest")),
    db(CollName("chessmen_puzzle_attempt")),
    ChessmenGuest.Config(
      enabled = appConfig.getOptional[Boolean]("chessmen.guest.enabled").getOrElse(false),
      ratedCollections = appConfig
        .getOptional[String]("chessmen.guest.rated-collections")
        .getOrElse("first-mates")
        .split(',')
        .map(_.trim.toLowerCase)
        .filter(_.nonEmpty)
        .toSet,
      maxBand = appConfig.getOptional[Int]("chessmen.guest.max-band").getOrElse(3).atLeast(1).atMost(5),
      askConsent = appConfig.getOptional[Boolean]("chessmen.guest.ask-consent").getOrElse(true),
      secure = net.baseUrl.value.startsWith("https:")
    )
  )

  lazy val emailError = wire[EmailError]

  lazy val t3AuthMonitor = T3AuthMonitor()

  private lazy val influxEvent = InfluxEvent(
    ws = ws,
    endpoint = config.influxEventEndpoint,
    env = config.influxEventEnv
  )
  // chessmen: no start event to the upstream monitoring server unless switched on
  if mode.isProd && appConfig.getOptional[Boolean]("chessmen.start-event").getOrElse(false) then
    scheduler.scheduleOnce(5.seconds)(influxEvent.start())

  wire[PagerDuty]

  val lichobileAnnounceApi = wire[LichobileAnnounceApi]

  val playerCounter = wire[PlayerCounter]

  AnnounceApi.setupPeriodicUpdate()
  PrometheusReporter.setupPeriodicMonitor()

  object settings:
    import lila.core.data.UserIds
    import lila.memo.SettingStore.UserIds.given

    val noDelaySecret = settingStore[Strings](
      "noDelaySecrets",
      default = Strings(Nil),
      text = "Secret tokens that allows fetching ongoing games without the delay. Separated by commas.".some
    )
    val prizeTournamentMakers = settingStore[UserIds](
      "prizeTournamentMakers",
      default = UserIds(Nil),
      text =
        "User IDs who can make prize tournaments (arena & swiss) without a warning. Separated by commas.".some,
      perm = _.ManageTournament
    )
    val apiExplorerGamesPerSecond = settingStore[Int](
      "apiExplorerGamesPerSecond",
      default = 300,
      text = "Opening explorer games per second".some
    )

    def permissions = List(noDelaySecret, prizeTournamentMakers)

  val webSocketConfig = WebSocketConfig(
    mainDomains = settingStore[Strings](
      "socketMainDomains",
      default = Strings(appConfig.get("net.socket.domains")),
      text = "Main websocket domains".some
    ),
    altDomains = settingStore[Strings](
      "socketAltDomains",
      default = Strings(appConfig.get("net.socket.alts")),
      text = "Alternative websocket domains".some
    ),
    csps = settingStore[Strings](
      "socketCspDomains",
      default = Strings(appConfig.get("net.socket.csps")),
      text = "Websocket domains for Content Security Policy".some
    )
  )

  object lichobileDisables:
    import lila.core.i18n.{ I18nKey, Translate }

    val setting = settingStore[Strings](
      "lichobileDisables",
      default = Strings(List("anonPuzzle")),
      text = "Parts of the websites that are disabled for lichobile".some
    )
    def anonPuzzle(using Translate): Option[String] =
      Option.when(setting.get().value.contains("anonPuzzle")):
        I18nKey.msg.oldAppNoLongerSupportsPuzzles.txt("lichess.org/app")

  def mobileSettings = List(
    lichobileAnnounceApi.lichobileUpgrade,
    lichobileDisables.setting
  )
