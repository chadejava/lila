// chessmen: the home page tiles remember the player's own time controls (M-149).
// Always four tiles, one per speed: Classical, Rapid, Blitz, Bullet. When a matchmaking game starts with one
// time control, it becomes the tile of its speed (the one it replaces stays under "More time controls").
// Kept in one cookie on .chess.men for a year (cm_tcs, cm_tcs_dev outside prod), read the same way by the
// server here (ChessmenUi.myTcs) and by the chess.men site, so no tile jumps when the page loads.
// The cookie is checked strictly: a slot that is not a pool time control of its own speed shows the default.
import { clockToSpeed } from 'lib/game';

import type { IconName } from './chessmenIcons';

export type Speed = 'bullet' | 'blitz' | 'rapid' | 'classical';
export type Tile = { id: string; speed: Speed; icon: IconName };

export const maxTiles = 4;
const slots: Tile[] = [
  // the defaults, all with increment: our philosophy is to enjoy the game
  { id: '25+5', speed: 'classical', icon: 'hourglass' },
  { id: '10+5', speed: 'rapid', icon: 'timer' },
  { id: '5+3', speed: 'blitz', icon: 'flame' },
  { id: '2+1', speed: 'bullet', icon: 'zap' },
];
const cookieName = location.hostname === 'play.chess.men' ? 'cm_tcs' : 'cm_tcs_dev';

export const speedOf = (id: string): Speed => {
  const m = id.match(/^(\d+)\+(\d+)$/);
  const s = m ? clockToSpeed(parseInt(m[1]) * 60, parseInt(m[2])) : 'blitz';
  return s === 'ultraBullet' ? 'bullet' : s;
};

export class MyTimeControls {
  private ids: string[];

  constructor(private readonly valid: string[]) {
    const raw = document.cookie.match(new RegExp(`(?:^|; )${cookieName}=([^;]*)`))?.[1] ?? '';
    const parts = raw.split('_');
    this.ids = slots.map((s, i) => (this.fits(parts[i] ?? '', s.speed) ? parts[i] : s.id));
  }

  private fits = (id: string, speed: Speed) => this.valid.includes(id) && speedOf(id) === speed;

  tiles = (): Tile[] => slots.map((s, i) => ({ ...s, id: this.ids[i] }));

  // a matchmaking game started with this one time control: it becomes the tile of its speed
  use = (id: string): void => {
    const i = slots.findIndex(s => this.fits(id, s.speed));
    if (i < 0 || this.ids[i] === id) return;
    this.ids[i] = id;
    const host = location.hostname;
    const domain = host === 'chess.men' || host.endsWith('.chess.men') ? '; domain=.chess.men' : '';
    document.cookie = `${cookieName}=${this.ids.join('_')}${domain}; path=/; max-age=31536000; samesite=lax; secure`;
  };
}
