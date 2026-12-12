// chessmen: practice page (/position/:id), "Play this winning position" against the chess.men practice API.
// The browser only talks to lila (/position/move); lila forwards to the API (PRACTICE_API.md).
// Visitors play it out: every legal move is sent, no hints, no evaluation during the game.

import { Chessground } from '@lichess-org/chessground';
import type { Api as CgApi } from '@lichess-org/chessground/api';
import { Chess, parseUci } from 'chessops';
import { chessgroundDests } from 'chessops/compat';
import { makeFen, parseFen } from 'chessops/fen';
import { makeSan } from 'chessops/san';
import { makeSquare } from 'chessops/util';

import * as xhr from 'lib/xhr';

interface PracticePosition {
  id: number;
  fen: string;
  sideToMove: 'white' | 'black';
}

interface PracticeOpts {
  position: PracticePosition;
  moveUrl: string;
}

interface MoveAnswer {
  ok: boolean;
  error?: string;
  programMove?: { uci: string } | null;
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

  const status = (text: string) => (statusEl.textContent = text);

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
    finished = false;
    renderMoves();
    sync();
    status('Your move.');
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
    sans.push(makeSan(pos, move));
    pos.play(move);
    return 'from' in move ? [makeSquare(move.from), makeSquare(move.to)] : undefined;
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
        ['q', 'queen', 'Queen'],
        ['r', 'rook', 'Rook'],
        ['b', 'bishop', 'Bishop'],
        ['n', 'knight', 'Knight'],
      ];
      const file = dest.charCodeAt(0) - 97;
      const col = player === 'white' ? file : 7 - file;
      const box = document.createElement('div');
      box.className = 'cm-promotion';
      box.setAttribute('role', 'dialog');
      box.setAttribute('aria-label', 'Choose the promotion piece');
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
    const before = { pos: pos.clone(), sans: [...sans] };
    const last = play(uci);
    if (!last) return sync();
    busy = true;
    renderMoves();
    sync(last);
    status('AI Player is thinking…');

    let answer: MoveAnswer;
    try {
      const res = await xhr.jsonAnyResponse(opts.moveUrl, {
        method: 'POST',
        body: JSON.stringify({ positionId: opts.position.id, moves, uci }),
      });
      answer = await res.json();
    } catch {
      answer = { ok: false, error: 'Practice is resting. Please come back later.' };
    }
    busy = false;

    if (!answer.ok) {
      // not accepted: back to the position before the move
      pos = before.pos;
      sans = before.sans;
      renderMoves();
      sync();
      status(answer.error || 'Something went wrong. Try again.');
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
    status(finished ? answer.message || 'The game is over.' : 'Your move.');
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
