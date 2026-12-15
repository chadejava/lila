import { idRegex } from 'lib/game';
import { pubsub } from 'lib/pubsub';
import { wsConnect, wsPingInterval } from 'lib/socket';
import * as xhr from 'lib/xhr';

import type { LobbyOpts } from './interfaces';
import main from './main';
import { startCountups } from './view/countup';
import { startFriendCard } from './view/main';
import { startHomeTabs } from './view/homeTabs';
import { startPracticeRefresh } from './view/practiceRefresh';

export function initModule(opts: LobbyOpts) {
  opts.appElement = document.querySelector('.lobby__app') as HTMLElement;
  opts.tableElement = document.querySelector('.lobby__table') as HTMLElement;
  opts.pools = [
    // mirrors modules/pool/src/main/PoolList.scala
    { id: '1+0', lim: 1, inc: 0 },
    { id: '2+1', lim: 2, inc: 1 },
    { id: '3+0', lim: 3, inc: 0 },
    { id: '3+2', lim: 3, inc: 2 },
    { id: '5+0', lim: 5, inc: 0 },
    { id: '5+3', lim: 5, inc: 3 },
    { id: '10+0', lim: 10, inc: 0 },
    { id: '10+5', lim: 10, inc: 5 },
    { id: '15+10', lim: 15, inc: 10 },
    { id: '25+5', lim: 25, inc: 5 }, // chessmen: instead of 30+0
    { id: '30+20', lim: 30, inc: 20 },
  ];

  opts.socketSend = wsConnect('/lobby/socket/v5', false, {
    options: { reloadOnResume: true },
    receive: (t: string, d: any) => lobbyCtrl.socket.receive(t, d),
    events: {
      n(_: string, msg: any) {
        lobbyCtrl.spreadPlayersNumber?.(msg.d);
        setTimeout(() => lobbyCtrl.spreadGamesNumber?.(msg.r), wsPingInterval() / 2);
      },
      reload_timeline() {
        xhr.text('/timeline').then(html => {
          $('.timeline').html(html);
          pubsub.emit('content-loaded');
        });
      },
      featured(o: { html: string }) {
        const $tv = $('.lobby__tv');
        const $game = $tv.find('.mini-game');
        if ($game.length) $game.replaceWith(o.html);
        else $tv.append(o.html);
        pubsub.emit('content-loaded');
      },
      redirect(e: RedirectTo) {
        lobbyCtrl.setRedirecting();
        lobbyCtrl.leavePool();
        site.redirect(e, true);
        return true;
      },
      fen(e: any) {
        lobbyCtrl.gameActivity(e.id);
      },
    },
  }).send;
  pubsub.after('socket.hasConnected').then(() => {
    const gameId = new URLSearchParams(location.search).get('hook_like');
    if (!gameId || !idRegex.test(gameId)) return;
    const { ratingMin, ratingMax } = lobbyCtrl.setupCtrl.makeSetupStore('hook')();
    xhr
      .json(
        xhr.url(`/setup/hook/${site.sri}/like/${gameId}`, {
          deltaMin: ratingMin,
          deltaMax: ratingMax,
          // chessmen: an AI Player may take over unless the player chose People only (TASK #011)
          ...(lobbyCtrl.aiAllowed() ? { ai: '1' } : {}),
        }),
        {
        method: 'post',
      })
      .then(lobbyCtrl.onHookCreate);
    lobbyCtrl.setTab('real_time');
    history.replaceState(null, '', '/');
  });

  const lobbyCtrl = main(opts);
  startFriendCard(lobbyCtrl); // chessmen: the Challenge a friend card
  startCountups(); // chessmen: "under development" timers on the home page
  startHomeTabs(); // chessmen: Practice / Play tabs on phones
  startPracticeRefresh(); // chessmen: a new winning position every minute (paused on hover)
}
