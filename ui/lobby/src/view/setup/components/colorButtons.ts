import { colorButtons as renderButtons } from 'lib/setup/view/color';

import { variantsWhereWhiteIsBetter } from '@/options';
import type SetupController from '@/setupCtrl';

export const colorButtons = ({ gameMode, gameType, variant, color, isSurprise }: SetupController) => {
  const randomColorOnly =
    gameType === 'hook' ||
    isSurprise() || // chessmen: a surprise position may favour one side, so colours are random
    (gameType !== 'ai' && gameMode() === 'rated' && variantsWhereWhiteIsBetter.includes(variant()));

  return randomColorOnly ? undefined : renderButtons(color);
};
