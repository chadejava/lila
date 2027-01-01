import { numberSpread } from 'lib/i18n';
import * as poolRangeStorage from 'lib/poolRangeStorage';
import { pubsub } from 'lib/pubsub';
import { colors } from 'lib/setup/color';
import { wsPingInterval } from 'lib/socket';
import { cmTrack, cmWaitBucket } from 'lib/chessmenAnalytics';
import { storage, type LichessStorage } from 'lib/storage';

import { CoachOffer } from './chessmenCoachOffer';
import { MyTimeControls } from './view/myTimeControls';

import Filter from './filter';
import LobbyHooks from './hooks';
import type {
  LobbyOpts,
  LobbyData,
  Tab,
  Mode,
  Sort,
  Pool,
  PoolMember,
  GameType,
  ForceSetupOptions,
  LobbyMe,
  Hook,
} from './interfaces';
import * as seekRepo from './seekRepo';
import SetupController from './setupCtrl';
import LobbySocket from './socket';
import { make as makeStores, type Stores } from './store';
import variantConfirm from './variant';
import * as xhr from './xhr';

export default class LobbyController {
  data: LobbyData;
  playban: any;
  me?: LobbyMe;
  socket: LobbySocket;
  stores: Stores;
  tab: Tab;
  mode: Mode;
  sort: Sort;
  redirecting = false;
  poolMember?: PoolMember;
  pools: Pool[];
  filter: Filter;
  hooks: LobbyHooks;
  setupCtrl: SetupController;

  private readonly poolInStorage: LichessStorage;
  private readonly cmOffer: CoachOffer; // chessmen: M-360
  private flushHooksTimeout?: number;
  private readonly alreadyWatching: string[] = [];

  constructor(
    readonly opts: LobbyOpts,
    readonly redraw: () => void,
  ) {
    this.data = {
      ...opts.data,
      seeks: [],
    };
    this.me = opts.data.me;
    this.pools = opts.pools;
    this.myTcs = new MyTimeControls(opts.pools.map(p => p.id)); // chessmen
    this.cmOffer = new CoachOffer(this.me?.username); // chessmen: M-360, asked once now, so a tile never waits
    this.playban = opts.playban;
    this.hooks = new LobbyHooks();
    this.filter = new Filter(storage.make('lobby.filter'), this);
    this.setupCtrl = new SetupController(this);
    seekRepo.initAll(this);
    this.socket = new LobbySocket(opts.socketSend, this);

    this.stores = makeStores(this.me?.username.toLowerCase());
    if (this.me?.isBot) this.tab = 'now_playing';
    else {
      if (this.stores.tab.get() === 'now_playing' && this.data.nbNowPlaying === 0)
        this.stores.tab.set('pools');
      else if (this.hasOngoingRealTimeGame(false)) this.stores.tab.set('now_playing');
      this.tab = this.stores.tab.get();
    }
    this.mode = this.stores.mode.get();
    this.sort = this.me ? this.stores.sort.get() : 'time';

    const locationHash = location.hash.replace('#', '');
    // chessmen: links from the chess.men site (TASK #005 phase 2b.1). #more opens "More time controls";
    // #play / #practice only choose the phone tab (app/views/home.scala). The hash is removed, so a refresh
    // or Back does not act again.
    if (locationHash === 'more') {
      this.moreOpen = true;
      history.replaceState(null, '', '/');
    } else if (locationHash === 'play' || locationHash === 'practice') history.replaceState(null, '', '/');
    // chessmen: no AI setup while the AI Player (fishnet) is under development
    if (locationHash === 'ai' && !opts.aiOpponent) history.replaceState(null, '', '/');
    else if (['ai', 'friend', 'hook'].includes(locationHash)) {
      const forceOptions: ForceSetupOptions = {};
      const urlParams = new URLSearchParams(location.search);
      const friendUser = urlParams.get('user') ?? undefined;
      const variant = urlParams.get('variant');

      if (variant) forceOptions.variant = variant as VariantKey;

      if (locationHash !== 'hook' && urlParams.get('fen')) {
        forceOptions.fen = urlParams.get('fen')!;
        forceOptions.variant = 'fromPosition';
      }

      let timeMode = urlParams.get('time');
      const days = urlParams.get('days');
      const minutesPerSide = urlParams.get('minutesPerSide');
      const increment = urlParams.get('increment');

      if (!timeMode) {
        if (days) timeMode = 'correspondence';
        else if (minutesPerSide || increment) timeMode = 'realTime';
      }

      if (timeMode === 'correspondence') {
        forceOptions.timeMode = 'correspondence';
        if (days) forceOptions.days = parseInt(days);
        if (locationHash === 'hook') this.tab = 'seeks';
      } else if (timeMode === 'realTime') {
        forceOptions.timeMode = 'realTime';
        if (minutesPerSide) forceOptions.time = parseFloat(minutesPerSide);
        if (increment) forceOptions.increment = parseInt(increment);
        if (locationHash === 'hook') this.tab = 'real_time';
      } else if (timeMode === 'unlimited') {
        if (locationHash === 'hook') this.tab = 'seeks';
        forceOptions.timeMode = 'unlimited';
        forceOptions.mode = 'casual';
      }

      if (locationHash === 'hook' || locationHash === 'friend') {
        const gameMode = urlParams.get('gameMode');
        if (gameMode === 'casual' || gameMode === 'rated') {
          forceOptions.mode = gameMode;
        }
      }

      const color = urlParams.get('color');
      const foundColor = color && colors.find(c => c === color);
      if (foundColor) {
        forceOptions.color = foundColor;
      }

      pubsub.after('polyfill.dialog').then(() => {
        this.setupCtrl.openModal(locationHash as Exclude<GameType, 'local'>, forceOptions, friendUser);
        redraw();
      });
      history.replaceState(null, '', '/');
    }

    this.poolInStorage = storage.make('lobby.pool-in');
    this.poolInStorage.listen(_ => {
      // when another tab joins a pool
      this.leavePool();
      redraw();
    });
    this.flushHooksSchedule();

    this.startWatching();

    if (this.playban) {
      if (this.playban.remainingSeconds < 86400)
        setTimeout(site.reload, this.playban.remainingSeconds * 1000);
    } else {
      setInterval(() => {
        // chessmen: M-194, a search on a page left in the background stops by itself
        if (this.hiddenTooLong() && !this.cancelling && (this.ownHook() || this.extra.length))
          this.stopSearch('hidden');
        else if (this.poolMember) this.poolIn();
        else if (this.tab === 'real_time' && !this.hooks.count()) this.socket.realTimeIn();
      }, 10 * 1000);
      this.joinPoolFromLocationHash();
    }

    // chessmen: M-194, ask whether the new game exists: every 4 s while waiting, and when the page is seen again
    if (document.hidden) this.hiddenSince = Date.now();
    setInterval(this.askMyGame, 4000);
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) this.hiddenSince ??= Date.now();
      else {
        this.hiddenSince = undefined;
        this.askMyGame();
      }
    });

    pubsub.on('socket.open', () => {
      this.askMyGame(); // chessmen: M-194, the connection is back: a game may have been announced meanwhile
      if (this.tab === 'real_time') {
        this.hooks.setAll([]);
        this.socket.realTimeIn();
      } else if (this.tab === 'pools' && this.poolMember) this.poolIn();
      else if (this.tab === 'seeks') this.fetchSeeks();
    });

    window.addEventListener('beforeunload', () => this.leavePool());
  }

  spreadPlayersNumber?: (nb: number) => void;
  spreadGamesNumber?: (nb: number) => void;
  initNumberSpreader = (elm: HTMLAnchorElement, nbSteps: number, initialCount: number) =>
    numberSpread(elm, nbSteps, wsPingInterval(), initialCount);

  private doFlushHooks() {
    this.hooks.flush();
    if (this.tab === 'real_time') this.redraw();
  }

  flushHooks = (now: boolean) => {
    if (this.flushHooksTimeout) clearTimeout(this.flushHooksTimeout);
    if (now) this.doFlushHooks();
    else {
      this.hooks.stepping = true;
      if (this.tab === 'real_time') this.redraw();
      setTimeout(() => {
        this.hooks.stepping = false;
        this.doFlushHooks();
      }, 500);
    }
    this.flushHooksTimeout = this.flushHooksSchedule();
  };

  private readonly flushHooksSchedule = () => setTimeout(this.flushHooks, 8000);

  setTab = (tab: Tab) => {
    if (tab !== this.tab) {
      if (tab === 'seeks') this.fetchSeeks();
      else if (tab === 'real_time') this.socket.realTimeIn();
      else if (this.tab === 'real_time') {
        this.socket.realTimeOut();
        this.hooks.setAll([]);
      }
      this.tab = this.stores.tab.set(tab);
      this.redraw();
    }
    this.filter.open = false;
  };

  setMode = (mode: Mode) => {
    this.mode = this.stores.mode.set(mode);
    this.filter.open = false;
  };

  setSort = (sort: Sort) => {
    this.sort = this.stores.sort.set(sort);
  };

  onSetFilter = () => {
    this.flushHooks(true);
    if (this.tab !== 'real_time') this.redraw();
  };

  clickHook = async (id: string) => {
    const hook = this.hooks.find(id);
    if (!hook || hook.disabled || this.hooks.stepping || this.redirecting) return;
    if (hook.action === 'cancel' || (await variantConfirm(hook.perf))) this.socket.send(hook.action, hook.id);
  };

  clickSeek = async (id: string) => {
    const seek = seekRepo.find(this, id);
    if (!seek || this.redirecting) return;
    if (seek.action === 'cancelSeek' || (await variantConfirm(seek.perf.key)))
      this.socket.send(seek.action, seek.id);
  };

  fetchSeeks = async () => {
    this.data.seeks = await xhr.seeks();
    seekRepo.initAll(this);
    this.redraw();
  };

  onHookCreate = (data: { hook: Hook }) => {
    this.hooks.onCreate(data);
    this.flushHooks(true);
  };

  // chessmen: home page presets and the "More time controls" panel (view/main.ts)
  moreOpen = false;
  // chessmen: the player's own four time-control tiles (view/myTimeControls.ts)
  myTcs!: MyTimeControls;

  toggleMore = () => {
    this.moreOpen = !this.moreOpen;
  };

  // a guest's own seek, shown as the active preset
  // chessmen: a seek the player has just cancelled counts as gone at once, before the server confirms
  private cancelledHooks = new Set<string>();
  ownHook = (): Hook | undefined =>
    this.hooks.hooks.find(
      h => h.action === 'cancel' && !this.cancelledHooks.has(h.id) && !this.extra.includes(h.clock),
    );

  /* chessmen: multi-time-control Quick Pairing. The first time control picked is the main search (the one
   * above: pool membership, own seek or pending seek); it alone runs the AI fallback timer. Further picks are
   * added searches, kept here in order. The server ends all of them as soon as one is paired (pools: a claim
   * across pools; guests: in the lobby actor), so there is never more than one game. */
  extra: string[] = [];
  private redirected = false;

  /* chessmen: M-194. A new game is announced over the live connection only once. A page that was asleep or
   * reconnecting at that moment (a phone in the background) missed it, kept waiting and searched again. So the
   * waiting page also asks the server (every 4 s, when the connection comes back, when the page is seen again),
   * and a search on a page left in the background for 3 minutes stops by itself. Guests: for 2 minutes after
   * their search disappeared too (it disappears when it is paired, and that message can be lost as well). */
  private hiddenSince?: number;
  private lastWaitAt = 0;
  private hiddenTooLong = () =>
    document.hidden && this.hiddenSince !== undefined && Date.now() - this.hiddenSince > 3 * 60 * 1000;
  askMyGame = () => {
    if (this.redirected) return;
    if (this.poolMember || this.ownHook() || this.pendingPool || this.cancelling) this.lastWaitAt = Date.now();
    else if (Date.now() - this.lastWaitAt > 2 * 60 * 1000) return;
    xhr.myGame().then(
      d => {
        if (!d.redirect || this.redirected) return;
        this.setRedirecting();
        this.leavePool();
        site.redirect(d.redirect, true);
      },
      () => {},
    );
  };
  mainTc = (): string | undefined => this.poolMember?.id ?? this.ownHook()?.clock ?? this.pendingPool?.id;
  searchTcs = (): string[] => {
    const main = this.mainTc();
    return main ? [main, ...this.extra.filter(t => t !== main)] : [];
  };

  private addSearch = (id: string) => {
    this.extra.push(id);
    if (this.me) this.socket.poolIn({ id, ai: this.aiAllowed(), multi: true, aiWait: false });
    else
      xhr
        .anonPoolSeek(this.pools.find(p => p.id === id)!, this.aiAllowed(), true, false)
        .then(data => {
          this.onHookCreate(data);
          // dropped (or all stopped) while the request was on its way: stop this one too
          if (!this.extra.includes(id)) this.socket.send('cancel', { cm: 'switch', tc: id });
          this.redraw();
        })
        .catch(() => {
          this.extra = this.extra.filter(t => t !== id);
          this.redraw();
        });
  };

  private dropSearch = (id: string) => {
    this.extra = this.extra.filter(t => t !== id);
    if (this.me) this.socket.send('poolOut', id);
    else this.socket.send('cancel', { cm: 'switch', tc: id });
  };

  // the main search is dropped while others go on: the next one becomes the main search and takes the timer
  private promoteSearch = () => {
    const next = this.extra.shift()!;
    if (this.me && this.poolMember) {
      this.socket.send('poolOut', this.poolMember.id);
      this.poolMember = { id: next, ai: this.aiAllowed(), multi: true, aiWait: true };
      this.socket.poolIn(this.poolMember);
    } else {
      const own = this.ownHook();
      if (own) {
        this.cancelledHooks.add(own.id);
        this.socket.send('cancel', { cm: 'switch', tc: own.clock });
      }
      // sent again with the timer: it replaces the search for the same clock
      xhr
        .anonPoolSeek(this.pools.find(p => p.id === next)!, this.aiAllowed(), true, true)
        .then(data => {
          this.onHookCreate(data);
          this.redraw();
        })
        .catch(() => this.redraw());
    }
  };

  // stops the added searches; the main one is stopped by stopSearch with its acknowledgement
  private dropAllAdded = () => {
    const added = this.extra;
    this.extra = [];
    if (this.me) added.forEach(id => this.socket.send('poolOut', id));
    return added.length > 0;
  };

  // chessmen: the waiting panel on the home page (view/main.ts renderWaiting). Only time and the player's own
  // choices: no player counts, no ratings, no claims about the search that the client cannot know.
  private waitSince?: number;
  private waitTicker?: number;
  private lastPresetClick = 0;
  waitKept = 0; // the stage at which the player chose "Keep waiting": its options stay hidden
  waitNote?: 'pickOther';

  // seconds waited, or undefined when not waiting; keeps a one-second redraw running while waiting
  waitSeconds = (waiting: boolean): number | undefined => {
    if (!waiting) {
      this.waitSince = undefined;
      this.waitKept = 0;
      if (this.waitTicker) window.clearInterval(this.waitTicker);
      this.waitTicker = undefined;
      return undefined;
    }
    this.waitSince ??= Date.now();
    this.waitTicker ??= window.setInterval(this.redraw, 1000);
    return Math.floor((Date.now() - this.waitSince) / 1000);
  };

  // stop searching: pool membership (signed in) or the guest's own seek
  /* chessmen: stopping a search waits for the server's answer ("cmWaitAck"), which comes in order with
   * the pairing: either the search is gone and cannot be paired any more, or a game was already made and
   * opens. Until then the panel says "Cancelling…" and the tiles do nothing. Without an answer (connection
   * lost) the request is sent again every 4 s; it is harmless to repeat. reason goes to the waiting
   * statistics: cancel, other, practice, friend, switch. */
  cancelling?: { tc: string; then?: () => void; paired?: boolean };
  private cancelRetry?: number;

  /* chessmen: a guest's search between the click and the server's reply (or, arriving from the chess.men
   * site with #pool/10+5, until the connection is up): shown as waiting at once. A stop in that moment
   * waits for the seek to exist and then cancels it, so it can never run on unnoticed. */
  pendingPool?: { id: string; sent: boolean };
  private stopOnCreate?: { reason: string; then?: () => void };

  // chessmen analytics (TASK #015 phase 1B): one started and one ending (cancelled or completed) per search
  private cmSearch?: { tc: string; since: number; entry: string };
  private cmEntry = 'play_home';
  private cmStart = (tc: string) => {
    this.cmSearch = { tc, since: Date.now(), entry: this.cmEntry };
    this.cmEntry = 'play_home';
    cmTrack('matchmaking_started', { time_control: tc, entry_point: this.cmSearch.entry });
  };
  cmEnd = (event: 'matchmaking_cancelled' | 'matchmaking_completed') => {
    const s = this.cmSearch;
    if (!s) return;
    this.cmSearch = undefined;
    // chessmen (M-149): a game found with one time control becomes the home page tile of its speed
    if (event === 'matchmaking_completed' && this.extra.every(t => t === s.tc)) this.myTcs.use(s.tc);
    cmTrack(event, {
      time_control: s.tc,
      entry_point: s.entry,
      waiting_time_bucket: cmWaitBucket((Date.now() - s.since) / 1000),
    });
  };

  stopSearch = (reason: string, then?: () => void) => {
    if (this.cancelling) return;
    const own = this.ownHook();
    const member = this.poolMember;
    // chessmen: the added time controls stop too (guests: the cancel below stops all of the socket's seeks)
    const hadAdded = this.dropAllAdded();
    if (!own && !member) {
      if (hadAdded && !this.me) this.socket.send('cancel', { cm: reason });
      if (this.pendingPool?.sent) {
        this.cancelling = { tc: this.pendingPool.id, then };
        this.stopOnCreate = { reason, then };
      } else {
        this.pendingPool = undefined;
        this.cmEnd('matchmaking_cancelled');
        then?.();
      }
      this.redraw();
      return;
    }
    if (member) {
      this.poolMember = undefined;
      this.sendStop(member.id, () => this.socket.send('poolOut', { id: member.id, cm: reason }), then);
    } else this.cancelHook(own!.id, own!.clock, reason, then);
  };

  // a guest's seek, known by its id; it may not have reached the page yet (the socket brings it a moment
  // after the server's reply), so it is cancelled by id, not looked up
  private cancelHook = (hookId: string, tc: string, reason: string, then?: () => void) => {
    this.cancelledHooks.add(hookId);
    this.sendStop(tc, () => this.socket.send('cancel', { cm: reason }), then);
  };

  private sendStop = (tc: string, send: () => void, then?: () => void) => {
    this.cancelling = { tc, then };
    send();
    this.cancelRetry = window.setInterval(send, 4000);
    this.redraw();
  };

  onWaitAck = (d: { paired: boolean; url?: string }) => {
    if (!this.cancelling) return;
    window.clearInterval(this.cancelRetry);
    this.cancelRetry = undefined;
    if (d.paired) {
      // too late to cancel: the game exists. Open it (guests get its address; members get the usual
      // redirect, and the page reloads if that was lost with the connection).
      this.cancelling.paired = true;
      this.cmEnd('matchmaking_completed');
      if (d.url) location.href = d.url;
      else {
        this.askMyGame(); // chessmen: M-194
        setTimeout(() => site.reload(), 8000);
      }
    } else {
      const then = this.cancelling.then;
      this.cancelling = undefined;
      this.lastWaitAt = 0; // chessmen: M-194, stopped on purpose: no more asking
      this.waitSince = undefined;
      this.cmEnd('matchmaking_cancelled');
      then?.();
    }
    this.redraw();
  };

  // chessmen: People only (TASK #011 phase 2): without it, an AI Player may take over a search that finds no
  // person within its fallback window. Kept in a cookie on .chess.men, shared with the chess.men site (the
  // same cookie, see its js/home.js), and in this site's localStorage.
  peopleOnly = readPeopleOnly();
  togglePeopleOnly = () => {
    this.peopleOnly = !this.peopleOnly;
    writePeopleOnly(this.peopleOnly);
  };
  // a saved People only counts only while the switch is shown (chessmen.ai-fallback.notice)
  aiAllowed = (): boolean => !!this.opts.aiFallback && !(this.opts.aiNotice && this.peopleOnly);

  clickPreset = (id: string) => {
    // a second click within a moment (double click, impatient tap) is ignored: no duplicate request
    const now = Date.now();
    if (now - this.lastPresetClick < 700 || this.cancelling) return;
    this.lastPresetClick = now;
    this.waitNote = undefined;
    cmTrack('time_control_selected', { time_control: id, entry_point: 'play_home' });
    // chessmen: multi-time-control Quick Pairing: while searching, another time control is added to the
    // search, and a time control already searched is dropped (the last one dropped stops the search)
    const current = this.mainTc();
    if (!current) {
      this.waitSince = undefined;
      // chessmen: M-360, a student with an open game assignment is offered the coach's game first
      this.cmOffer.tile(id, () => this.clickPool(id));
    } else if (this.extra.includes(id)) this.dropSearch(id);
    else if (current !== id) this.addSearch(id);
    else if (!this.extra.length) this.stopSearch('cancel');
    else if (!this.pendingPool) this.promoteSearch(); // not while its seek is still on its way
  };

  // chessmen: M-360, the pool tiles under "More time controls": the coach's game is offered first too
  clickPoolOffered = (id: string) => {
    if (this.poolMember || this.mainTc()) this.clickPool(id);
    else this.cmOffer.tile(id, () => this.clickPool(id));
  };

  clickPool = (id: string) => {
    if (!this.me) {
      this.cmStart(id);
      this.pendingPool = { id, sent: true };
      xhr
        .anonPoolSeek(this.pools.find(p => p.id === id)!, this.aiAllowed())
        .then(data => {
          this.onHookCreate(data);
          this.pendingPool = undefined;
          const stop = this.stopOnCreate;
          if (stop) {
            // cancelled while the request was on its way: cancel the new seek now and wait for the ack
            this.stopOnCreate = undefined;
            this.cancelling = undefined;
            this.cancelHook(data.hook.id, id, stop.reason, stop.then);
          }
          this.redraw();
        })
        .catch(() => {
          this.pendingPool = undefined;
          this.stopOnCreate = undefined;
          this.cancelling = undefined;
          this.cmSearch = undefined; // the search never started
          this.redraw();
        });
      this.setTab('real_time');
    } else if (this.poolMember?.id === id) this.leavePool();
    else this.enterPool({ id });
    this.redraw();
  };

  enterPool = (member: PoolMember) => {
    poolRangeStorage.set(this.me?.username, member.id, member.range);
    this.setTab('pools');
    this.cmStart(member.id);
    this.poolMember = { ...member, ai: this.aiAllowed(), multi: true, aiWait: true };
    this.poolIn();
    site.mousetrap.bind(
      'esc',
      () => {
        this.leavePool();
        this.redraw();
      },
      undefined,
      false,
    );
    this.redraw();
  };

  leavePool = () => {
    if (!this.poolMember) return;
    this.dropAllAdded();
    this.socket.poolOut(this.poolMember);
    this.poolMember = undefined;
    this.cmEnd('matchmaking_cancelled'); // nothing when the search just ended in a game (already completed)
  };

  poolIn = () => {
    if (!this.poolMember || this.redirected) return;
    // chessmen: M-194, a page waking up in the background ends its search instead of starting a new one
    if (this.hiddenTooLong()) {
      if (!this.cancelling) this.stopSearch('hidden');
      return;
    }
    this.poolInStorage.fire();
    this.socket.poolIn(this.poolMember);
    const ai = this.poolMember.ai;
    this.extra.forEach(id => this.socket.poolIn({ id, ai, multi: true, aiWait: false }));
  };

  hasOngoingRealTimeGame = (requireTurn: boolean) =>
    this.data.nowPlaying.some(
      nowPlaying =>
        nowPlaying.speed !== 'correspondence' &&
        (nowPlaying.isMyTurn || !requireTurn) &&
        !nowPlaying.opponent.ai,
    );

  gameActivity = (gameId: string) => {
    if (this.data.nowPlaying.some(p => p.gameId === gameId))
      xhr.nowPlaying().then(res => {
        this.data.nowPlaying = res.nowPlaying;
        this.data.nbMyTurn = res.nbMyTurn;
        this.startWatching();
        this.redraw();
      });
  };

  private startWatching() {
    const newIds = this.data.nowPlaying.map(p => p.gameId).filter(id => !this.alreadyWatching.includes(id));
    if (newIds.length) {
      setTimeout(() => this.socket.send('startWatching', newIds.join(' ')), 2000);
      newIds.forEach(id => this.alreadyWatching.push(id));
    }
  }

  setRedirecting = () => {
    this.cmEnd('matchmaking_completed');
    this.redirecting = true;
    this.redirected = true; // chessmen: a game was found: no search is sent again from this page
    setTimeout(() => {
      this.redirecting = false;
      this.redraw();
    }, 4000);
    this.redraw();
  };

  awake = () => {
    switch (this.tab) {
      case 'real_time':
        this.hooks.setAll([]);
        this.socket.realTimeIn();
        break;
      case 'seeks':
        this.fetchSeeks();
        break;
    }
  };

  // after click on round "new opponent" button
  // also handles onboardink link for anon users
  // chessmen: set on arrival with #pool/…; the waiting panel then scrolls itself into view once (view/main.ts)
  revealWait = false;

  private readonly joinPoolFromLocationHash = () => {
    if (location.hash.startsWith('#pool/')) {
      this.revealWait = true;
      this.cmEntry = 'web_home'; // the search was started on the chess.men site
      const regex = /^#pool\/(\d+\+\d+)(?:\/(.+))?$/;
      const match = regex.exec(location.hash);
      // chessmen: #pool/10+5/people = People only, #pool/10+5/mixed = person or AI Player: the choice made on
      // the chess.men site, which then also becomes this site's choice (TASK #011 phase 2)
      const tail = match?.[2];
      const choice = tail === 'people' || tail === 'mixed' ? tail : undefined;
      if (choice && (choice === 'people') !== this.peopleOnly) this.togglePeopleOnly();
      const member: PoolMember = { id: match![1], blocking: choice ? undefined : match![2] };
      const range = poolRangeStorage.get(this.me?.username, member.id);
      if (range) member.range = range;
      if (match) {
        this.setTab('pools');
        if (this.me) this.enterPool(member);
        else {
          // chessmen: shown as waiting at once; the seek is sent as soon as the connection is up (it needs it)
          this.pendingPool = { id: member.id, sent: false };
          pubsub.after('socket.hasConnected').then(() => {
            if (this.pendingPool?.id === member.id && !this.pendingPool.sent) this.clickPool(member.id);
          });
        }
        history.replaceState(null, '', '/');
      }
    }
  };
}

// chessmen: People only, shared by the chess.men sites (TASK #011 phase 2)
const peopleOnlyCookie = 'cm_people_only';
function readPeopleOnly(): boolean {
  const m = document.cookie.match(/(?:^|; )cm_people_only=([01])/);
  if (m) return m[1] === '1';
  try {
    return localStorage.getItem('cm-people-only') === '1';
  } catch {
    return false;
  }
}
function writePeopleOnly(v: boolean): void {
  const host = location.hostname;
  const domain = host === 'chess.men' || host.endsWith('.chess.men') ? '; domain=.chess.men' : '';
  document.cookie = `${peopleOnlyCookie}=${v ? 1 : 0}${domain}; path=/; max-age=31536000; samesite=lax; secure`;
  try {
    localStorage.setItem('cm-people-only', v ? '1' : '0');
  } catch {}
}
