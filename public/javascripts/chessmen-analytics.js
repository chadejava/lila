/*
 * chess.men analytics (TASK #015 phase 1B). One file for both sites, kept identical:
 *   lila:  lila/public/javascripts/chessmen-analytics.js  (play.chess.men, dev.chess.men)
 *   C#:    ChessMen/chessmen/js/chessmen-analytics.js     (chess.men, web.chess.men)
 * Design and event dictionary: lila-fork/docs/ANALYTICS.md.
 *
 * The page gives its settings in <script type="application/json" id="cm-analytics-config">:
 *   { mode: "debug" | "production", id: "G-...", env: "dev" | "prod", site: "play" | "web",
 *     member: bool, lang: "en", exclude: "" | "impersonation" | "synthetic", text: {...}, privacyUrl: "..." }
 * mode "off": the page does not load this file at all.
 *
 * Rules:
 *  - Only the events and parameters of the allowlists below; every value is checked; anything else is dropped.
 *  - Never the real address, title or referrer: page_location is a fixed template ("/game", "/position").
 *  - Nothing reaches Google before the visitor said yes; "debug" never contacts Google at all (it keeps the
 *    events in this browser: cmAnalytics.events(), or the panel with ?cm-analytics-panel=1).
 *  - Never blocks the page: every call is wrapped, and the Google script loads asynchronously after consent.
 */
(function () {
  'use strict';
  if (window.cmAnalytics && window.cmAnalytics.version) return;

  var cfg;
  try {
    var el = document.getElementById('cm-analytics-config');
    cfg = el ? JSON.parse(el.textContent || '{}') : null;
  } catch (e) {
    cfg = null;
  }
  if (!cfg || (cfg.mode !== 'debug' && cfg.mode !== 'production')) {
    window.cmAnalytics = { version: 1, track: function () {}, consent: function () { return null; } };
    return;
  }
  // a development site never sends anything, whatever its setting says
  var production = cfg.mode === 'production' && cfg.env === 'prod' && /^G-[A-Z0-9]{4,20}$/.test(cfg.id || '');
  var site = cfg.site === 'web' ? 'web' : 'play';
  var text = cfg.text || {};
  // texts: lila gives "analytics.banner", the C# site "site.analytics.banner" (M-132, Resources\Site.resx)
  var T = function (k, d) {
    var v = text[k] || text['analytics.' + k] || text['site.analytics.' + k];
    return typeof v === 'string' && v ? v : d;
  };

  // ---------------------------------------------------------------- allowlists

  var EVENTS = {
    page_view: 1,
    home_viewed: 1,
    home_tab_selected: 1,
    time_control_selected: 1,
    featured_position_selected: 1,
    featured_position_shown: 1,
    chess_tool_selected: 1,
    practice_started: 1,
    practice_completed: 1,
    practice_retried: 1,
    practice_next_selected: 1,
    matchmaking_started: 1,
    matchmaking_cancelled: 1,
    matchmaking_completed: 1,
    game_started: 1,
    game_completed: 1,
    rematch_requested: 1,
    new_opponent_requested: 1,
    sign_up_started: 1,
    sign_up_completed: 1,
    coaching_viewed: 1,
    become_coach_selected: 1,
    // M-201: a play link page (chess.men/play/...) was opened
    play_link_opened: 1,
    // M-403: the button of a closed play link ("Somebody was faster!", "You're a little late!")
    play_link_again: 1,
  };
  var oneOf = function (list) {
    return function (v) {
      return list.indexOf(v) >= 0;
    };
  };
  var PARAMS = {
    site_section: oneOf(['home', 'practice', 'play', 'game', 'coaching', 'account', 'ai', 'lesson', 'info', 'tools', 'other']),
    guest_or_member: oneOf(['guest', 'member']),
    time_control: function (v) {
      return /^\d{1,3}\+\d{1,3}$/.test(v) || v === 'correspondence' || v === 'unlimited';
    },
    practice_type: oneOf(['win', 'draw', 'save', 'survival', 'puzzle', 'queen_odds']),
    // TASK #027 phase 1.2: queen odds games, and where they came from (home card, menu, rematch)
    game_mode: oneOf(['standard', 'queen_odds']),
    origin: oneOf(['hero', 'menu', 'rematch', 'other']),
    practice_topic: function (v) {
      return /^[a-z0-9_-]{1,32}$/.test(v);
    },
    practice_outcome: oneOf(['win', 'draw', 'loss', 'held', 'survived', 'escaped', 'solved', 'failed', 'other']),
    waiting_time_bucket: oneOf(['0-10s', '10-30s', '30-60s', '60-120s', '120s+']),
    game_duration_bucket: oneOf(['0-9 moves', '10-29 moves', '30-59 moves', '60+ moves']),
    entry_point: oneOf(['home', 'web_home', 'play_home', 'waiting_panel', 'game_page', 'practice_page', 'menu', 'footer', 'direct', 'play_link', 'play_link_again', 'other']),
    // M-201: the how-many-th game in this visit (30 minutes without a new game start a new visit)
    game_in_visit: oneOf(['1', '2', '3+']),
    link_kind: oneOf(['named', 'quick']),
    link_state: oneOf(['open', 'closed', 'used', 'late', 'again']),
    language: function (v) {
      return /^[a-z]{2,3}$/.test(v);
    },
    tool: oneOf(['analysis', 'editor']),
  };

  // ---------------------------------------------------------------- page templates

  var PLAY_ROUTES = [
    [/^\/$/, '/', 'home'],
    [/^\/(auth|mod|admin|inbox|account|api|oauth|logout|impersonate)(\/|$)/, null],
    [/^\/position\/next(\/|$)/, '/position/next', 'practice'],
    [/^\/position(\/|$)/, '/position', 'practice'],
    [/^\/my-games(\/|$)/, '/my-games', 'account'],
    [/^\/ai(\/|$)/, '/ai', 'ai'],
    [/^\/queen-odds(\/|$)/, '/queen-odds', 'play'],
    [/^\/lesson(s)?(\/|$)/, '/lesson', 'lesson'],
    [/^\/study(\/|$)/, '/study', 'lesson'],
    [/^\/(login|signup)(\/|$)/, '/login', 'account'],
    [/^\/(about|privacy|terms-of-service|source|support)(\/|$)/, function (m) { return '/' + m[1]; }, 'info'],
    [/^\/(analysis|editor)(\/|$)/, function (m) { return '/' + m[1]; }, 'tools'],
    [/^\/(?=[a-zA-Z0-9]*[A-Z0-9])[a-zA-Z0-9]{8}([a-zA-Z0-9]{4})?(\/(white|black))?\/?$/, '/game', 'game'],
    // M-201: games are at /game/<id> now (also for the consent banner, which never covers a game)
    [/^\/game\/[a-zA-Z0-9]{8}([a-zA-Z0-9]{4})?(\/(white|black))?\/?$/, '/game', 'game'],
  ];
  var WEB_ROUTES = [
    [/^\/$/, '/', 'home'],
    [/^\/(auth|admin)(\/|$)/, null],
    [/^\/login(\/|$)/, '/login', 'account'],
    [/^\/coach\/invite(\/|$)/, '/coach/invite', 'coaching'],
    [/^\/coach\/lessons\/[^/]+/, '/coach/lessons/edit', 'coaching'],
    [/^\/coach\/lessons(\/|$)/, '/coach/lessons', 'coaching'],
    [/^\/coach(\/|$)/, '/coach', 'coaching'],
    [/^\/my-coach(\/|$)/, '/my-coach', 'coaching'],
    [/^\/welcome\/experience(\/|$)/, '/welcome/experience', 'account'],
    [/^\/practice(\/|$)/, '/practice', 'practice'],
    // M-201: play links; the name or the random code of a quick link is never sent
    [/^\/play\/[^/]+\/signin(\/|$)/, null],
    [/^\/play\/[^/]+\/?$/, '/play-link', 'play'],
  ];

  /* {path, section} for an address of either site; path null = never measured */
  function template(pathname, which) {
    var routes = which === 'web' ? WEB_ROUTES : PLAY_ROUTES;
    for (var i = 0; i < routes.length; i++) {
      var m = routes[i][0].exec(pathname);
      if (m) {
        var p = routes[i][1];
        return { path: typeof p === 'function' ? p(m) : p, section: routes[i][2] || 'other' };
      }
    }
    return { path: '/other', section: 'other' };
  }

  var hosts = {
    'chess.men': 'web',
    'web.chess.men': 'web',
    'play.chess.men': 'play',
    'dev.chess.men': 'play',
  };
  var here = template(location.pathname, site);
  var siteOrigin = location.protocol + '//' + location.host;

  // campaign tags only (acquisition): letters, digits, - _ . and nothing else
  function campaign() {
    var out = [];
    try {
      var q = new URLSearchParams(location.search);
      ['utm_source', 'utm_medium', 'utm_campaign'].forEach(function (k) {
        var v = q.get(k);
        if (v && /^[A-Za-z0-9_.-]{1,40}$/.test(v)) out.push(k + '=' + v.toLowerCase());
      });
    } catch (e) {}
    return out.length ? '?' + out.join('&') : '';
  }

  // the referrer: our own sites as a template; another site as its origin only; nothing else
  function referrer() {
    try {
      if (!document.referrer) return '';
      var r = new URL(document.referrer);
      var which = hosts[r.hostname];
      if (which) {
        var t = template(r.pathname, which);
        return t.path ? r.protocol + '//' + r.host + t.path : '';
      }
      if (r.protocol !== 'https:' && r.protocol !== 'http:') return '';
      return r.protocol + '//' + r.hostname + '/';
    } catch (e) {
      return '';
    }
  }

  var pageLocation = here.path ? siteOrigin + here.path + campaign() : '';
  var pageTitle = here.path ? 'chess.men ' + here.path : '';

  // ---------------------------------------------------------------- consent (shared by both sites)

  var cookieName = cfg.env === 'prod' ? 'cm_consent' : 'cm_consent_dev';
  function cookieDomain() {
    var h = location.hostname;
    return h === 'chess.men' || /\.chess\.men$/.test(h) ? '; domain=chess.men' : '';
  }
  function consent() {
    var m = new RegExp('(?:^|; )' + cookieName + '=(granted|denied)').exec(document.cookie);
    return m ? m[1] : null;
  }
  function writeConsent(v) {
    document.cookie =
      cookieName + '=' + v + '; path=/; max-age=' + 180 * 86400 + '; samesite=lax' +
      (location.protocol === 'https:' ? '; secure' : '') + cookieDomain();
  }
  function deleteGoogleCookies() {
    document.cookie.split('; ').forEach(function (c) {
      var name = c.split('=')[0];
      if (name === '_ga' || name.indexOf('_ga_') === 0 || name === '_gid' || name === '_gat') {
        ['', '; domain=chess.men', '; domain=.chess.men', '; domain=' + location.hostname].forEach(function (d) {
          document.cookie = name + '=; path=/; max-age=0' + d;
        });
      }
    });
  }

  // ---------------------------------------------------------------- Google (production, after consent)

  var gtagLoaded = false;
  function loadGoogle() {
    if (!production || gtagLoaded) return;
    gtagLoaded = true;
    window['ga-disable-' + cfg.id] = false;
    window.dataLayer = window.dataLayer || [];
    window.gtag = function () {
      window.dataLayer.push(arguments);
    };
    window.gtag('consent', 'default', {
      analytics_storage: 'granted',
      ad_storage: 'denied',
      ad_user_data: 'denied',
      ad_personalization: 'denied',
    });
    window.gtag('js', new Date());
    window.gtag('set', {
      page_location: pageLocation,
      page_referrer: referrer(),
      page_title: pageTitle,
      allow_google_signals: false,
      allow_ad_personalization_signals: false,
    });
    window.gtag('config', cfg.id, {
      send_page_view: false,
      page_location: pageLocation,
      page_referrer: referrer(),
      page_title: pageTitle,
    });
    var s = document.createElement('script');
    s.async = true;
    s.src = 'https://www.googletagmanager.com/gtag/js?id=' + encodeURIComponent(cfg.id);
    document.head.appendChild(s);
  }

  // ---------------------------------------------------------------- debug log (this browser only)

  var LOG_KEY = 'cm-analytics-debug';
  function logEvent(entry) {
    try {
      var list = JSON.parse(localStorage.getItem(LOG_KEY) || '[]');
      list.push(entry);
      while (list.length > 200) list.shift();
      localStorage.setItem(LOG_KEY, JSON.stringify(list));
    } catch (e) {}
    try {
      console.info('[chess.men analytics]', entry.status, entry.event, entry.params);
    } catch (e) {}
    renderPanel();
  }
  function events() {
    try {
      return JSON.parse(localStorage.getItem(LOG_KEY) || '[]');
    } catch (e) {
      return [];
    }
  }

  // ---------------------------------------------------------------- once (refresh, reconnect, re-render)

  function onceSeen(key, minutes) {
    try {
      var store = JSON.parse(sessionStorage.getItem('cm-analytics-once') || '{}');
      var now = Date.now();
      Object.keys(store).forEach(function (k) {
        if (store[k] < now) delete store[k];
      });
      if (store[key]) return true;
      store[key] = now + (minutes || 720) * 60000;
      sessionStorage.setItem('cm-analytics-once', JSON.stringify(store));
    } catch (e) {}
    return false;
  }

  // ---------------------------------------------------------------- track

  function clean(params) {
    var out = {};
    if (params && typeof params === 'object') {
      Object.keys(params).forEach(function (k) {
        var v = params[k];
        if (typeof v === 'number') v = String(v);
        if (PARAMS[k] && typeof v === 'string' && PARAMS[k](v)) out[k] = v;
      });
    }
    out.guest_or_member = cfg.member ? 'member' : 'guest';
    if (PARAMS.language(cfg.lang || '')) out.language = cfg.lang;
    if (!out.site_section) out.site_section = here.section;
    return out;
  }

  // M-201: game_started also says the how-many-th game of this visit it is, and whether it came from a play link
  // (chess.men sets the short cookie cm_a_link when its play link starts the game; it holds nothing of interest)
  function gameStartedExtras(p) {
    try {
      var now = Date.now();
      var g = JSON.parse(localStorage.getItem('cm-analytics-games') || '{}');
      var n = typeof g.n === 'number' && typeof g.t === 'number' && now - g.t < 30 * 60 * 1000 ? g.n + 1 : 1;
      localStorage.setItem('cm-analytics-games', JSON.stringify({ n: n, t: now }));
      p.game_in_visit = n === 1 ? '1' : n === 2 ? '2' : '3+';
    } catch (e) {}
    var mark = /(?:^|; )cm_a_link=([12])/.exec(document.cookie);
    if (mark) {
      document.cookie = 'cm_a_link=; path=/; max-age=0' + cookieDomain();
      document.cookie = 'cm_a_link=; path=/; max-age=0';
      p.entry_point = mark[1] === '2' ? 'play_link_again' : 'play_link'; // M-403: 2 = from a closed link's button
    }
  }

  /* opts.once: a key; the event is kept once per browser tab (opts.onceMinutes, default 12 h) */
  function track(name, params, opts) {
    try {
      if (!EVENTS[name] || !here.path) return;
      var p = clean(params);
      var c = consent();
      var status = cfg.exclude
        ? 'excluded:' + cfg.exclude
        : c !== 'granted'
          ? 'no-consent'
          : production
            ? 'sent'
            : 'would-send';
      // "once" counts only events that go out (or would): a later yes to consent still gets them
      var counts = status === 'sent' || status === 'would-send';
      if (counts && opts && opts.once && onceSeen(name + ':' + opts.once, opts.onceMinutes)) return;
      if (name === 'game_started' && counts) gameStartedExtras(p);
      if (!production) {
        logEvent({ t: new Date().toISOString(), event: name, params: p, page: here.path, status: status });
        return;
      }
      if (status !== 'sent') return;
      loadGoogle();
      window.gtag('event', name, p);
    } catch (e) {}
  }

  // ---------------------------------------------------------------- consent banner

  var banner = null;
  function showBanner(force) {
    if (banner || (!force && consent())) return;
    if (!here.path || cfg.exclude === 'impersonation') return;
    // never over a game being played (clock, board, buttons): it waits for the next page
    if (!force && here.section === 'game') return;
    banner = document.createElement('div');
    banner.className = 'cm-consent';
    banner.setAttribute('role', 'dialog');
    banner.setAttribute('aria-live', 'polite');
    banner.setAttribute('aria-label', T('title', 'Analytics'));
    var p = document.createElement('p');
    p.className = 'cm-consent__text';
    p.textContent = T(
      'banner',
      'May we use Google Analytics to learn how visitors find and use chess.men? It helps us improve the site. ' +
        'We never send your account, games, ratings or opponents. You can change this at any time.',
    );
    if (cfg.privacyUrl) {
      var a = document.createElement('a');
      a.href = cfg.privacyUrl;
      a.textContent = T('privacy', 'Privacy');
      p.appendChild(document.createTextNode(' '));
      p.appendChild(a);
    }
    var current = consent();
    if (force && current) {
      var s = document.createElement('p');
      s.className = 'cm-consent__state';
      s.textContent = current === 'granted' ? T('stateOn', 'Analytics is on.') : T('stateOff', 'Analytics is off.');
      banner.appendChild(s);
    }
    var buttons = document.createElement('div');
    buttons.className = 'cm-consent__buttons';
    var yes = document.createElement('button');
    yes.type = 'button';
    yes.className = 'cm-consent__allow';
    yes.textContent = T('allow', 'Allow');
    var no = document.createElement('button');
    no.type = 'button';
    no.className = 'cm-consent__decline';
    no.textContent = T('decline', 'No thanks');
    yes.addEventListener('click', function () {
      setConsent(true);
    });
    no.addEventListener('click', function () {
      setConsent(false);
    });
    buttons.appendChild(no);
    buttons.appendChild(yes);
    banner.insertBefore(p, banner.firstChild);
    banner.appendChild(buttons);
    document.body.appendChild(banner);
  }
  function closeBanner() {
    if (banner) banner.remove();
    banner = null;
  }

  function setConsent(yes) {
    var before = consent();
    writeConsent(yes ? 'granted' : 'denied');
    closeBanner();
    if (!production) {
      logEvent({ t: new Date().toISOString(), event: '(consent)', params: { choice: yes ? 'granted' : 'denied' }, page: here.path, status: 'local' });
    }
    if (yes) {
      if (before !== 'granted') pageView();
    } else {
      if (production) window['ga-disable-' + cfg.id] = true;
      deleteGoogleCookies();
    }
  }

  // ---------------------------------------------------------------- debug panel (?cm-analytics-panel=1)

  var panel = null;
  function panelWanted() {
    try {
      var q = new URLSearchParams(location.search).get('cm-analytics-panel');
      if (q === '1') localStorage.setItem('cm-analytics-panel', '1');
      if (q === '0') localStorage.removeItem('cm-analytics-panel');
      return !production && localStorage.getItem('cm-analytics-panel') === '1';
    } catch (e) {
      return false;
    }
  }
  function renderPanel() {
    if (production || !panelWanted() || !document.body) return;
    if (!panel) {
      panel = document.createElement('details');
      panel.className = 'cm-analytics-panel';
      document.body.appendChild(panel);
    }
    var list = events().slice(-25).reverse();
    var open = panel.open;
    panel.textContent = '';
    var summary = document.createElement('summary');
    summary.textContent =
      'Analytics (' + cfg.mode + ', nothing sent) · consent: ' + (consent() || 'not asked') +
      (cfg.exclude ? ' · excluded: ' + cfg.exclude : '') + ' · ' + events().length + ' events';
    panel.appendChild(summary);
    var clear = document.createElement('button');
    clear.type = 'button';
    clear.textContent = 'Clear';
    clear.addEventListener('click', function () {
      localStorage.removeItem(LOG_KEY);
      renderPanel();
    });
    panel.appendChild(clear);
    var pre = document.createElement('pre');
    pre.textContent = list
      .map(function (e) {
        return e.t.slice(11, 19) + '  ' + e.status + '  ' + e.event + '  ' + e.page + '  ' + JSON.stringify(e.params);
      })
      .join('\n');
    panel.appendChild(pre);
    panel.open = open;
  }

  // ---------------------------------------------------------------- page level

  function pageView() {
    track('page_view', {});
    if (here.path === '/') track('home_viewed', {}, { once: site, onceMinutes: 30 });
    if (site === 'web' && here.path === '/play-link') {
      var pl = document.querySelector('[data-cm-link-kind]');
      if (pl)
        track(
          'play_link_opened',
          { link_kind: pl.getAttribute('data-cm-link-kind'), link_state: pl.getAttribute('data-cm-link-state') },
          { once: 'play-link', onceMinutes: 30 },
        );
    }
    if (site === 'web' && here.section === 'coaching' && here.path === '/coach') track('coaching_viewed', {}, { once: 'coach', onceMinutes: 30 });
  }

  // links and buttons with data-cm-event="name" and optional data-cm-params='{"k":"v"}'
  function onClick(e) {
    try {
      var t = e.target && e.target.closest ? e.target.closest('[data-cm-event],[data-cm-consent-settings]') : null;
      if (!t) return;
      if (t.hasAttribute('data-cm-consent-settings')) {
        e.preventDefault();
        closeBanner();
        showBanner(true);
        return;
      }
      var params = {};
      try {
        params = JSON.parse(t.getAttribute('data-cm-params') || '{}');
      } catch (x) {}
      track(t.getAttribute('data-cm-event'), params);
    } catch (x) {}
  }

  // the server marks a new account with a short cookie (no value of interest): sign_up_completed once
  function signUpCompleted() {
    if (!/(?:^|; )cm_a_signup=1/.test(document.cookie)) return;
    document.cookie = 'cm_a_signup=; path=/; max-age=0' + cookieDomain();
    document.cookie = 'cm_a_signup=; path=/; max-age=0';
    track('sign_up_completed', { site_section: 'account' });
  }

  function start() {
    document.addEventListener('click', onClick, true);
    window.cmAnalytics = {
      version: 1,
      mode: production ? 'production' : 'debug',
      track: track,
      consent: consent,
      setConsent: setConsent,
      openSettings: function () {
        closeBanner();
        showBanner(true);
      },
      events: production ? function () { return []; } : events,
      clearEvents: function () {
        try {
          localStorage.removeItem(LOG_KEY);
        } catch (e) {}
        renderPanel();
      },
      bucketWait: function (seconds) {
        return seconds < 10 ? '0-10s' : seconds < 30 ? '10-30s' : seconds < 60 ? '30-60s' : seconds < 120 ? '60-120s' : '120s+';
      },
      bucketMoves: function (moves) {
        return moves < 10 ? '0-9 moves' : moves < 30 ? '10-29 moves' : moves < 60 ? '30-59 moves' : '60+ moves';
      },
    };
    if (consent() === 'granted') loadGoogle();
    pageView();
    signUpCompleted();
    var queued = Array.isArray(window.cmAnalyticsQ) ? window.cmAnalyticsQ : [];
    queued.forEach(function (q) {
      track(q[0], q[1], q[2]);
    });
    window.cmAnalyticsQ = { push: function (q) { track(q[0], q[1], q[2]); } };
    showBanner(false);
    renderPanel();
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
  else start();
})();
