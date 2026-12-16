// chessmen: Play with Artificial Intelligence (/ai, TASK #011, lila-fork/docs/CHESS_INTELLIGENCE.md).
//
// Stockfish runs in the visitor's browser (lib/ceval) and lists its best moves (MultiPV). lila forwards them to
// Chess Intelligence in tbase (/ai/move), which chooses one for the chosen AI Playing Strength. The page plays
// it only if it is still for the same game and position (takeback, new game: older answers are dropped).
// No fallback: when Chess Intelligence cannot be reached the game pauses and offers Retry; the page never plays
// Stockfish's own best move instead. No evaluation is ever shown to the player.

import { Chessground } from '@lichess-org/chessground';
import type { Api as CgApi } from '@lichess-org/chessground/api';
import { Chess, parseUci } from 'chessops';
import { normalizeMove } from 'chessops/chess';
import type { NormalMove } from 'chessops/types';
import { chessgroundDests } from 'chessops/compat';
import { makeFen, parseFen, INITIAL_FEN } from 'chessops/fen';
import { makeSan } from 'chessops/san';
import { makeSquare, makeUci } from 'chessops/util';

import type { Step } from 'lib/ceval';
import * as xhr from 'lib/xhr';

import { browserEngineLines, choosePromotion } from './chessmenBoard';

interface AiOpts {
  sessionUrl: string;
  moveUrl: string;
  text?: Record<string, string>;
}

interface Session {
  sessionId: string;
  sessionToken: string;
  expires: string;
  engine: { threads: number; multiPv: number; searchTimeMs: number };
}

interface Answer {
  ok: boolean;
  code?: string;
  error?: string;
  requestId?: string;
  move?: string;
  thinkingTimeMs?: number;
}

const STRENGTHS = ['beginner', 'casual', 'intermediate', 'advanced', 'expert'];

export function initModule(opts: AiOpts): void {
  const root = document.querySelector<HTMLElement>('.cm-ai-page')!;
  const boardEl = root.querySelector<HTMLElement>('.cm-practice-board')!;
  const statusEl = root.querySelector<HTMLElement>('.cm-practice-page__status')!;
  const listEl = root.querySelector<HTMLElement>('.cm-practice-page__movelist')!;
  const strengthEl = root.querySelector<HTMLSelectElement>('.cm-ai-strength')!;
  const colorEl = root.querySelector<HTMLSelectElement>('.cm-ai-color')!;
  const newBtn = root.querySelector<HTMLButtonElement>('.cm-ai-new')!;
  const takebackBtn = root.querySelector<HTMLButtonElement>('.cm-ai-takeback')!;
  const retryBox = root.querySelector<HTMLElement>('.cm-ai-page__retry')!;
  const retryText = root.querySelector<HTMLElement>('.cm-ai-page__retry-text')!;
  const retryBtn = root.querySelector<HTMLButtonElement>('.cm-ai-retry')!;

  const txt = (key: string, fallback: string) => opts.text?.[key] ?? fallback;
  const status = (text: string) => (statusEl.textContent = text);

  // remembered choices (this browser only)
  const saved = (k: string) => {
    try {
      return localStorage.getItem(k);
    } catch {
      return null;
    }
  };
  const save = (k: string, v: string) => {
    try {
      localStorage.setItem(k, v);
    } catch {
      /* private mode: not remembered */
    }
  };
  const savedStrength = saved('cm-ai-strength');
  if (savedStrength && STRENGTHS.includes(savedStrength)) strengthEl.value = savedStrength;
  const savedColor = saved('cm-ai-color');
  if (savedColor && ['white', 'black', 'random'].includes(savedColor)) colorEl.value = savedColor;
  // a new choice applies at once while the player has not moved yet, otherwise with the next new game
  const notStarted = () => moves.length <= (player === 'black' ? 1 : 0);
  strengthEl.addEventListener('change', () => {
    save('cm-ai-strength', strengthEl.value);
    if (notStarted()) newGame();
  });
  colorEl.addEventListener('change', () => {
    save('cm-ai-color', colorEl.value);
    if (notStarted()) newGame();
  });

  let session: Session | undefined;
  let player: Color = 'white';
  let strength = strengthEl.value;
  let pos: Chess = Chess.default();
  let moves: string[] = []; // uci of every move, both sides (castling as chessops writes it)
  let sans: string[] = [];
  let steps: Step[] = [];
  let keys: string[] = [];
  let gen = 0; // +1 on every new game and takeback: an older AI answer is dropped
  let turnNo = 0;
  // one id per game: the server keeps the AI Player's time-management personality for the whole game
  let gameId = '';
  let thinking = false;
  let paused: { text: string; retry: () => void } | undefined;

  const engine = browserEngineLines(INITIAL_FEN);

  const cg: CgApi = Chessground(boardEl, {
    orientation: player,
    coordinates: true,
    animation: { enabled: true, duration: 200 },
    movable: { free: false, showDests: true, events: { after: onUserMove } },
    premovable: { enabled: false },
    draggable: { enabled: true, showGhost: true },
    drawable: { enabled: true },
  });

  newBtn.addEventListener('click', () => newGame());
  takebackBtn.addEventListener('click', takeback);
  retryBtn.addEventListener('click', () => {
    const p = paused;
    paused = undefined;
    showPaused();
    p?.retry();
  });

  newGame();

  // ---------- game state ----------

  function newGame() {
    gen++;
    gameId = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`;
    thinking = false;
    paused = undefined;
    strength = strengthEl.value;
    const c = colorEl.value;
    player = c === 'black' ? 'black' : c === 'white' ? 'white' : Math.random() < 0.5 ? 'white' : 'black';
    replay([]);
    cg.set({ orientation: player });
    showPaused();
    update();
    aiTurn();
  }

  // the position after these moves, from the start
  function replay(ucis: string[]) {
    pos = Chess.fromSetup(parseFen(INITIAL_FEN).unwrap()).unwrap();
    moves = [];
    sans = [];
    steps = [{ ply: 0, fen: INITIAL_FEN }];
    keys = [positionKey()];
    for (const u of ucis) play(u);
  }

  function takeback() {
    if (!moves.length) return;
    gen++;
    thinking = false;
    paused = undefined;
    let back = moves.slice(0, -1);
    // back to the player's turn: the AI's answer and the player's move
    while (back.length && (back.length % 2 === 0 ? 'white' : 'black') !== player) back = back.slice(0, -1);
    replay(back);
    showPaused();
    update();
    aiTurn(); // when the AI has the first move
  }

  function play(uci: string): [Key, Key] | undefined {
    const parsed = parseUci(uci);
    if (!parsed || !('from' in parsed)) return undefined;
    const move = normalizeMove(pos, parsed) as NormalMove;
    if (!pos.isLegal(move)) return undefined;
    const san = makeSan(pos, move);
    const u = makeUci(move);
    sans.push(san);
    moves.push(u);
    pos.play(move);
    steps.push({ ply: steps[steps.length - 1].ply + 1, fen: makeFen(pos.toSetup()), san, uci: u });
    keys.push(positionKey());
    return [makeSquare(parsed.from), makeSquare(parsed.to)];
  }

  // board, side, castling, en passant: the same key three times is a threefold repetition
  function positionKey(): string {
    return makeFen(pos.toSetup()).split(' ').slice(0, 4).join(' ');
  }

  function result(): string | undefined {
    if (pos.isCheckmate())
      return pos.turn === player ? txt('ai.result.lost', 'Checkmate. The AI Player wins.') : txt('ai.result.won', 'Checkmate. You win!');
    if (pos.isStalemate()) return txt('ai.result.stalemate', 'Draw by stalemate.');
    if (pos.isInsufficientMaterial()) return txt('ai.result.material', 'Draw: neither side can checkmate.');
    const key = keys[keys.length - 1];
    if (keys.filter(k => k === key).length >= 3) return txt('ai.result.repetition', 'Draw by threefold repetition.');
    if (pos.halfmoves >= 100) return txt('ai.result.fifty', 'Draw by the fifty-move rule.');
    return undefined;
  }

  function update(lastMove?: [Key, Key]) {
    const over = result();
    const myTurn = !over && !thinking && !paused && pos.turn === player;
    cg.set({
      fen: makeFen(pos.toSetup()),
      turnColor: pos.turn,
      check: pos.isCheck(),
      lastMove: lastMove ?? lastMoveSquares(),
      movable: { color: myTurn ? player : undefined, dests: myTurn ? chessgroundDests(pos) : new Map() },
    });
    takebackBtn.disabled = !moves.length;
    renderMoves();
    if (over) status(over);
    else if (paused) status(txt('ai.paused', 'Paused.'));
    else if (thinking) status(txt('practice.thinking', 'AI Player is thinking…'));
    else if (pos.turn === player) status(txt('practice.yourMove', 'Your move.'));
  }

  function lastMoveSquares(): [Key, Key] | undefined {
    const u = moves[moves.length - 1];
    return u ? [u.slice(0, 2) as Key, u.slice(2, 4) as Key] : undefined;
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

  function showPaused() {
    retryBox.hidden = !paused;
    retryText.textContent = paused?.text ?? '';
  }

  function pause(text: string, retry: () => void) {
    thinking = false;
    paused = { text, retry };
    showPaused();
    update();
  }

  // ---------- the player's move ----------

  async function onUserMove(orig: Key, dest: Key) {
    if (thinking || paused || result() || pos.turn !== player) return update();
    const piece = cg.state.pieces.get(dest);
    const promotes = piece?.role === 'pawn' && (dest[1] === '8' || dest[1] === '1');
    const promo = promotes ? await choosePromotion(boardEl, player, dest, txt) : '';
    if (promo === undefined) return update(); // cancelled: the pawn goes back
    const last = play(orig + dest + promo);
    update(last);
    if (last && !result()) aiTurn();
  }

  // ---------- the AI Player's move ----------

  async function getSession(fresh = false): Promise<Session> {
    if (!fresh && session && Date.parse(session.expires) > Date.now() + 60_000) return session;
    if (!fresh) {
      try {
        const s = JSON.parse(sessionStorage.getItem('cm-ai-session') || 'null') as Session | null;
        if (s && Date.parse(s.expires) > Date.now() + 60_000) return (session = s);
      } catch {
        /* a new one */
      }
    }
    const res = await xhr.jsonAnyResponse(opts.sessionUrl, { method: 'POST', body: '{}' });
    const js = (await res.json().catch(() => undefined)) as (Session & { ok?: boolean }) | undefined;
    if (!res.ok || !js?.ok) throw new Error('session');
    session = js;
    try {
      sessionStorage.setItem('cm-ai-session', JSON.stringify(js));
    } catch {
      /* not kept */
    }
    return js;
  }

  // Stockfish writes castling as king-takes-rook (e1h1); Chess Intelligence uses the usual e1g1
  function standardUci(uci: string): string | undefined {
    const m = parseUci(uci);
    if (!m || !('from' in m)) return undefined;
    const n = normalizeMove(pos, m) as NormalMove;
    if (!pos.isLegal(n)) return undefined;
    const piece = pos.board.get(n.from);
    const target = pos.board.get(n.to);
    if (piece?.role === 'king' && target?.role === 'rook' && target.color === piece.color) {
      const rank = makeSquare(n.from)[1];
      return makeSquare(n.from) + (n.to > n.from ? 'g' : 'c') + rank;
    }
    return makeUci(n);
  }

  async function aiTurn() {
    if (result() || pos.turn === player || paused) return update();
    const myGen = gen;
    const fen = makeFen(pos.toSetup());
    const requestId = `g${myGen}-p${steps[steps.length - 1].ply}-${++turnNo}`;
    const started = performance.now();
    thinking = true;
    update();

    let s: Session;
    try {
      s = await getSession();
    } catch {
      if (myGen === gen) pause(txt('ai.unavailable', 'The AI Player is not available right now.'), aiTurn);
      return;
    }

    // the candidates: one legal move needs no search
    // (a pawn that promotes has four moves on one square: it is always searched)
    const legal: string[] = [];
    let promotes = false;
    for (const [from, tos] of pos.allDests())
      for (const to of tos) {
        legal.push(makeUci({ from, to }));
        if (pos.board.get(from)?.role === 'pawn' && (to < 8 || to >= 56)) promotes = true;
      }
    let candidates: { move: string; score: { type: 'cp' | 'mate'; value: number } }[];
    let depth = 0;
    let millis = 0;
    if (legal.length === 1 && !promotes) {
      const only = standardUci(legal[0]);
      candidates = only ? [{ move: only, score: { type: 'cp', value: 0 } }] : [];
    } else {
      const found = await engine(steps, s.engine.multiPv || 10, s.engine.searchTimeMs || 300);
      if (myGen !== gen) return; // a takeback or a new game while Stockfish was thinking
      if (!found || !found.lines.length) {
        pause(txt('practice.engineFailed', 'The AI Player could not start in this browser.'), aiTurn);
        return;
      }
      depth = found.depth;
      millis = found.millis;
      candidates = [];
      for (const l of found.lines) {
        const move = standardUci(l.uci);
        if (!move || candidates.some(c => c.move === move)) continue;
        candidates.push({
          move,
          score: l.mate !== undefined ? { type: 'mate', value: l.mate } : { type: 'cp', value: l.cp ?? 0 },
        });
      }
    }
    if (!candidates.length) {
      pause(txt('practice.engineFailed', 'The AI Player could not start in this browser.'), aiTurn);
      return;
    }

    const body = (sess: Session) => ({
      sessionId: sess.sessionId,
      sessionToken: sess.sessionToken,
      requestId,
      fen,
      ply: steps[steps.length - 1].ply,
      difficulty: strength,
      gameId,
      // no clock on this page: Rapid timing (CI-1.1 thinking time, lila-fork/docs/CHESS_INTELLIGENCE.md)
      timing: { timeControl: 'rapid' },
      engine: { name: 'Stockfish', depth, searchTimeMs: Math.round(millis), scorePerspective: 'white' },
      candidates,
    });
    let answer: Answer | undefined;
    try {
      answer = await ask(body(s));
      if (answer?.code === 'session') answer = await ask(body(await getSession(true))); // expired: once more
    } catch {
      answer = undefined;
    }
    if (myGen !== gen) return;
    // only for the position and the request it was asked for
    if (!answer?.ok || !answer.move || answer.requestId !== requestId || makeFen(pos.toSetup()) !== fen) {
      pause(txt('ai.unavailable', 'The AI Player is not available right now.'), aiTurn);
      return;
    }
    // natural thinking time: the server says how long the move should take in all; the engine is idle meanwhile
    const wait = Math.min(60000, Math.max(0, (answer.thinkingTimeMs ?? 0) - (performance.now() - started)));
    if (wait > 0) await new Promise(resolve => setTimeout(resolve, wait));
    if (myGen !== gen || makeFen(pos.toSetup()) !== fen) return; // takeback or new game while waiting
    thinking = false;
    const last = play(answer.move);
    if (!last) {
      pause(txt('ai.unavailable', 'The AI Player is not available right now.'), aiTurn);
      return;
    }
    update(last);
  }

  async function ask(body: object): Promise<Answer | undefined> {
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), 8000);
    try {
      const res = await xhr.jsonAnyResponse(opts.moveUrl, {
        method: 'POST',
        body: JSON.stringify(body),
        signal: ctrl.signal,
      });
      return (await res.json().catch(() => undefined)) as Answer | undefined;
    } finally {
      clearTimeout(timer);
    }
  }
}
