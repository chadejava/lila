import { variants } from 'lib/game/perf';

import type { GameMode, GameType } from './interfaces';

// chessmen: chess.men supports Standard, Chess960 and From Position only (Chacha 2026-12-12)
const chessmenVariants: VariantKey[] = ['standard', 'chess960', 'fromPosition'];

export const variantsForGameType = (gameType: GameType): VariantKey[] =>
  (gameType === 'hook' ? variants.filter(key => key !== 'fromPosition') : variants).filter(key =>
    chessmenVariants.includes(key),
  );

export const variantsWhereWhiteIsBetter: VariantKey[] = [
  'antichess',
  'atomic',
  'horde',
  'racingKings',
  'threeCheck',
];

export const gameModes: GameMode[] = ['casual', 'rated'];
