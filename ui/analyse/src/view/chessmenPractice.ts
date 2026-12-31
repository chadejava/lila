// chessmen: M-357, "Practice with computer" on a finished game: one clear line above the board, so that the
// computer's moves never look like the finished game going on, and "Back to the game", which ends practice and
// shows the last position of the game. Only on a real finished game: not in a study, not on the empty analysis
// board. Practice moves stay in the browser, as before: they are never saved into the game.

import { h, type VNode } from 'snabbdom';

import { cmShowBoard } from 'lib/chat/chessmenGameAi';
import { dispatchChessgroundResize } from 'lib/chessgroundResize';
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

// the board moves down by the line's real height (one line on a computer, two or three beside a small board)
const fit = (bar: HTMLElement) => {
  const board = bar.parentElement;
  if (!board) return;
  const room = `${bar.offsetHeight + 8}px`;
  if (board.style.marginTop === room) return;
  board.style.marginTop = room;
  requestAnimationFrame(() => dispatchChessgroundResize());
};
window.addEventListener('resize', () => {
  const bar = document.querySelector<HTMLElement>('.cm-practice__bar');
  if (bar) fit(bar);
});

export const cmPracticeBar = (ctrl: AnalyseCtrl): VNode =>
  h(
    'div.cm-practice__bar',
    {
      attrs: { role: 'status' },
      hook: {
        insert: v => fit(v.elm as HTMLElement),
        postpatch: (_, v) => fit(v.elm as HTMLElement),
        destroy: v => {
          const board = (v.elm as HTMLElement).parentElement;
          if (board) board.style.marginTop = '';
        },
      },
    },
    [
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
    ],
  );
