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
    renderSearching(ctrl),
    h(
      'button.cm-more-toggle',
      {
        attrs: { type: 'button', 'aria-expanded': ctrl.moreOpen ? 'true' : 'false', 'aria-controls': 'cm-more' },
        class: { open: ctrl.moreOpen },
        hook: bind('click', ctrl.toggleMore, ctrl.redraw),
      },
      [h('span', cmText(ctrl, 'play.moreTimeControls', 'More time controls')), icon('chevronDown')],
    ),
    ctrl.moreOpen ? div('#cm-more.cm-more', renderLobby(ctrl)) : null,
  ]);
}

// chessmen: our texts in the visitor's language, sent by the server (ChessmenUi.lobbyText)
export const cmText = (ctrl: LobbyController, key: string, fallback: string): string =>
  ctrl.opts.cmText?.[key] ?? fallback;

// the preset the player is waiting on: pool membership (signed in) or own seek (guest)
const waitingOn = (ctrl: LobbyController): string | undefined =>
  ctrl.poolMember?.id ?? ctrl.ownHook()?.clock;

function renderPresets(ctrl: LobbyController) {
  const waiting = waitingOn(ctrl);
  return div(
    '.cm-presets',
    { attrs: { role: 'group', 'aria-label': cmText(ctrl, 'play.timeControls', 'Time controls') } },
    presets.map(p => {
      const active = waiting === p.id;
      return h(
        'button.cm-preset',
        {
          attrs: {
            type: 'button',
            'data-id': p.id,
            'aria-pressed': active ? 'true' : 'false',
            disabled: !!ctrl.redirecting,
          },
          class: { active, dim: !!waiting && !active },
          hook: bind('click', () => ctrl.clickPreset(p.id), ctrl.redraw),
        },
        [
          icon(p.icon),
          h('span.cm-preset__name', i18n.site[p.speed]),
          h('span.cm-preset__clock', p.id),
          active ? h('span.cm-preset__wait', [spinner(), h('span', cmText(ctrl, 'play.cancel', 'Cancel'))]) : null,
        ],
      );
    }),
  );
}

function renderSearching(ctrl: LobbyController) {
  const waiting = waitingOn(ctrl);
  return h(
    'p.cm-searching',
    { attrs: { role: 'status', 'aria-live': 'polite' } },
    waiting
      ? [
          cmText(ctrl, 'play.looking', 'Looking for an opponent ({0})…').replace('{0}', waiting) + ' ',
          h(
            'button.cm-link-button',
            { attrs: { type: 'button' }, hook: bind('click', () => ctrl.clickPreset(waiting), ctrl.redraw) },
            cmText(ctrl, 'play.cancel', 'Cancel'),
          ),
        ]
      : [],
  );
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
