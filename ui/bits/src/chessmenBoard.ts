// chessmen: pieces shared by our play pages (bits.chessmenPractice.ts, bits.chessmenLesson.ts):
// the promotion chooser over the board, and Stockfish in the visitor's browser (lib/ceval).

import { CevalCtrl } from 'lib/ceval';
import type { EvalMeta, Step } from 'lib/ceval';
import type { LocalEval } from 'lib/tree/types';

// queen, rook, bishop, knight over the board, on the promotion square's file; Escape or a click outside cancels
export function choosePromotion(
  boardEl: HTMLElement,
  player: Color,
  dest: Key,
  txt: (key: string, fallback: string) => string,
): Promise<string | undefined> {
  return new Promise(resolve => {
    const roles: [string, string, string][] = [
      ['q', 'queen', txt('practice.piece.q', 'Queen')],
      ['r', 'rook', txt('practice.piece.r', 'Rook')],
      ['b', 'bishop', txt('practice.piece.b', 'Bishop')],
      ['n', 'knight', txt('practice.piece.n', 'Knight')],
    ];
    const file = dest.charCodeAt(0) - 97;
    const col = player === 'white' ? file : 7 - file;
    const box = document.createElement('div');
    box.className = 'cm-promotion';
    box.setAttribute('role', 'dialog');
    box.setAttribute('aria-label', txt('practice.promotion', 'Choose the promotion piece'));
    const done = (letter: string | undefined) => {
      box.remove();
      document.removeEventListener('keydown', onKey);
      resolve(letter);
    };
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && done(undefined);
    roles.forEach(([letter, role, label], i) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'cm-promotion__choice';
      btn.style.left = `${col * 12.5}%`;
      btn.style.top = `${i * 12.5}%`;
      btn.setAttribute('aria-label', label);
      btn.title = label;
      const pc = document.createElement('piece');
      pc.className = `${role} ${player}`;
      btn.appendChild(pc);
      btn.addEventListener('click', e => {
        e.stopPropagation();
        done(letter);
      });
      box.appendChild(btn);
    });
    box.addEventListener('click', () => done(undefined));
    document.addEventListener('keydown', onKey);
    boardEl.appendChild(box);
    (box.querySelector('button') as HTMLButtonElement).focus();
  });
}

export interface EngineSearch {
  movetime: number;
  only?: string[]; // limit the search to these moves (UCI searchmoves)
  elo?: number; // play at this strength (UCI_LimitStrength + UCI_Elo); none = full strength
}

// Stockfish in the browser. `move(steps, search)` = its best move from the last step, or undefined when the
// engine cannot run here. One engine per page; `initialFen` = the start position of the game.
export function browserEngine(initialFen: string): (steps: Step[], search: EngineSearch) => Promise<string | undefined> {
  let ceval: CevalCtrl | undefined;
  let waiting: { ply: number; resolve: (uci: string | undefined) => void } | undefined;
  let next: EngineSearch = { movetime: 2000 };

  const onEval = (ev: LocalEval | undefined, meta: EvalMeta) => {
    if (!waiting) return;
    if (!ev || (ev.bestmove && meta.ply === waiting.ply)) {
      const w = waiting;
      waiting = undefined;
      w.resolve(ev?.bestmove && ev.bestmove !== '(none)' ? ev.bestmove : undefined);
    }
  };

  return (steps, search) => {
    next = search;
    ceval ??= new CevalCtrl({
      variant: { key: 'standard', name: 'Standard', short: 'Std' },
      initialFen,
      emit: onEval,
      onUciHover: () => {},
      redraw: () => {},
      custom: {
        search: () => ({ by: { movetime: next.movetime }, multiPv: 1, searchMoves: next.only, elo: next.elo }),
      },
    });
    const ply = steps[steps.length - 1].ply;
    return new Promise(resolve => {
      waiting = { ply, resolve };
      if (!ceval!.start(`p${ply}`, steps)) {
        waiting = undefined;
        resolve(undefined);
      }
    });
  };
}

export interface EngineLine {
  uci: string; // the first move of the line, as Stockfish wrote it (castling as king-takes-rook: e1h1)
  cp?: number; // from White's side
  mate?: number; // from White's side
}

export interface EngineLines {
  lines: EngineLine[];
  depth: number;
  millis: number;
}

// Stockfish in the browser with several lines (MultiPV), for Chess Intelligence (bits.chessmenAi.ts, TASK #011).
// `search(steps, multiPv, movetime)` = the lines of the finished search from the last step, best first, or
// undefined when the engine cannot run here. A new search stops the one before (its result is dropped).
export function browserEngineLines(
  initialFen: string,
): (steps: Step[], multiPv: number, movetime: number) => Promise<EngineLines | undefined> {
  let ceval: CevalCtrl | undefined;
  let waiting: { ply: number; resolve: (r: EngineLines | undefined) => void } | undefined;
  let next = { multiPv: 10, movetime: 300 };
  let searchNo = 0; // a new path every search: after a takeback the same ply is another position

  const onEval = (ev: LocalEval | undefined, meta: EvalMeta) => {
    if (!waiting) return;
    if (!ev) {
      const w = waiting;
      waiting = undefined;
      w.resolve(undefined);
    } else if (ev.bestmove && meta.ply === waiting.ply) {
      const w = waiting;
      waiting = undefined;
      if (ev.bestmove === '(none)') return w.resolve(undefined);
      const seen = new Set<string>();
      const lines = ev.pvs
        .filter(pv => pv.moves.length > 0 && !seen.has(pv.moves[0]) && seen.add(pv.moves[0]))
        .map(pv => ({ uci: pv.moves[0], cp: pv.cp, mate: pv.mate }));
      w.resolve({ lines, depth: ev.depth, millis: ev.millis });
    }
  };

  return (steps, multiPv, movetime) => {
    next = { multiPv, movetime };
    ceval ??= new CevalCtrl({
      variant: { key: 'standard', name: 'Standard', short: 'Std' },
      initialFen,
      emit: onEval,
      onUciHover: () => {},
      redraw: () => {},
      custom: {
        search: () => ({ by: { movetime: next.movetime }, multiPv: next.multiPv }),
      },
    });
    if (waiting) {
      // a newer search replaces the one still waiting (takeback, new game)
      const w = waiting;
      waiting = undefined;
      w.resolve(undefined);
    }
    const ply = steps[steps.length - 1].ply;
    return new Promise(resolve => {
      waiting = { ply, resolve };
      if (!ceval!.start(`ci${++searchNo}`, steps)) {
        waiting = undefined;
        resolve(undefined);
      }
    });
  };
}
