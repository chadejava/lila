package controllers

import play.api.data.Form
import play.api.libs.json.*
import play.api.mvc.*
import scalalib.net.Bearer

import lila.app.{ *, given }
import lila.common.HTTPRequest
import lila.common.Json.given
import lila.core.email.UserStrOrEmail
import lila.core.id.SessionId
import lila.core.misc.AuthCustomUi
import lila.core.net.ValidReferrer
import lila.core.security.ClearPassword
import lila.memo.RateLimit
import lila.security.SecurityForm.{ MagicLink, PasswordReset }
import lila.security.{ EmailConfirm, FingerPrint, IsPwned, Signup }

final class Auth(env: Env, accountC: => Account) extends LilaController(env):

  import env.security.{ api, forms }
  def logger = lila.security.loggerAuth

  private given (using Context): Option[ValidReferrer] = env.web.referrerRedirect.fromReq

  private def referrerOr(default: => Call)(using referrer: Option[ValidReferrer]): String =
    referrer.fold(default.url)(_.value)

  def authenticateUser(
      u: UserModel,
      pwned: IsPwned,
      remember: Boolean,
      result: => Option[Result] = None
  )(using ctx: Context): Fu[Result] = {
    for
      sessionId <- api.saveAuthentication(u.id, ctx.mobileApiVersion, pwned)
      res <- negotiate(
        result | Redirect(referrerOr(routes.Lobby.home)),
        for
          povs <- env.round.proxyRepo.urgentGames(u)
          perfs <- ctx.pref.showRatings.optionFu(env.user.perfsRepo.perfsOf(u))
          _ <- env.msg.systemMsg.lichobileDeprecationMessage(u)
        yield Ok:
          env.user.jsonView.full(u, perfs, withProfile = true) ++ Json.obj(
            "nowPlaying" -> JsArray(povs.value.take(20).map(env.api.lobbyApi.nowPlaying)),
            "sessionId" -> sessionId
          )
      ).map(authenticateCookie(sessionId, remember))
    yield res
  }.recoverWith(authRecovery)

  private def authenticateAppealUser(
      u: UserModel,
      redirect: String => Result,
      url: Call = routes.Appeal.landing
  )(using
      ctx: Context
  ): Fu[Result] =
    api.appeal
      .saveAuthentication(u.id)
      .flatMap: sessionId =>
        authenticateCookie(sessionId, remember = false):
          redirect(url.url)
      .recoverWith(authRecovery)

  private def authenticateCookie(sessionId: SessionId, remember: Boolean)(
      result: Result
  )(using Req) =
    result.withCookies(
      env.security.lilaCookie.withSession(remember = remember) {
        _ + (api.sessionIdKey -> sessionId.value) - EmailConfirm.cookie.name
      }
    )

  private def authRecovery(using ctx: Context): PartialFunction[Throwable, Fu[Result]] =
    case lila.security.SecurityApi.MustConfirmEmail(_) =>
      if HTTPRequest.isXhr(ctx.req)
      then Ok(s"ok:${routes.Auth.checkYourEmail}")
      else BadRequest.async(accountC.renderCheckYourEmail)

  def login = Open(serveLogin)
  def loginLang = LangPage(routes.Auth.login)(serveLogin)

  private def serveLogin(using ctx: Context, referrer: Option[ValidReferrer]) = NoBot:
    env.security.lilaCookie.ensureAndGet: sid =>
      val switch = get("switch").orElse(get("as"))
      t3Counter(_.login.load(sid))
      referrer.ifTrue(ctx.isAuth).ifTrue(switch.isEmpty) match
        case Some(url) =>
          t3Counter(_.login.success)
          Redirect(url.value) // redirect immediately if already logged in
        case None =>
          val prefillUsername = UserStrOrEmail(~switch.filter(_ != "1"))
          val form = api.loginFormFilled(prefillUsername)
          // chessmen: sign-in with Google / Lichess / Chess.com (no passwords); the password form only with
          // ?password=1 (test accounts on dev) while the provider sign-in is being built
          val providerPage = lila.web.Chessmen.providerLoginPage && get("password").isEmpty
          // chessmen: one sign-in page for both sites, on the chess.men site. Its linked sign-in signs the
          // player in here too, and its /auth/to-play brings them back to the page they came from.
          val siteLogin = for
            site <- lila.web.Chessmen.siteUrl
            if providerPage && !ctx.isAuth && lila.web.ChessmenHandover.canReceive
          yield
            // a valid referrer is a full URL on this site: keep only its path and query
            val back = lila.web.ChessmenHandover.safeNext(referrer.map: r =>
              scala.util
                .Try(java.net.URI(r.value))
                .toOption
                .fold(r.value)(u => Option(u.getRawPath).getOrElse("/") + Option(u.getRawQuery).fold("")("?" + _)))
            def enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
            s"$site/login?next=${enc(s"/auth/to-play?next=${enc(back)}")}"
          siteLogin match
            case Some(url) => fuccess(Redirect(url))
            case None =>
              val page =
                if providerPage
                then lila.web.ui.ChessmenUi.loginPage(lila.web.Chessmen.raynoeLoginUrl.isDefined, get("error"))
                else views.auth.login(form)
              Ok.page(page)
                .map(_.withCanonical(routes.Auth.login))
                .map(env.security.lilaCookie.ensure)

  /* chessmen: sign-in with Google, Lichess or Chess.com through Raynoe (docs/LOGIN_DESIGN.md).
   * start: a random state, kept in a short-lived cookie of this browser, and off to Raynoe.
   * callback: Raynoe's signed pass must match that state; then the account named with the chess.men number
   * is found or created (no email, no password) and signed in. lila holds only Raynoe's public key. */
  def chessmenStart(provider: String) = Open:
    lila.web.Chessmen.raynoeLoginUrl match
      case Some(raynoe) if Set("google", "lichess", "chesscom")(provider) =>
        val state = lila.web.ChessmenLogin.newState
        // chessmen: only the site name goes to Raynoe; Raynoe looks up this site's return address itself
        val site = lila.web.Chessmen.raynoeSite.so(identity)
        val url = s"$raynoe/chessmen/login?provider=$provider&site=$site&state=$state"
        Redirect(url).withCookies(
          Cookie(
            lila.web.ChessmenLogin.stateCookie,
            state,
            maxAge = 1200.some, // Raynoe: a sign-in must come back within 20 minutes
            path = "/auth/chessmen",
            secure = env.net.baseUrl.value.startsWith("https"),
            httpOnly = true,
            sameSite = Cookie.SameSite.Lax.some
          )
        )
      case _ => Redirect(routes.Auth.login)

  def chessmenCallback = Open:
    val state = ctx.req.cookies.get(lila.web.ChessmenLogin.stateCookie).so(_.value)
    val done = DiscardingCookie(lila.web.ChessmenLogin.stateCookie, path = "/auth/chessmen")
    def back(error: String): Fu[Result] =
      fuccess(Redirect(s"${routes.Auth.login.url}?error=$error").discardingCookies(done))
    (get("error"), get("pass")) match
      case (Some(error), _) =>
        back(if Set("cancelled", "no-email")(error) then error else "provider")
      case (_, Some(pass)) if get("state").contains(state) =>
        lila.web.ChessmenLogin.check(pass, state) match
          case Left(why) =>
            lila.log("chessmen").warn(s"Provider sign-in refused: $why")
            back("provider")
          case Right((number, langHint)) =>
            val name = UserName(number)
            // chessmen: the language hint from the provider's country flag counts only for a new account;
            // after that the player's own choice in the language menu wins
            val lang = langHint.filter(code => lila.i18n.LangList.allChoices.exists(_._1 == code)).map(scalalib.model.LangTag(_))
            env.user.repo
              .byId(name.id)
              .flatMap:
                case Some(user) => fuccess(user.some -> false)
                // chessmen: a new account is marked for the analytics event sign_up_completed (TASK #015)
                case None => env.user.repo.createWithoutEmail(name, lang).map(_ -> true)
              .flatMap:
                case (Some(user), isNew) if user.enabled.yes =>
                  // chessmen: linked sign-in, once through the chess.men site (its hand-over, then its
                  // /auth/to-play brings the player back here), so the player is signed in there too
                  val home =
                    if lila.web.ChessmenHandover.canSend && lila.web.Chessmen.siteUrl.isDefined then
                      s"/auth/chessmen/to-site?next=${java.net.URLEncoder.encode("/auth/to-play?next=%2F", "UTF-8")}"
                    else routes.Lobby.home.url
                  authenticateUser(user, IsPwned.No, remember = true, Redirect(home).some)
                    .map(_.discardingCookies(done))
                    .map(lila.web.ChessmenAnalytics.markSignUp(isNew, ctx.req.host))
                case _ => back("provider")
      case _ => back("provider")

  /* chessmen: sign-in hand-over with the chess.men C# site (lila.web.ChessmenHandover).
   * In: the C# site sends a signed one-minute pass; the player arrives signed in with the same number.
   * A different player already signed in here stays signed in (no silent switch of accounts). */
  def chessmenHandover = Open:
    val next = lila.web.ChessmenHandover.safeNext(get("next"))
    get("pass") match
      case _ if ctx.isAuth => Redirect(next)
      case Some(pass) if lila.web.ChessmenHandover.canReceive =>
        lila.web.ChessmenHandover.check(pass) match
          case Left(why) =>
            lila.log("chessmen").warn(s"Sign-in hand-over refused: $why")
            Redirect(next)
          case Right(number) =>
            val name = UserName(number)
            env.user.repo
              .byId(name.id)
              .flatMap:
                case Some(user) => fuccess(user.some -> false)
                case None => env.user.repo.createWithoutEmail(name, none).map(_ -> true)
              .flatMap:
                case (Some(user), isNew) if user.enabled.yes =>
                  authenticateUser(user, IsPwned.No, remember = true, Redirect(next).some)
                    .map(lila.web.ChessmenAnalytics.markSignUp(isNew, ctx.req.host))
                case _ => Redirect(next)
      case _ => Redirect(next)

  /* Out: a link to the C# site. A signed-in player gets a pass, so they arrive signed in there too. */
  def chessmenToSite = Open:
    val next = lila.web.ChessmenHandover.safeNext(get("next"))
    lila.web.Chessmen.siteUrl match
      case None => Redirect(next)
      case Some(site) =>
        val pass = ctx.me.flatMap(me => lila.web.ChessmenHandover.make(me.username.value))
        pass match
          case Some(p) =>
            Redirect(s"$site/auth/handover?pass=$p&next=${java.net.URLEncoder.encode(next, "UTF-8")}")
              .withHeaders("Cache-Control" -> "no-store", "Referrer-Policy" -> "no-referrer")
          case None => Redirect(s"$site$next")

  def authenticate = OpenBody:
    NoCrawlers:
      Firewall:
        def redirectTo(url: String) = if HTTPRequest.isXhr(ctx.req) then Ok(s"ok:$url") else Redirect(url)
        val isRemember = api.rememberForm.bindFromRequest().value | true
        val isLichobile = HTTPRequest.isLichobile
        if isLichobile && !env.security.lichobileLogin.get() then
          BadRequest(Json.obj("global" -> List("Please use our new mobile app! lichess.org/app")))
        else
          bindForm(api.loginForm)(
            err =>
              negotiate(
                Unauthorized.page(views.auth.login(err, isRemember)),
                Unauthorized(doubleJsonFormErrorBody(err))
              ),
            loginData =>
              val turnstileResult = fuccess(isLichobile) >>|
                env.security.turnstileCookie.test(loginData) >>|
                env.security.turnstile.verify()
              turnstileResult.flatMap:
                if _ then
                  env.security.passwordLimit.login(loginData, rateLimited): chargeLimiters =>
                    env.security.pwned
                      .isPwned(loginData.password)
                      .flatMap: pwned =>
                        if pwned.yes then chargeLimiters()
                        api.loadLoginForm(loginData.username, pwned).flatMap {
                          _.bindFromRequest()
                            .fold(
                              err =>
                                chargeLimiters()
                                negotiate(
                                  lila.security.LoginCandidate.totpError(err) match
                                    case None =>
                                      t3Counter(_.login.fail("credentials", err.some))
                                      Unauthorized.page(views.auth.login(err, isRemember))
                                    case Some(err) =>
                                      t3Counter(_.login.fail("2fa"))
                                      for cookie <- env.security.turnstileCookie.create(loginData)
                                      yield Ok(err).withCookies(cookie),
                                  Unauthorized(doubleJsonFormErrorBody(err))
                                )
                              ,
                              _.toOption match
                                case None => InternalServerError("Authentication error")
                                case Some(u) if u.enabled.no =>
                                  t3Counter(_.login.fail("closed"))
                                  negotiate(
                                    env.mod.logApi.closedByTeacher(u).flatMap {
                                      if _ then
                                        authenticateAppealUser(u, redirectTo, routes.Appeal.closedByTeacher)
                                      else
                                        env.mod.logApi.closedByMod(u).flatMap {
                                          if _ then authenticateAppealUser(u, redirectTo)
                                          else redirectTo(routes.Account.reopen.url)
                                        }
                                    },
                                    Unauthorized(jsonError("This account is closed."))
                                  )
                                case Some(u) =>
                                  t3Counter(_.login.success)
                                  env.user.repo.email(u.id).foreach(_.foreach(garbageCollect(u)))
                                  val ref = referrerOr(routes.Lobby.home)
                                  authenticateUser(u, pwned, isRemember, redirectTo(ref).some)
                            )
                        }
                else
                  t3Counter(_.login.fail("turnstile"))
                  BadRequest.page:
                    views.auth
                      .login(
                        api.loginForm.fill(loginData).withGlobalError("Session timed out, please try again"),
                        isRemember
                      )
          )

  private def t3Counter(counter: lila.web.T3AuthMonitor => String => Unit)(using Option[ValidReferrer]) =
    simpleSignup.map(_.client.clientId.value).foreach(counter(env.web.t3AuthMonitor))

  def clasLogin = OpenBody:
    Firewall:
      val failRedir = Redirect(routes.Clas.index).flashFailure("Invalid or expired login code")
      bindForm(lila.clas.ClasForm.login)(
        _ => failRedir,
        code =>
          for
            found <- env.clas.login.login(code)
            res <- found.fold(failRedir.toFuccess): (user, clsId) =>
              val redir = Redirect(routes.Clas.show(clsId)).flashSuccess:
                lila.core.i18n.I18nKey.emails.welcome_subject.txt(user.username)
              authenticateUser(user, IsPwned.No, false, redir.some)
          yield res
      )

  def logout = Open:
    val sid = env.security.api.reqSessionId(ctx.req)
    // chessmen: signed out here, signed out on the chess.men site too (sign-out pass, ChessmenHandover);
    // an admin who impersonates signs out as themselves, and the impersonation ends
    ctx.impersonatedBy.foreach(env.mod.impersonate.stop)
    val alsoSite = for
      number <- ctx.impersonatedBy.map(_.value).orElse(ctx.me.map(_.username.value))
      site <- lila.web.Chessmen.siteUrl
      pass <- lila.web.ChessmenHandover.make(number, Some("signout"))
    yield s"$site/auth/signout?pass=$pass"
    for
      _ <- sid.so(env.security.store.delete)
      _ <- sid.so(env.push.browserSub.unsubscribeBySession)
      res <- negotiate(alsoSite.fold(Redirect(routes.Auth.login))(Redirect(_)), jsonOkResult)
    yield res.withCookies(env.security.lilaCookie.newSession)

  /* chessmen: the chess.men site signed this player out and sends a sign-out pass: sign out the same player
   * here too (never anyone else), then back to the chess.men site's home (a fixed address, never from the link). */
  def chessmenSignout = Open:
    val home = lila.web.Chessmen.siteUrl.fold("/")(_ + "/")
    val number = get("pass").flatMap(p => lila.web.ChessmenHandover.check(p, Some("signout")).toOption)
    // the signed-in player, or the admin behind an impersonation (which then ends)
    val isAdmin = number.exists(n => ctx.impersonatedBy.exists(_.value == UserName(n).id.value))
    if number.isDefined && (ctx.me.exists(_.username.value == number.get) || isAdmin) then
      if isAdmin then ctx.impersonatedBy.foreach(env.mod.impersonate.stop)
      val sid = env.security.api.reqSessionId(ctx.req)
      for
        _ <- sid.so(env.security.store.delete)
        _ <- sid.so(env.push.browserSub.unsubscribeBySession)
      yield Redirect(home).withCookies(env.security.lilaCookie.newSession)
    else Redirect(home)

  /* chessmen: impersonation started on the chess.men site by an admin (pass "impersonate", n = admin, t = player).
   * The admin must be signed in here as themselves (or already impersonating) and hold lila's Impersonate
   * permission: the pass alone never lets anyone impersonate. Then back to the chess.men site (fixed address). */
  def chessmenImpersonate = Open:
    val home = lila.web.Chessmen.siteUrl.fold("/")(_ + "/")
    get("pass").map(lila.web.ChessmenHandover.checkImpersonate) match
      case Some(Right((admin, target))) =>
        val realId = ctx.impersonatedBy.map(_.value).orElse(ctx.me.map(_.userId.value))
        if !realId.contains(UserName(admin).id.value) then
          lila.log("chessmen").warn(s"Impersonation refused: $admin is not the one signed in here")
          fuccess(Redirect(home))
        else
          for
            adminUser <- env.user.repo.byId(UserName(admin).id)
            targetUser <- env.user.repo.byId(UserName(target).id).flatMap:
              case Some(u) => fuccess(u.some)
              case None => env.user.repo.createWithoutEmail(UserName(target), none)
          yield (adminUser, targetUser) match
            case (Some(a), Some(t)) if lila.mod.canImpersonate(t.id)(using Me(a)) =>
              env.mod.impersonate.start(Me(a).modId, t)
              Redirect(home)
            case _ =>
              lila.log("chessmen").warn(s"Impersonation refused: $admin has no Impersonate permission here")
              Redirect(home)
      case Some(Left(why)) =>
        lila.log("chessmen").warn(s"Impersonation pass refused: $why")
        fuccess(Redirect(home))
      case None => fuccess(Redirect(home))

  /* chessmen: the chess.men site stopped impersonating: stop here too, only for that admin. */
  def chessmenImpersonateStop = Open:
    val back = lila.web.Chessmen.siteUrl.fold("/")(_ + "/admin/impersonate?done=stopped")
    val admin = get("pass").flatMap(p => lila.web.ChessmenHandover.check(p, Some("impersonate-stop")).toOption)
    admin.foreach: a =>
      ctx.impersonatedBy.filter(_.value == UserName(a).id.value).foreach(env.mod.impersonate.stop)
    Redirect(back)

  // mobile app BC logout with GET
  def logoutGet = Auth { ctx ?=> _ ?=>
    negotiate(
      html = Ok.page(views.auth.logout),
      json = ctx.req.session.get(api.sessionIdKey).map(SessionId.apply).so(env.security.store.delete) >>
        jsonOkResult.withCookies(env.security.lilaCookie.newSession)
    )
  }

  // chessmen: no sign-up form when signing in with Google / Lichess / Chess.com (accounts come from Raynoe)
  def signup = Open:
    if lila.web.Chessmen.providerLoginPage then Redirect(routes.Auth.login) else serveSignup
  def signupLang = LangPage(routes.Auth.signup)(serveSignup)

  private def serveSignup(using Context) = NoTor:
    env.security.lilaCookie.ensureAndGet: sid =>
      t3Counter(_.signup.load(sid))
      val form = forms.signup.full(simpleSignup)
      Ok.page(views.auth.signup(form.form, form.simple))

  private def simpleSignup(using ref: Option[ValidReferrer]) =
    ref.flatMap(env.oAuth.signedClients.simpleSignupFrom)

  private given (using ref: Option[ValidReferrer]): Option[AuthCustomUi] =
    simpleSignup.flatMap(_.client.design)

  private def authLog(user: UserName, email: Option[EmailAddress], msg: String)(using ctx: Context) =
    for proxy <- env.security.ip2proxy.ofReq(ctx.req)
    do logger.info(s"$proxy $user ${email.fold("-")(_.value)} $msg")

  def signupPost = OpenBody:
    // chessmen: accounts are created only through Raynoe when the provider sign-in is on
    if lila.web.Chessmen.providerLoginPage then fuccess(Redirect(routes.Auth.login))
    else NoTor:
      Firewall:
        WithProxy: _ ?=>
          if HTTPRequest.isLichobile
          then
            BadRequest:
              jsonError:
                Json.obj("username" -> List("Please use our new mobile app! https://lichess.org/app"))
          else
            limit.enumeration.signup(rateLimited):
              import Signup.Result.*
              env.security.signup
                .website(ctx.blind, simpleSignup)
                .flatMap:
                  case RateLimited | ForbiddenNetwork | SimpleSignupDuplicate =>
                    t3Counter(_.signup.fail("rateLimit"))
                    rateLimited
                  case TurnstileFail =>
                    t3Counter(_.signup.fail("turnstile"))
                    val f = forms.signup.full(simpleSignup)
                    val form = f.form.withGlobalError("Invalid captcha")
                    BadRequest.page(views.auth.signup(form, f.simple))
                  case FormInvalid(err) =>
                    t3Counter(_.signup.fail("form", err.some))
                    val f = forms.signup.full(simpleSignup)
                    BadRequest.page(views.auth.signup(err, f.simple))
                  case ConfirmEmail(user, email) =>
                    t3Counter(_.signup.step("emailConfirm"))
                    redirectWithReferrer(routes.Auth.checkYourEmail).withCookies:
                      EmailConfirm.cookie.newSession(env.security.lilaCookie, user, email)
                  case AllSet(user, email) =>
                    t3Counter(_.signup.success)
                    welcome(user, email, sendWelcomeEmail = true) >> redirectNewUser(user)

  private def welcome(user: UserModel, email: EmailAddress, sendWelcomeEmail: Boolean)(using
      ctx: Context
  ): Funit =
    garbageCollect(user)(email)
    if sendWelcomeEmail then env.mailer.automaticEmail.welcomeEmail(user, email)
    env.mailer.automaticEmail.welcomePM(user)
    env.pref.api.saveNewUserPrefs(user)

  private def garbageCollect(user: UserModel)(email: EmailAddress)(using ctx: Context) =
    env.security.garbageCollector.delay(user, email, ctx.req, quickly = lila.web.AnnounceApi.get.isDefined)

  def checkYourEmail = Open:
    RedirectToProfileIfLoggedIn:
      EmailConfirm.cookie.get(ctx.req) match
        case None => Ok.async(accountC.renderCheckYourEmail)
        case Some(userEmail) =>
          env.user.repo
            .existsPri(userEmail.username)
            .flatMap:
              if _ then Ok.async(accountC.renderCheckYourEmail)
              else Redirect(routes.Auth.signup).withCookies(env.security.lilaCookie.newSession)

  // after signup and before confirmation
  def fixEmail = OpenBody:
    EmailConfirm.cookie.get(ctx.req).so { userEmail =>
      forms.preloadEmailDns() >>
        bindForm(forms.fixEmail(userEmail.email))(
          err => BadRequest.page(views.auth.checkYourEmail(userEmail.email.some, err.some)),
          email =>
            env.user.repo
              .byId(userEmail.username)
              .flatMap:
                _.fold(Redirect(routes.Auth.signup).toFuccess): user =>
                  env.user.repo
                    .mustConfirmEmail(user.id)
                    .flatMap:
                      if _ then
                        val newUserEmail = userEmail.copy(email = email)
                        EmailConfirmRateLimit(newUserEmail, ctx.req, rateLimited):
                          lila.mon.email.send.fix.increment()
                          for
                            _ <- env.user.repo.setEmail(user.id, newUserEmail.email)
                            _ <- env.security.emailConfirm.send(user, newUserEmail.email)
                          yield redirectWithReferrer(routes.Auth.checkYourEmail).withCookies:
                            EmailConfirm.cookie.newSession(env.security.lilaCookie, user, newUserEmail.email)
                      else Redirect(routes.Auth.login)
        )
    }

  private def redirectWithReferrer(call: Call)(using referrer: Option[ValidReferrer]) =
    Redirect(call.url, referrer.so(r => Map("referrer" -> List(r.value))))

  def signupConfirmEmail(token: String) = Open:
    val ref = summon[Option[ValidReferrer]]
    val result =
      if ref.exists(env.oAuth.signedClients.isSignedReferrer) then
        t3Counter(_.signup.success)
        env.security.emailConfirm.confirm(token)
      else env.security.emailConfirm.dryTest(token)
    result.flatMap(emailConfirmResult(token))

  def signupConfirmEmailPost(token: String) = Open:
    env.security.emailConfirm.confirm(token).flatMap(emailConfirmResult(token))

  private def emailConfirmResult(
      token: String
  )(using ctx: Context): EmailConfirm.Result => Fu[Result] =
    case EmailConfirm.Result.NotFound =>
      lila.mon.user.register.confirmEmailResult(false).increment()
      notFound
    case EmailConfirm.Result.NeedsConfirm(user) => Ok.page(views.auth.signupConfirm(user, token))
    case EmailConfirm.Result.AlreadyConfirmed(user) =>
      if ctx.is(user) then Redirect(routes.User.show(user.username))
      else Redirect(routes.Auth.login)
    case EmailConfirm.Result.JustConfirmed(user) =>
      lila.mon.user.register.confirmEmailResult(true).increment()
      for
        email <- env.user.repo.email(user.id)
        _ <- email.so: email =>
          authLog(user.username, email.some, "Confirmed email")
          welcome(user, email, sendWelcomeEmail = false)
        res <- redirectNewUser(user)
      yield res

  private def redirectNewUser(user: UserModel)(using Context) =
    api
      .saveAuthentication(user.id, ctx.mobileApiVersion, pwned = IsPwned.No)
      .flatMap: sessionId =>
        authenticateCookie(sessionId, remember = true):
          Redirect(referrerOr(routes.User.show(user.username)))
            .flashSuccess("Welcome! Your account is now active.")
      .recoverWith(authRecovery)

  def setFingerPrint(fp: String, ms: Int) = Auth { ctx ?=> me ?=>
    lila.mon.http.fingerPrint.record(ms)
    api
      .setFingerPrint(ctx.req, FingerPrint(fp))
      .logFailure(logger, _ => s"FP ${HTTPRequest.print} $fp")
      .flatMapz { hash =>
        (!me.lame).so(for
          otherIds <- api.recentUserIdsByFingerHash(hash).map(_.filterNot(_.is(me)))
          _ <- (otherIds.sizeIs >= 2).so(env.user.repo.countLameOrTroll(otherIds).flatMap {
            case nb if nb >= 2 && nb >= otherIds.size / 2 => env.report.api.autoAltPrintReport(me)
            case _ => funit
          })
        yield ())
      }
      .inject(NoContent)
  }

  private def renderPasswordReset(form: Option[Form[PasswordReset]], fail: Option[String])(using
      ctx: Context
  ) =
    renderAsync:
      views.auth.passwordReset(form | env.security.forms.passwordReset, fail)

  def passwordReset = Open:
    renderPasswordReset(none, fail = none).map(Ok(_))

  def passwordResetApply =
    OpenBody:
      def badRequest(msg: String) = renderPasswordReset(none, fail = msg.some).map(BadRequest(_))
      env.security.turnstile
        .verify()
        .flatMap:
          if _ then
            forms.passwordReset
              .bindFromRequest()
              .fold(
                err => renderPasswordReset(err.some, fail = "".some).map(BadRequest(_)),
                data =>
                  env.security.passwordReset
                    .limiter(data.email -> req.ipAddress, badRequest("Too many requests")):
                      def redirect(email: EmailAddress) = Redirect(routes.Auth.passwordResetSent).withCookies:
                        lila.security.PasswordReset.cookie.set(env.security.lilaCookie, email)
                      env.user.repo.notClosedForeverWithEmail(data.email.normalize).flatMap {
                        case Some(user, storedEmail) =>
                          lila.mon.user.auth.passwordResetRequest("success").increment()
                          for _ <- env.security.passwordReset.send(user, storedEmail)
                          yield redirect(storedEmail)
                        case _ =>
                          lila.mon.user.auth.passwordResetRequest("noEmail").increment()
                          redirect(data.email)
                      }
              )
          else badRequest("Invalid captcha")

  def passwordResetSent = Open:
    lila.security.PasswordReset.cookie.get.so: email =>
      Ok.page(views.auth.passwordResetSent(email))

  def passwordResetConfirm(token: String) = Open:
    env.security.passwordReset
      .confirm(token)
      .flatMap:
        case None =>
          lila.mon.user.auth.passwordResetConfirm("tokenFail").increment()
          notFound
        case Some(user) if user.enabled.no => authenticateAppealUser(user, Redirect(_))
        case Some(user) =>
          given Me = Me(user)
          authLog(user.username, none, "Reset password")
          lila.mon.user.auth.passwordResetConfirm("tokenOk").increment()
          Ok.page:
            views.auth.passwordResetConfirm(token, forms.passwdResetForMe, none)

  def passwordResetConfirmApply(token: String) = OpenBody:
    env.security.passwordReset
      .confirm(token)
      .flatMap:
        case None =>
          lila.mon.user.auth.passwordResetConfirm("tokenPostFail").increment()
          notFound
        case Some(user) if user.enabled.no => authenticateAppealUser(user, Redirect(_))
        case Some(user) =>
          given Me = Me(user)
          FormFuResult(forms.passwdResetForMe) { err =>
            renderPage(views.auth.passwordResetConfirm(token, err, false.some))
          } { data =>
            env.security.passwordLimit.hasher(rateLimited):
              for
                _ <- env.security.authenticator.setPassword(user.id, ClearPassword(data.newPasswd1))
                _ <- env.mod.logApi.setPassword
                confirmed <- env.user.repo.setEmailConfirmed(user.id)
                _ <- confirmed.so:
                  welcome(user, _, sendWelcomeEmail = false)
                _ <- env.user.repo.disableTwoFactor(user.id)
                _ <- env.security.store.closeAllSessionsOf(user.id)
                _ <- env.push.browserSub.unsubscribeByUser(user)
                _ <- env.push.unregisterDevices(user)
                res <- authenticateUser(
                  user,
                  remember = true,
                  pwned = IsPwned.No,
                  result = Redirect(routes.Lobby.home).some
                )
              yield
                lila.mon.user.auth.passwordResetConfirm("success").increment()
                res
          }

  private def renderMagicLink(form: Option[Form[MagicLink]], fail: Boolean)(using
      Context,
      Option[ValidReferrer]
  ) =
    views.auth.magicLink(form | env.security.forms.magicLink, fail)

  def magicLink = Open:
    Firewall:
      Ok.async(renderMagicLink(none, fail = false))

  def magicLinkApply = OpenBody:
    Firewall:
      env.security.turnstile.verify().flatMap {
        if _ then
          forms.magicLink
            .bindFromRequest()
            .fold(
              err => BadRequest.async(renderMagicLink(err.some, fail = true)),
              data =>
                for
                  limit <- env.security.loginToken.magicLink.send(data.email)
                  res <- if limit.ok then Redirect(routes.Auth.magicLinkSent).toFuccess else rateLimited
                yield res
            )
        else BadRequest.async(renderMagicLink(none, fail = true))
      }

  def magicLinkSent = Open:
    Ok.page(views.auth.magicLinkSent)

  def loginWithToken(token: String) = Open:
    if ctx.isAuth then Redirect(referrerOr(routes.Lobby.home))
    else
      Firewall:
        consumingToken(token): user =>
          Ok.page(views.auth.tokenLoginConfirmation(user, token))

  def loginWithTokenPost(token: String) =
    Open:
      if ctx.isAuth then Redirect(referrerOr(routes.Lobby.home))
      else
        Firewall:
          consumingToken(token): user =>
            if user.enabled.yes then authenticateUser(user, remember = true, pwned = IsPwned.No)
            else authenticateAppealUser(user, Redirect(_))

  def mobileCodeEmail = AnonBodyOf(parse.tolerantFormUrlEncoded): _ =>
    Firewall:
      NoTor:
        for
          limit <- env.security.loginToken.storedCode.createAndSend
          res <- if limit.ok then NoContent.toFuccess else rateLimited
        yield res

  def mobileCodeBearer = AnonBodyOf(parse.tolerantFormUrlEncoded): _ =>
    Firewall:
      NoTor:
        env.security.loginToken.storedCode.consume.flatMap:
          case limit: RateLimit.LimitResult => if limit.ok then notFound else rateLimited
          case token: lila.oauth.AccessToken => Ok(token.plain).toFuccess

  def check = OpenOrScoped() { ctx ?=>
    ctx.me match
      case Some(me) =>
        val tier =
          if me.is(UserId.lichess) then 4
          else if me.isVerified then 2
          else 1
        NoContent.withHeaders(
          "X-User" -> me.userId.value,
          "X-Tier" -> tier.toString
        )
      case None => Unauthorized
  }

  def apiEmailValidate = ScopedBody() { _ ?=> me ?=>
    me.is(UserId.t3)
      .so(bindForm(env.security.forms.signup.emailCheck)(jsonFormError, Ok(_)))
  }

  private def consumingToken(token: String)(f: UserModel => Fu[Result])(using Context) =
    env.security.loginToken.magicLink
      .consume(token)
      .flatMap:
        case None =>
          BadRequest.page:
            import scalatags.Text.all.stringFrag
            views.site.message("This token has expired.")("Please go back and try again.")
        case Some(user) => f(user)

  private[controllers] def EmailConfirmRateLimit = EmailConfirm.rateLimit[Result]

  private[controllers] def RedirectToProfileIfLoggedIn(f: => Fu[Result])(using ctx: Context): Fu[Result] =
    ctx.me.fold(f)(me => Redirect(routes.User.show(me.username)))
