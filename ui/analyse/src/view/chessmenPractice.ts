// chessmen: M-357, "Practice with computer" on a finished game: one clear line above the board, so that the
// computer's moves never look like the finished game going on, and "Back to the game", which ends practice and
// shows the last position of the game. Only on a real finished game: not in a study, not on the empty analysis
// board. Practice moves stay in the browser, as before: they are never saved into the game.

import { h, type VNode } from 'snabbdom';

import { cmShowBoard } from 'lib/chat/chessmenGameAi';
import { playable } from 'lib/game';

import type AnalyseCtrl from '../ctrl';

const texts = {
  en: {
    line: 'The game is over. You are practicing against the computer.',
    back: 'Back to the game',
  },
  id: {
    line: 'Permainan sudah selesai. Anda sedang berlatih melawan komputer.',
    back: 'Kembali ke permainan',
  },
};

const t = () => texts[document.documentElement.lang?.startsWith('id') ? 'id' : 'en'];

export const cmPracticeShown = (ctrl: AnalyseCtrl): boolean =>
  !!ctrl.practice && !ctrl.study && !ctrl.synthetic && !playable(ctrl.data);

// when practice starts, a board out of sight (a phone, scrolled down to the tabs) comes into view
let wasShown = false;
export const cmPracticeTrack = (shown: boolean): void => {
  if (shown && !wasShown) requestAnimationFrame(cmShowBoard);
  wasShown = shown;
};

export const cmPracticeBar = (ctrl: AnalyseCtrl): VNode =>
  h('div.cm-practice__bar', { attrs: { role: 'status' } }, [
    h('span.cm-practice__line', t().line),
    h(
      'button.button.button-thin.cm-practice__back',
      {
        attrs: { type: 'button' },
        on: {
          click: () => {
            ctrl.togglePractice(false);
            ctrl.jumpToMain(ctrl.mainline[ctrl.mainline.length - 1].ply);
            ctrl.redraw();
          },
        },
      },
      t().back,
    ),
  ]);
