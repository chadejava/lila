import { hl, type VNode, bind } from 'lib/view';

import { type Mode, PaneCtrl } from './interfaces';

export class LinksCtrl extends PaneCtrl {
  render = (): VNode => {
    const modeCfg = this.modeCfg;
    // chessmen: M-127, the gear is only how it looks and sounds: no profile, inbox, preferences, sign-out or language
    // links (the person menu has the account items; the settings page stays, the chess.men gear links to it)
    return hl('div', [
      hl('div.subs', [
        hl('button.sub', modeCfg('sound'), i18n.site.sound),
        hl('button.sub', modeCfg('theme'), i18n.site.theme),
        hl('button.sub', modeCfg('board'), i18n.site.board),
        hl('button.sub', modeCfg('piece'), i18n.site.pieceSet),
      ]),
      this.root.ping.render(),
    ]);
  };

  private readonly modeCfg = (m: Mode) => ({ hook: bind('click', () => this.root.setMode(m)) });
}
