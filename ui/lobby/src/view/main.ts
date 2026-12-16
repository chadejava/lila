import { h, type VNode, type VNodeData } from 'snabbdom';

import { bind, div, spinnerVdom as spinner } from 'lib/view';

import type LobbyController from '../ctrl';
import { iconSvg, type IconName } from './chessmenIcons';
import renderSeeks from './correspondence';
import renderPlaying from './playing';
import * as renderPools from './pools';
import renderRealTime from './realTime/main';
import renderTabs from './tabs';

// chessmen: the home page play card shows four time-control presets; the full lobby
// (all pools, custom game, lobby list, correspondence) is behind "More time controls".
type Preset = { id: string; speed: 'bullet' | 'blitz' | 'rapid' | 'classical'; icon: IconName };

export const presets: Preset[] = [
  // longest first, all with increment: our philosophy is to enjoy the game
  { id: '25+5', speed: 'classical', icon: 'hourglass' },
  { id: '10+5', speed: 'rapid', icon: 'timer' },
  { id: '5+3', speed: 'blitz', icon: 'flame' },
  { id: '2+1', speed: 'bullet', icon: 'zap' },
];

export const icon = (name: IconName, sel = 'span.cm-icon-wrap'): VNode =>
  h(sel, { props: { innerHTML: iconSvg(name) } });

export default function (ctrl: LobbyController) {
  return div(`.lobby__app.cm-app.lobby__app-${ctrl.tab}`, [
    renderPresets(ctrl),
    renderMixed(ctrl),
    renderSearching(ctrl),
    // chessmen: Challenge a friend has its own card (startFriendCard), More time controls takes the full width
    div('.cm-play-actions', [
      h(
        'button.cm-more-toggle',
        {
          attrs: { type: 'button', 'aria-expanded': ctrl.moreOpen ? 'true' : 'false', 'aria-controls': 'cm-more' },
          class: { open: ctrl.moreOpen },
          hook: bind('click', ctrl.toggleMore, ctrl.redraw),
        },
        [h('span', cmText(ctrl, 'play.moreTimeControls', 'More time controls')), icon('chevronDown')],
      ),
    ]),
    ctrl.moreOpen ? div('#cm-more.cm-more', renderLobby(ctrl)) : null,
  ]);
}

/* chessmen: the "Challenge a friend" card of the home page (ChessmenUi.friendCard, server-rendered, under the
 * practice card). Opens the friend dialog; a running search is stopped first, as from the waiting panel. */
export function startFriendCard(ctrl: LobbyController): void {
  const button = document.querySelector<HTMLButtonElement>('.cm-friend__start');
  if (!button) return;
  if (ctrl.hasOngoingRealTimeGame(true)) {
    button.setAttribute('aria-disabled', 'true');
    return;
  }
  button.disabled = false;
  button.addEventListener('click', () => {
    const open = () => {
      ctrl.setupCtrl.openModal('friend');
      ctrl.redraw();
    };
    if (waitingOn(ctrl)) ctrl.stopSearch('friend', open);
    else open();
  });
}

// chessmen: Quick Pairing may give an AI Player (TASK #011 phase 2): said before searching, with People only
function renderMixed(ctrl: LobbyController) {
  if (!ctrl.opts.aiFallback || !ctrl.opts.aiNotice) return null; // hidden unless chessmen.ai-fallback.notice
  const waiting = !!waitingOn(ctrl);
  return div('.cm-mixed', [
    ctrl.peopleOnly
      ? null
      : h(
          'p.cm-mixed__note',
          cmText(ctrl, 'play.mixed.note', "Your opponent may be a person or an AI Player. You'll see which after the game."),
        ),
    h('label.cm-mixed__people', [
      h('input', {
        attrs: { type: 'checkbox', checked: ctrl.peopleOnly, disabled: waiting },
        hook: bind('change', ctrl.togglePeopleOnly, ctrl.redraw),
      }),
      h('span', cmText(ctrl, 'play.mixed.peopleOnly', 'People only')),
    ]),
  ]);
}

// chessmen: our texts in the visitor's language, sent by the server (ChessmenUi.lobbyText)
export const cmText = (ctrl: LobbyController, key: string, fallback: string): string =>
  ctrl.opts.cmText?.[key] ?? fallback;

// the preset the player is waiting on: pool membership (signed in) or own seek (guest)
// chessmen: the main one of the time controls searched (multi-time-control Quick Pairing)
const waitingOn = (ctrl: LobbyController): string | undefined => ctrl.mainTc();

function renderPresets(ctrl: LobbyController) {
  const waiting = waitingOn(ctrl);
  const searched = ctrl.searchTcs();
  return div(
    '.cm-presets',
    { attrs: { role: 'group', 'aria-label': cmText(ctrl, 'play.timeControls', 'Time controls') } },
    presets.map(p => {
      const active = searched.includes(p.id);
      return h(
        'button.cm-preset',
        {
          attrs: {
            type: 'button',
            'data-id': p.id,
            'aria-pressed': active ? 'true' : 'false',
            disabled: !!ctrl.redirecting || !!ctrl.cancelling,
          },
          class: { active, addable: !!waiting && !active },
          hook: bind('click', () => ctrl.clickPreset(p.id), ctrl.redraw),
        },
        [
          icon(p.icon),
          h('span.cm-preset__name', i18n.site[p.speed]),
          h('span.cm-preset__clock', p.id),
          active
            ? h('span.cm-preset__wait', [spinner(), h('span', cmText(ctrl, 'play.cancel', 'Cancel'))])
            : waiting
              ? h('span.cm-preset__wait.cm-preset__add', '+ ' + cmText(ctrl, 'play.add', 'Add'))
              : null,
        ],
      );
    }),
  );
}

// chessmen: the waiting panel (TASK #005 phase 2b). It changes with the time waited; it shows only what the
// page really knows: the time control, the time waited, and the player's own options. No player counts, no
// ratings or rating ranges, no promise that the search widens. Room for a future "Play against the computer"
// option in renderWaitOptions, once it exists.
const mmss = (sec: number) =>
  `${String(Math.floor(sec / 60)).padStart(2, '0')}:${String(sec % 60).padStart(2, '0')}`;

const waitStage = (sec: number): number => (sec < 15 ? 0 : sec < 30 ? 1 : sec < 60 ? 2 : 3);

const tcLine = (id: string) => {
  const preset = presets.find(p => p.id === id);
  return preset ? `${i18n.site[preset.speed]} · ${id}` : id;
};

// chessmen: all time controls searched at once (multi-time-control Quick Pairing)
const tcsLine = (ids: string[]) =>
  ids.length < 2
    ? tcLine(ids[0] ?? '')
    : ids
        .map(id => {
          const preset = presets.find(p => p.id === id);
          return preset ? `${i18n.site[preset.speed]} ${id}` : id;
        })
        .join('  ·  ');

function renderSearching(ctrl: LobbyController) {
  const waiting = waitingOn(ctrl);
  const t = (key: string, fallback: string) => cmText(ctrl, key, fallback);
  const c = ctrl.cancelling;
  if (c && !c.paired)
    return div('.cm-wait.cancelling', { attrs: { role: 'status', 'aria-live': 'polite' } }, [
      h('p.cm-wait__title', t('play.wait.cancelling', 'Cancelling…')),
      h('p.cm-wait__tc', tcLine(c.tc)),
    ]);
  const sec = ctrl.waitSeconds(!!waiting && !ctrl.redirecting);
  if ((ctrl.redirecting && waiting) || c?.paired)
    return div('.cm-wait.found', { attrs: { role: 'status', 'aria-live': 'polite' } }, [
      h('p.cm-wait__title', t('play.wait.found', 'Opponent found. Starting the game…')),
    ]);
  if (!waiting || sec === undefined)
    return div(
      '.cm-wait-note',
      { attrs: { role: 'status', 'aria-live': 'polite' } },
      ctrl.waitNote === 'pickOther'
        ? [t('play.wait.pickOther', 'Search stopped. Choose another time control.')]
        : [],
    );
  const stage = waitStage(sec);
  const title = [
    t('play.wait.finding', 'Finding an opponent…'),
    t('play.wait.still', 'Still looking for an opponent…'),
    t('play.wait.longer', 'Finding an opponent is taking a little longer.'),
    t('play.wait.elsewhere', 'Would you like to do something else while you wait?'),
  ][stage];
  // arriving from a chess.men link (#pool/…): make sure the panel and its Cancel button are on screen
  const reveal = (vnode: VNode) => {
    if (!ctrl.revealWait) return;
    ctrl.revealWait = false;
    (vnode.elm as HTMLElement).scrollIntoView({ block: 'nearest' });
  };
  return div('.cm-wait', { class: { long: stage >= 2 }, hook: { insert: reveal } }, [
    // the title is announced only when it changes (aria-live), not every second
    h('p.cm-wait__title', { attrs: { role: 'status', 'aria-live': 'polite' } }, title),
    h('p.cm-wait__tc', tcsLine(ctrl.searchTcs())),
    h(
      'p.cm-wait__time',
      { attrs: { 'aria-hidden': 'true' } },
      t('play.wait.waiting', 'Waiting {0}').replace('{0}', mmss(sec)),
    ),
    stage >= 2 && ctrl.waitKept < stage ? renderWaitOptions(ctrl, stage) : null,
    // chessmen: most players don't know they may search several time controls at once
    ctrl.searchTcs().length < presets.length
      ? h(
          'p.cm-wait__hint.cm-wait__add-hint',
          t(
            'play.wait.addMore',
            'Tip: add another time control above to find a game sooner. You play the first game found; the other searches stop.',
          ),
        )
      : null,
    h(
      'button.button.button-empty.cm-wait__cancel',
      { attrs: { type: 'button' }, hook: bind('click', () => ctrl.stopSearch('cancel'), ctrl.redraw) },
      t('play.cancel', 'Cancel'),
    ),
  ]);
}

function renderWaitOptions(ctrl: LobbyController, stage: number) {
  const t = (key: string, fallback: string) => cmText(ctrl, key, fallback);
  const btn = (label: string, action: () => void, primary = false) =>
    h(
      `button.button${primary ? '' : '.button-metal'}.cm-wait__option`,
      { attrs: { type: 'button' }, hook: bind('click', action, ctrl.redraw) },
      label,
    );
  const keep = btn(t('play.wait.keep', 'Keep waiting'), () => (ctrl.waitKept = stage), true);
  // chessmen: with several time controls searched at once, "another time control" adds one instead of
  // stopping the search: the tip below the options says how
  const other = btn(t('play.wait.other', 'Try another time control'), () => (ctrl.waitKept = stage));
  const practice = btn(t('play.wait.practice', 'Practice an endgame'), () =>
    ctrl.stopSearch('practice', () => (location.href = '/position/next?goal=win')),
  );
  const friend = btn(t('play.wait.friend', 'Challenge a friend'), () =>
    ctrl.stopSearch('friend', () => ctrl.setupCtrl.openModal('friend')),
  );
  return div('.cm-wait__options', [
    div('.cm-wait__buttons', stage === 2 ? [keep, other, practice] : [keep, practice, friend]),
    h('p.cm-wait__hint', t('play.wait.stops', 'Practicing or challenging a friend stops the search.')),
  ]);
}

function renderLobby(ctrl: LobbyController) {
  let body;
  let data: VNodeData = {};
  const redirBlock = ctrl.redirecting && ctrl.tab !== 'pools';
  if (redirBlock) body = spinner();
  else
    switch (ctrl.tab) {
      case 'pools':
        body = renderPools.render(ctrl);
        data = { hook: renderPools.hooks(ctrl) };
        break;
      case 'real_time':
        body = renderRealTime(ctrl);
        break;
      case 'seeks':
        body = renderSeeks(ctrl);
        break;
      case 'now_playing':
        body = renderPlaying(ctrl);
        break;
    }
  const contentKey = ctrl.tab === 'real_time' ? `${ctrl.tab}-${ctrl.mode}` : ctrl.tab;
  return [
    div('.tabs-horiz', { role: 'tablist' }, renderTabs(ctrl)),
    div(`.lobby__app__content.lck-${contentKey}.l${redirBlock ? 'redir' : ctrl.tab}`, data, body),
  ];
}
