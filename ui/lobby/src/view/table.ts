import { h } from 'snabbdom';

import { bind, hl } from 'lib/view';

import type LobbyController from '@/ctrl';
import type { IconName } from './chessmenIcons';
import { icon } from './main';

// chessmen: two equal cards under the play card. The lobby game button moved to
// "More time controls" (custom game); player and game counters are not shown.
type CardInfo = { gameType: 'friend' | 'ai'; icon: IconName; title: string; text: string; disabled: boolean };

export default function table(ctrl: LobbyController) {
  const busy = ctrl.hasOngoingRealTimeGame(true);
  const cards: CardInfo[] = [
    {
      gameType: 'friend',
      icon: 'link',
      title: i18n.site.challengeAFriend,
      text: 'Share a link or scan a QR code.',
      disabled: busy,
    },
    {
      gameType: 'ai',
      icon: 'bot',
      title: 'Play against AI',
      text: 'Practice against computer opponents.',
      disabled: busy,
    },
  ];
  return hl('div.lobby__table.cm-secondary', cards.map(card));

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
