import { myUserId } from 'lib';
import standaloneChat from 'lib/chat/standalone';
import { finished, type TourPlayer } from 'lib/game';
import { setClockWidget } from 'lib/game/clock/clockWidget';
import menuHover from 'lib/menuHover';
import { pubsub } from 'lib/pubsub';
import { wsConnect, wsDestroy } from 'lib/socket';
import { storage } from 'lib/storage';
import { alert, mountApp } from 'lib/view';
import { text as xhrText } from 'lib/xhr';

import RoundController from './ctrl';
import type { RoundData, RoundOpts, SocketInEvents } from './interfaces';
import { tourStandingCtrl, type TourStandingCtrl } from './tourStanding';
import { chessmenGameAi, cmShowBoard } from 'lib/chat/chessmenGameAi'; // chessmen: M-316, M-321
import { chessmenGameTitle } from 'lib/chessmenGameTitle'; // chessmen: M-351
import { uciToMove } from '@lichess-org/chessground/util';
import { Chess } from 'chessops/chess';
import { makeFen, parseFen } from 'chessops/fen';
import { parseUci } from 'chessops/util';
import { main as view } from './view/main';

export async function initModule(opts: RoundOpts): Promise<RoundController> {
  await site.asset.loadPieces;
  return opts.data.local ? app(opts) : boot(opts, app);
}

async function app(opts: RoundOpts): Promise<RoundController> {
  const ctrl = mountApp({
    el: (opts.element ?? document.querySelector('.round__app')) as HTMLElement,
    makeCtrl: redraw => new RoundController(opts, redraw),
    view,
  });

  window.addEventListener('resize', () => {
    ctrl.redraw(); // col1 / col2+ transition
    ctrl.autoScroll();
  });

  if (ctrl.isPlaying()) menuHover();

  site.sound.preloadBoardSounds();

  return ctrl;
}

async function boot(
  opts: RoundOpts,
  roundMain: (opts: RoundOpts) => Promise<RoundController>,
): Promise<RoundController> {
  const { data, chat } = opts;

  if (data.tournament) document.body.dataset.tournamentId = data.tournament.id;
  const socketUrl = data.player.spectator
    ? `/watch/${data.game.id}/${data.player.color}/v6`
    : `/play/${data.game.id}${data.player.id}/v6`;

  opts.socketSend = wsConnect(socketUrl, data.player.version, {
    options: { reloadOnResume: true },
    params: { userTv: data.userTv?.id },
    receive<K extends keyof SocketInEvents>(t: K, d: Parameters<SocketInEvents[K]>) {
      round.socketReceive(t, d);
    },
    events: {
      tvSelect({ channel, player }: TVOptions) {
        if (data.tv?.channel === channel) site.reload();
        else
          $(`.tv-channels .${channel} .champion`).html(
            player
              ? [player.title, player.name, data.pref.ratings ? player.rating : '']
                  .filter(Boolean)
                  .join('&nbsp')
              : 'Anonymous',
          );
      },
      endData() {
        xhrText(`/${data.tv ? 'tv' : 'game'}/${data.game.id}/${data.player.color}/sides`).then(html => {
          const $html = $(html);
          const $meta = $html.find('.game__meta');
          $meta.length && $('.game__meta').replaceWith($meta);
          $('.crosstable').replaceWith($html.find('.crosstable'));
          startTournamentClock();
          pubsub.emit('content-loaded');
        });
      },
      tourStanding(s: TourPlayer[]) {
        const chatInstance = chat?.plugin && chat?.instance;
        if (chatInstance) {
          (chat.plugin as TourStandingCtrl).set(s);
          chatInstance.redraw();
        }
      },
    },
  }).send;

  const startTournamentClock = () => {
    if (data.tournament)
      $('.game__tournament .clock').each(function (this: HTMLElement) {
        setClockWidget(this, {
          time: parseFloat(this.dataset.time!),
        });
      });
  };

  const getPresetGroup = (d: RoundData) => {
    if (d.player.spectator) return undefined;
    if (finished(d)) return 'end';
    if (d.steps.length < 6) return 'start';
    return undefined;
  };

  const ctrl = await roundMain(opts);
  const round = { socketReceive: ctrl.socket.receive, moveOn: ctrl.moveOn };

  // chessmen: M-351, the player's own title and the pencil on the game page (also without a chat).
  // M-368: also on /game/<id>/<color>, where the player is a watcher (My games links there): the chess.men site
  // answers "mine" only when the signed-in member played this game
  const cmTitleMenu = document.querySelector<HTMLElement>('#top [data-cm-menu]')?.dataset.cmMenu;
  const cmMe = myUserId();
  if (cmTitleMenu && cmMe) chessmenGameTitle(cmTitleMenu, data.game.id, cmMe);

  if (chat) {
    if (data.tournament?.top) {
      chat.plugin = tourStandingCtrl(data.tournament.top, data.tournament.team, i18n.site.standings);
    } else if (!data.simul && !data.swiss) {
      chat.preset = getPresetGroup(data);
      chat.enhance = { plies: true };
    }
    // chessmen: M-316, the Chessmen AI tab on a finished game of one's own (hidden until chess.men says it is on)
    const cmMenu = document.querySelector<HTMLElement>('#top [data-cm-menu]')?.dataset.cmMenu;
    const me = myUserId();
    if (!chat.plugin && chat.noteId && finished(data) && cmMenu && me)
      chat.plugin = chessmenGameAi(cmMenu, data.game.id, me, {
        jump: ply => ctrl.userJump(ply),
        // M-321: the round page has no side lines: the board shows the idea's position, framed, until a move of the game
        idea: idea => {
          const step = ctrl.data.steps.find(s => s.ply === idea.from - 1);
          const pos = step && parseFen(step.fen).chain(setup => Chess.fromSetup(setup));
          if (!pos?.isOk) return;
          const chess = pos.value;
          for (const uci of idea.ucis) {
            const move = parseUci(uci);
            if (!move || !chess.isLegal(move)) return;
            chess.play(move);
          }
          ctrl.chessground.set({
            fen: makeFen(chess.toSetup()),
            lastMove: uciToMove(idea.ucis[idea.ucis.length - 1]),
            check: chess.isCheck(),
            turnColor: chess.turn,
            movable: { color: undefined },
          });
          ctrl.cmIdea = idea;
          ctrl.redraw();
          cmShowBoard();
        },
      });
    if (chat.noteId && (chat.noteAge || 0) < 10) chat.noteText = '';
    chat.instance = standaloneChat(chat);
    if (!data.tournament && !data.simul && !data.swiss) {
      opts.onChange = (d: RoundData) => chat.instance!.preset.setGroup(getPresetGroup(d));
      if (myUserId())
        chat.instance.listenToIncoming(line => {
          if (
            line.u === 'lichess' &&
            (startsWithPrefix(line.t, 'warning') || startsWithPrefix(line.t, 'reminder'))
          )
            alert(line.t);
        });
    }
  }

  startTournamentClock();
  $('#round-toggle-autoswitch')
    .on('change', round.moveOn.toggle)
    .prop('checked', round.moveOn.get())
    .on('click', 'a', () => {
      site.unload.expected = true;
      return true;
    });

  if (location.pathname.lastIndexOf('/round-next/', 0) === 0) {
    history.replaceState(null, '', '/game/' + data.game.id);
  }

  $('#zentog').on('click', () => pubsub.emit('zen'));
  storage.make('reload-round-tabs').listen(site.reload);

  if (!data.player.spectator && location.hostname !== (document as any)['Location'.toLowerCase()].hostname) {
    alert(`Games cannot be played through a web proxy. Please use ${location.hostname} instead.`);
    wsDestroy();
  }
  return ctrl;
}

const startsWithPrefix = (t: string, prefix: string) =>
  t.toLowerCase().startsWith(`${prefix}, ${myUserId()}`);

type TVOptions = {
  channel: string;
  gameId: string;
  color: Color;
  player?: { title?: string; name: string; rating?: number };
};
