import { h } from 'snabbdom';

import { bind, hl } from 'lib/view';

import type LobbyController from '@/ctrl';
import type { IconName } from './chessmenIcons';
import { countupText } from './countup';
import { cmText, icon } from './main';

// chessmen: two equal cards under the play card. The lobby game button moved to
// "More time controls" (custom game); player and game counters are not shown.
// Without a server-side AI Player (fishnet), that card is "under development".
// Wording: docs/UX_TERMINOLOGY.md ("Play with Artificial Intelligence", never "against the computer").
type CardInfo = { gameType: 'friend' | 'ai'; icon: IconName; title: string; text: string; disabled: boolean };

export default function table(ctrl: LobbyController) {
  const busy = ctrl.hasOngoingRealTimeGame(true);
  const friend: CardInfo = {
    gameType: 'friend',
    icon: 'link',
    title: i18n.site.challengeAFriend,
    text: cmText(ctrl, 'play.friendText', 'Share a link or scan a QR code.'),
    disabled: busy,
  };
  const ai: CardInfo = {
    gameType: 'ai',
    icon: 'bot',
    title: cmText(ctrl, 'play.aiTitle', 'Play with Artificial Intelligence'),
    text: cmText(ctrl, 'play.aiText', 'Choose an AI Playing Strength and play.'),
    disabled: busy,
  };
  // TASK #005 phase 2b.1: inside the play card, under the time controls. The computer card only when it
  // exists, or as "under development" when chessmen.home-wip is on (aiWipSince is then sent).
  return hl('div.lobby__table.cm-secondary', [
    h(
      'button.cm-play-link.lobby__start__button--friend',
      {
        attrs: { type: 'button', 'aria-disabled': busy ? 'true' : 'false' },
        class: { disabled: busy },
        hook: busy ? {} : bind('click', () => ctrl.setupCtrl.openModal('friend'), ctrl.redraw),
      },
      [icon('link'), h('span', friend.title)],
    ),
    ctrl.opts.aiOpponent
      ? card(ai)
      : ctrl.opts.aiWipSince
        ? wipCard(ai, ctrl.opts.aiWipSince, cmText(ctrl, 'wip.underDevelopment', 'Under development'))
        : null,
  ]);

  function card({ gameType, icon: iconName, title, text, disabled }: CardInfo) {
    return h(
      `button.cm-option.lobby__start__button--${gameType}`,
      {
        attrs: { type: 'button', 'aria-disabled': disabled ? 'true' : 'false' },
        class: { disabled },
        hook: disabled ? {} : bind('click', () => ctrl.setupCtrl.openModal(gameType), ctrl.redraw),
      },
      [
        icon(iconName, 'span.cm-option__icon'),
        h('span.cm-option__text', [h('span.cm-option__title', title), h('span.cm-option__sub', text)]),
      ],
    );
  }
}

// same markup as ChessmenUi.wipCard / underDevelopment
function wipCard({ icon: iconName, title, text }: CardInfo, since: string, wipText: string) {
  return h('div.cm-wip-card', { attrs: { 'aria-disabled': 'true' } }, [
    icon(iconName, 'span.cm-option__icon'),
    h('span.cm-option__text', [
      h('span.cm-option__title', title),
      h('span.cm-option__sub', text),
      h('span.cm-wip', [
        icon('clock', 'span.cm-wip__icon'),
        h('span', wipText + ' '),
        h('span.cm-countup', { attrs: { 'data-since': since } }, countupText(since)),
      ]),
    ]),
  ]);
}
