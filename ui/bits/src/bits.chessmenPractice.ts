// chessmen: practice page (/position/:id), "Play this winning position" against the chess.men practice API.
// The browser only talks to lila (/position/move); lila forwards to the API (PRACTICE_API.md).
// Visitors play it out: every legal move is sent, no hints, no evaluation during the game.
// Engine positions ("source":"engine", Chess Stream collection checked by Stockfish): no tablebase behind them, so
// the AI Player is Stockfish in the visitor's browser (lib/ceval, as on the analysis board) and the game is judged
// here: checkmate, stalemate, insufficient material, threefold repetition, 50 moves; "hold the draw" ends after the
// objective's move count.
// Tablebase positions: when several moves keep the result for the program, the API lists them (`candidates`);
// Stockfish in the browser picks the most testing one and the page sends it back as `reply` (2026-12-13).

import { Chessground } from '@lichess-org/chessground';
import type { Api as CgApi } from '@lichess-org/chessground/api';
import { Chess, parseUci } from 'chessops';
import { chessgroundDests } from 'chessops/compat';
import { makeFen, parseFen } from 'chessops/fen';
import { makeSan } from 'chessops/san';
import { makeSquare } from 'chessops/util';

import { CevalCtrl } from 'lib/ceval';
import type { EvalMeta, Step } from 'lib/ceval';
import type { LocalEval } from 'lib/tree/types';
import * as xhr from 'lib/xhr';

interface PracticePosition {
  id: number;
  fen: string;
  sideToMove: 'white' | 'black';
  goal?: 'win' | 'draw' | 'save';
  source?: 'tablebase' | 'engine';
  objective?: string; // English, with the move count of "hold the draw" ("... for 20 moves.")
}

// think time of the browser Stockfish per move (it plays the defence at full strength)
const engineMovetime = 2000;
// think time when it only chooses among the moves the tablebase allows (all keep the result)
const chooseMovetime = 1000;

interface PracticeOpts {
  position: PracticePosition;
  moveUrl: string;
  text?: Record<string, string>; // chessmen: our texts in the visitor's language (ChessmenUi.practicePage)
}

interface MoveAnswer {
  ok: boolean;
  error?: string;
  programMove?: { uci: string } | null;
  // several equal moves for the program: the browser engine picks one and sends it back as `reply`
  candidates?: string[] | null;
  finished?: boolean;
  outcome?: string | null;
  message?: string | null;
}

export function initModule(opts: PracticeOpts): void {
  const root = document.querySelector<HTMLElement>('.cm-practice-page')!;
  const boardEl = root.querySelector<HTMLElement>('.cm-practice-board')!;
  const statusEl = root.querySelector<HTMLElement>('.cm-practice-page__status')!;
  const listEl = root.querySelector<HTMLElement>('.cm-practice-page__movelist')!;
  const player: Color = opts.position.sideToMove;

  let pos: Chess;
  let moves: string[] = []; // uci, player and AI Player, in order (sent to the API)
  let sans: string[] = [];
  let busy = false;
  let finished = false;
  let steps: Step[] = []; // start position and every move since (the browser engine searches from these)
  let keys: string[] = []; // board, side, castling, en passant after each move (threefold repetition)
  const engineMode = opts.position.source === 'engine';
  const goal = opts.position.goal || 'win';
  const holdMoves = Number(/(\d+) moves/.exec(opts.position.objective || '')?.[1] || 20);

  const status = (text: string) => (statusEl.textContent = text);
  const txt = (key: string, fallback: string) => opts.text?.[key] ?? fallback;

  // the end-of-game message from the API's outcome code, in the visitor's language (the API's message is English)
  const outcomeText = (outcome: string, englishMessage: string) => {
    const goal = opts.position.goal || 'win';
    const key = outcome === 'loss' && goal !== 'win' ? `practice.outcome.loss.${goal}` : `practice.outcome.${outcome}`;
    const playerMoves = Math.ceil(moves.length / 2);
    const text = opts.text?.[key];
    return text ? text.replace('{0}', String(playerMoves)) : englishMessage;
  };

  const cg: CgApi = Chessground(boardEl, {
    orientation: player,
    coordinates: true,
    animation: { enabled: true, duration: 200 },
    movable: { free: false, color: player, showDests: true, events: { after: onUserMove } },
    premovable: { enabled: false },
    draggable: { enabled: true, showGhost: true },
    drawable: { enabled: true },
  });

  reset();
  root.querySelector('.cm-practice-restart')!.addEventListener('click', () => !busy && reset());

  function reset() {
    pos = Chess.fromSetup(parseFen(opts.position.fen).unwrap()).unwrap();
    moves = [];
    sans = [];
    steps = [{ ply: (pos.fullmoves - 1) * 2 + (pos.turn === 'white' ? 0 : 1), fen: makeFen(pos.toSetup()) }];
    keys = [positionKey()];
    finished = false;
    renderMoves();
    sync();
    status(txt('practice.yourMove', 'Your move.'));
  }

  // board state from pos; the player may move only when it is their turn and nothing is pending
  function sync(lastMove?: [Key, Key]) {
    const myTurn = !finished && !busy && pos.turn === player;
    cg.set({
      fen: makeFen(pos.toSetup()),
      turnColor: pos.turn,
      check: pos.isCheck(),
      lastMove,
      movable: { color: myTurn ? player : undefined, dests: myTurn ? chessgroundDests(pos) : new Map() },
    });
  }

  function play(uci: string): [Key, Key] | undefined {
    const move = parseUci(uci);
    if (!move || !pos.isLegal(move)) return undefined;
    const san = makeSan(pos, move);
    sans.push(san);
    pos.play(move);
    steps.push({ ply: steps[steps.length - 1].ply + 1, fen: makeFen(pos.toSetup()), san, uci });
    keys.push(positionKey());
    return 'from' in move ? [makeSquare(move.from), makeSquare(move.to)] : undefined;
  }

  // the first four FEN fields: the same key three times is a threefold repetition
  function positionKey(): string {
    return makeFen(pos.toSetup()).split(' ').slice(0, 4).join(' ');
  }

  async function onUserMove(orig: Key, dest: Key) {
    if (busy || finished) return;
    const piece = cg.state.pieces.get(dest);
    const promotes = piece?.role === 'pawn' && (dest[1] === '8' || dest[1] === '1');
    // promotion: the player always chooses (a queen can stalemate; a rook or knight may be the win)
    const promo = promotes ? await choosePromotion(dest) : '';
    if (promo === undefined) return sync(); // cancelled: the pawn goes back
    await send(orig + dest + promo);
  }

  // queen, rook, bishop, knight over the board, on the promotion square's file; Escape or a click outside cancels
  function choosePromotion(dest: Key): Promise<string | undefined> {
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

  async function send(uci: string) {
    if (engineMode) return playEngine(uci);
    const before = { pos: pos.clone(), sans: [...sans] };
    const last = play(uci);
    if (!last) return sync();
    busy = true;
    renderMoves();
    sync(last);
    status(txt('practice.thinking', 'AI Player is thinking…'));

    let answer: MoveAnswer;
    try {
      answer = await postMove({ positionId: opts.position.id, moves, uci, choose: true });
      // several moves keep the tablebase result: Stockfish in the browser picks the most testing one
      // (if it cannot run here, the tablebase's own first choice)
      if (answer.ok && answer.candidates && answer.candidates.length > 0) {
        const pick = (await engineMove(answer.candidates, chooseMovetime)) ?? answer.candidates[0];
        const reply = answer.candidates.includes(pick) ? pick : answer.candidates[0];
        answer = await postMove({ positionId: opts.position.id, moves, uci, reply });
      }
    } catch {
      answer = { ok: false, error: 'resting' };
    }
    busy = false;

    if (!answer.ok) {
      // not accepted: back to the position before the move
      pos = before.pos;
      sans = before.sans;
      renderMoves();
      sync();
      // the API's error texts are English: show ours
      status(
        answer.error === 'resting'
          ? txt('practice.resting', 'Practice is resting. Please come back later.')
          : txt('practice.refused', 'That move was not accepted. Try again.'),
      );
      return;
    }

    moves.push(uci);
    let lastMove = last;
    if (answer.programMove?.uci) {
      moves.push(answer.programMove.uci);
      lastMove = play(answer.programMove.uci) || last;
    }
    finished = !!answer.finished;
    renderMoves();
    sync(lastMove);
    status(
      finished
        ? (answer.outcome && outcomeText(answer.outcome, answer.message || '')) ||
            answer.message ||
            txt('practice.over', 'The game is over.')
        : txt('practice.yourMove', 'Your move.'),
    );
  }

  // ---------- engine positions: Stockfish in the browser ----------

  let ceval: CevalCtrl | undefined;
  let waiting: { ply: number; resolve: (uci: string | undefined) => void } | undefined;

  function onEval(ev: LocalEval | undefined, meta: EvalMeta) {
    if (!waiting) return;
    if (!ev || (ev.bestmove && meta.ply === waiting.ply)) {
      const w = waiting;
      waiting = undefined;
      w.resolve(ev?.bestmove && ev.bestmove !== '(none)' ? ev.bestmove : undefined);
    }
  }

  async function postMove(body: object): Promise<MoveAnswer> {
    const res = await xhr.jsonAnyResponse(opts.moveUrl, { method: 'POST', body: JSON.stringify(body) });
    return await res.json();
  }

  // the search of the next engineMove: think time and, for tablebase positions, the allowed moves
  let nextSearch: { movetime: number; only?: string[] } = { movetime: engineMovetime };

  function engineMove(only?: string[], movetime = engineMovetime): Promise<string | undefined> {
    nextSearch = { movetime, only };
    ceval ??= new CevalCtrl({
      variant: { key: 'standard', name: 'Standard', short: 'Std' },
      initialFen: opts.position.fen,
      emit: onEval,
      onUciHover: () => {},
      redraw: () => {},
      custom: {
        search: () => ({ by: { movetime: nextSearch.movetime }, multiPv: 1, searchMoves: nextSearch.only }),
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
  }

  // the game is over: the outcome code (the same codes as the API, texts practice.outcome.*), else undefined
  function gameEnd(): string | undefined {
    if (pos.isCheckmate()) return pos.turn === player ? 'loss' : 'win-clean';
    const repetition = keys.filter(k => k === keys[keys.length - 1]).length >= 3;
    if (pos.isStalemate() || pos.isInsufficientMaterial() || pos.halfmoves >= 100 || repetition)
      return goal === 'draw' ? 'held' : 'draw';
    return undefined;
  }

  function finish(outcome: string, lastMove?: [Key, Key]) {
    finished = true;
    renderMoves();
    sync(lastMove);
    status(outcomeText(outcome, txt('practice.over', 'The game is over.')));
  }

  async function playEngine(uci: string) {
    const last = play(uci);
    if (!last) return sync();
    moves.push(uci);
    renderMoves();
    const ended = gameEnd();
    if (ended) return finish(ended, last);
    busy = true;
    sync(last);
    status(txt('practice.thinking', 'AI Player is thinking…'));
    const best = await engineMove();
    busy = false;
    const lastMove = best ? play(best) : undefined;
    if (!best || !lastMove) {
      // the browser cannot run the engine: the player's move stays, the game cannot go on
      sync(last);
      status(txt('practice.engineFailed', 'The AI Player could not start in this browser.'));
      return;
    }
    moves.push(best);
    const over = gameEnd();
    if (over) return finish(over, lastMove);
    // "hold the draw for N moves": held once the player has made N moves without losing
    if (goal === 'draw' && Math.ceil(moves.length / 2) >= holdMoves) return finish('held', lastMove);
    renderMoves();
    sync(lastMove);
    status(txt('practice.yourMove', 'Your move.'));
  }

  function renderMoves() {
    listEl.replaceChildren(
      ...sans.map(san => {
        const li = document.createElement('li');
        li.textContent = san;
        return li;
      }),
    );
  }
}
