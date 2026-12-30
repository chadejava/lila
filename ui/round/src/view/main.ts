import { render as renderKeyboardMove } from 'keyboard-move';
import { cmIdeaBar, cmIdeaTrack } from 'lib/chat/chessmenGameAi'; // chessmen: M-321
import { renderVoiceBar } from 'voice';

import { displayColumns, isTouchDevice } from 'lib/device';
import { playable } from 'lib/game';
import { renderMaterialDiffs } from 'lib/game/view/material';
import { storage } from 'lib/storage';
import { type VNode, hl, bind } from 'lib/view';
import { renderBlindfoldToggle } from 'lib/view/blindfold';
import stepwiseScroll from 'lib/view/stepwiseScroll';

import crazyView from '../crazy/crazyView';
import type RoundController from '../ctrl';
import { render as renderGround } from '../ground';
import { next, prev } from '../keyboard';
import { renderTable } from './table';

export function main(ctrl: RoundController): VNode {
  if (ctrl.nvui) return ctrl.nvui.render();

  const d = ctrl.data;
  const topColor = d[ctrl.flip ? 'player' : 'opponent'].color;
  const bottomColor = d[ctrl.flip ? 'opponent' : 'player'].color;
  const pending = ctrl.pendingStep();
  const materialDiffs = renderMaterialDiffs(
    d.pref.showCaptured,
    ctrl.flip ? d.opponent.color : d.player.color,
    pending ? pending.fen : ctrl.stepAt(ctrl.ply).fen,
    !!(d.player.checks || d.opponent.checks), // showChecks
    d.steps,
    ctrl.ply,
  );
  const hideBoard = d.player.blindfold && playable(d);

  cmIdeaTrack(!!ctrl.cmIdea); // chessmen: M-321, the board is measured again when its idea frame comes or goes
  return hl(
    'div.round__app.variant-' + d.game.variant.key,
    {
      class: {
        'swap-clock': isTouchDevice() && displayColumns() === 1 && storage.boolean('swapClock').get(),
      },
    },
    [
      renderBlindfoldToggle(ctrl.blindfold),
      hl(
        'div.round__app__board.main-board' + (hideBoard ? '.blindfold' : ''),
        {
          class: { 'cm-idea': !!ctrl.cmIdea }, // chessmen: M-321
          hook:
            'ontouchstart' in window || !storage.boolean('scrollMoves').getOrDefault(true)
              ? undefined
              : bind(
                  'wheel',
                  stepwiseScroll(
                    e => {
                      if (e.deltaY > 0) next(ctrl);
                      else if (e.deltaY < 0) prev(ctrl);
                      ctrl.redraw();
                    },
                    () => ctrl.isPlaying(),
                  ),
                  undefined,
                  false,
                ),
        },
        [
          renderGround(ctrl),
          ctrl.promotion.view(d.game.variant.key === 'antichess'),
          ctrl.cmIdea && cmIdeaBar(ctrl.cmIdea, () => ctrl.userJump(ctrl.cmIdea!.from)), // chessmen: M-321
        ],
      ),
      ctrl.voiceMove && renderVoiceBar(ctrl.voiceMove.ctrl, ctrl.redraw),
      crazyView(ctrl, topColor, 'top') || materialDiffs[0],
      renderTable(ctrl),
      crazyView(ctrl, bottomColor, 'bottom') || materialDiffs[1],
      ctrl.keyboardMove && renderKeyboardMove(ctrl.keyboardMove),
    ],
  );
}

export function endGameView(): void {
  const $body = $('body');
  if ($body.hasClass('zen-auto') && $body.hasClass('zen')) {
    $body.toggleClass('zen');
    window.dispatchEvent(new Event('resize'));
  }
}
