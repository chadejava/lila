// chessmen: practice page (/position/:id), "Play this winning position" against the chess.men practice API.
// The browser only talks to lila (/position/move); lila forwards to the API (PRACTICE_API.md).
// Visitors play it out: every legal move is sent, no hints, no evaluation during the game.
// Engine positions ("source":"engine", Chess Stream collection checked by Stockfish): no tablebase behind them, so
// the AI Player is Stockfish in the visitor's browser (lib/ceval, as on the analysis board) and the game is judged
// here: checkmate, stalemate, insufficient material, threefold repetition, 50 moves; "hold the draw" ends after the
// API's targetMoves.
// "Hold the draw" (2026-12-14, TASK #001): the page shows the player's progress ("Move 3 of 10"), counting the
// player's moves only; the game goes on to the target and evaluation changes are never shown.
// "Survive this losing position" (2026-12-14, TASK #004): when the API marks a position `survival`, the player
// defends against the fastest mate; the page shows "Survived 12 of 37 moves" during the game and, at the end, the
// API's two measurements (survival and Defense Accuracy). Nothing about the evaluation is shown before the end.
// Collection puzzles (2026-12-15, TASK #018, goal "mate", e.g. Sam Loyd): the API plays the defence (exact search);
// the page counts the player's moves ("Move 2 of 3"), says nothing during the attempt, and at the end offers
// "Try again" on the same diagram. No hints, no evaluation, no solution, unlimited retries.
// Tablebase positions: when several moves keep the result for the program, the API lists them (`candidates`);
// Stockfish in the browser picks the most testing one and the page sends it back as `reply` (2026-12-13).

import { Chessground } from '@lichess-org/chessground';
import type { Api as CgApi } from '@lichess-org/chessground/api';
import { Chess, makeUci, parseUci } from 'chessops';
import { chessgroundDests } from 'chessops/compat';
import { makeFen, parseFen } from 'chessops/fen';
import { makeSan } from 'chessops/san';
import { makeSquare } from 'chessops/util';

import type { Step } from 'lib/ceval';
import { cmTrack } from 'lib/chessmenAnalytics';
import * as xhr from 'lib/xhr';

import { browserEngine, browserEngineLines, choosePromotion } from './chessmenBoard';

interface PracticePosition {
  id: number;
  fen: string;
  sideToMove: 'white' | 'black';
  goal?: 'win' | 'draw' | 'save' | 'mate';
  source?: 'tablebase' | 'engine' | 'composition';
  objective?: string; // English, with the move count of "hold the draw" ("... for 20 moves.")
  targetMoves?: number | null; // "hold the draw": the player's moves to play (API, 2026-12-14)
  survival?: { maxMoves: number } | null; // a scored Survival exercise (API, 2026-12-14)
}

// think time of the browser Stockfish per move (it plays the defence at full strength)
const engineMovetime = 2000;
// think time when it only chooses among the moves the tablebase allows (all keep the result)
const chooseMovetime = 1000;

interface PracticeOpts {
  position: PracticePosition;
  moveUrl: string;
  text?: Record<string, string>; // chessmen: our texts in the visitor's language (ChessmenUi.practicePage)
  analytics?: Record<string, string>; // chessmen: practice_type, practice_topic (TASK #015)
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
  // Survival, only when the game is over: the two measurements (accuracy null = no meaningful decision)
  survival?: { survived: number; maxMoves: number; decisions: number; correct: number; accuracy: number | null };
  // a visitor without an account (TASK #026 phase 2B): offer "remember my progress" (never a rating)
  guest?: { ask?: boolean; milestone?: number };
}

export function initModule(opts: PracticeOpts): void {
  const root = document.querySelector<HTMLElement>('.cm-practice-page')!;
  const boardEl = root.querySelector<HTMLElement>('.cm-practice-board')!;
  const statusEl = root.querySelector<HTMLElement>('.cm-practice-page__status')!;
  const resultEl = root.querySelector<HTMLElement>('.cm-practice-page__result');
  const survivalMax = opts.position.survival?.maxMoves;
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
  // M-153: the AI Playing Strength. Perfect = the page's own AI Player (the tablebase, or Stockfish for engine positions);
  // Strong or Human = Chess Intelligence in tbase choosing among the browser's Stockfish moves (/position/ai-move), a
  // practice game in the browser like the engine positions. Against them a losing position can really be saved: the
  // goal becomes "Can you hold a draw?" and a draw or a win solves it; Survival's "Survived x of y" is for Perfect only.
  let strength: 'perfect' | 'strong' | 'human' = 'perfect';
  const ciMode = () => strength !== 'perfect';
  const objectiveEl = document.querySelector<HTMLElement>('.cm-flagship__objective strong');
  const objectiveText = objectiveEl?.textContent || '';
  // the API sends the target; the objective's wording only as a fallback for an older API
  const holdMoves =
    opts.position.targetMoves || Number(/(\d+) moves/.exec(opts.position.objective || '')?.[1] || 20);

  const status = (text: string) => (statusEl.textContent = text);
  const txt = (key: string, fallback: string) => opts.text?.[key] ?? fallback;

  // "Your move." and, for "hold the draw", the player's progress: "Move 3 of 10." (the player's moves only)
  const yourMove = () => {
    const text = txt('practice.yourMove', 'Your move.');
    if (ciMode() && goal === 'save') return text;
    if (survivalMax) {
      const survived = txt('practice.survival.progress', 'Survived {0} of {1} moves.')
        .replace('{0}', String(Math.floor(moves.length / 2)))
        .replace('{1}', String(survivalMax));
      return `${text} ${survived}`;
    }
    if (goal !== 'draw' && goal !== 'mate') return text;
    const next = Math.min(Math.ceil(moves.length / 2) + 1, holdMoves);
    const progress = txt('practice.progress', 'Move {0} of {1}.')
      .replace('{0}', String(next))
      .replace('{1}', String(holdMoves));
    return `${text} ${progress}`;
  };

  // the end-of-game message from the API's outcome code, in the visitor's language (the API's message is English)
  const outcomeText = (outcome: string, englishMessage: string) => {
    // M-153: against Strong or Human the goal of a Survive position is a draw, so a mate is "the draw slipped away"
    const goal = ciMode() && opts.position.goal === 'save' ? 'draw' : opts.position.goal || 'win';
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

  // ---------- analytics (TASK #015 phase 1B): started, completed, retried; once per attempt ----------
  let cmStarted = false;
  let cmDone = false;
  const cmBase = () => ({ ...(opts.analytics || {}), entry_point: 'practice_page' });
  const cmOutcome = (code?: string | null): string =>
    !code
      ? 'other'
      : code.startsWith('win')
        ? 'win'
        : code === 'loss' || code === 'held' || code === 'draw' || code === 'solved' || code === 'failed'
          ? code
          : 'other';
  const cmCompleted = (outcome: string) => {
    if (cmDone || !cmStarted) return;
    cmDone = true;
    cmTrack('practice_completed', { ...cmBase(), practice_outcome: outcome });
  };

  reset();
  root.querySelector('.cm-practice-restart')!.addEventListener('click', () => {
    if (busy) return;
    if (cmStarted) cmTrack('practice_retried', cmBase());
    reset();
  });


  function reset() {
    root.classList.remove('cm-practice-page--solved');
    pos = Chess.fromSetup(parseFen(opts.position.fen).unwrap()).unwrap();
    moves = [];
    sans = [];
    steps = [{ ply: (pos.fullmoves - 1) * 2 + (pos.turn === 'white' ? 0 : 1), fen: makeFen(pos.toSetup()) }];
    keys = [positionKey()];
    finished = false;
    cmStarted = false;
    cmDone = false;
    showResult();
    renderMoves();
    sync();
    status(yourMove());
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
    const promo = promotes ? await choosePromotion(boardEl, player, dest, txt) : '';
    if (promo === undefined) return sync(); // cancelled: the pawn goes back
    if (!cmStarted) {
      cmStarted = true;
      cmTrack('practice_started', cmBase());
    }
    await send(orig + dest + promo);
  }

  async function send(uci: string) {
    if (engineMode || ciMode()) return playEngine(uci);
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
    if (finished && !answer.survival) cmCompleted(cmOutcome(answer.outcome));
    if (finished && answer.survival) return finishSurvival(answer);
    // a puzzle (TASK #025): not solved -> the attempt stays visible a moment, then the same diagram comes back with
    // an encouraging line (unlimited attempts, never the solution); solved -> a short celebration and the focus on
    // "Another puzzle"
    if (finished && goal === 'mate' && answer.outcome === 'failed') return puzzleRetry(answer);
    if (finished && goal === 'mate' && answer.outcome === 'solved') return puzzleSolved(answer);
    status(
      finished
        ? (answer.outcome && outcomeText(answer.outcome, answer.message || '')) ||
            answer.message ||
            txt('practice.over', 'The game is over.')
        : yourMove(),
    );
  }

  // ---------- puzzles (TASK #025) ----------

  function puzzleRetry(answer: MoveAnswer) {
    status(outcomeText('failed', answer.message || ''));
    busy = true;
    sync();
    setTimeout(() => {
      busy = false;
      reset();
      status(txt('practice.puzzleReset', 'Good try! The position is back: look for another idea.'));
    }, 1600);
  }

  function puzzleSolved(answer: MoveAnswer) {
    status(
      `${outcomeText('solved', answer.message || '')} ${txt('practice.solvedCheer', 'Well done! Ready for another one?')}`,
    );
    root.classList.remove('cm-practice-page--solved');
    void root.offsetWidth; // restart the animation when solved again after "Try again"
    root.classList.add('cm-practice-page--solved');
    root.querySelector<HTMLElement>('.cm-practice-next')?.focus();
    if (answer.guest?.ask) offerRemember();
  }

  // "Remember your progress on this device for 90 days?" once, after a solved puzzle; no pop-up, play goes on
  function offerRemember() {
    if (root.querySelector('.cm-remember')) return;
    const box = document.createElement('div');
    box.className = 'cm-remember';
    const question = document.createElement('p');
    question.textContent = txt('practice.remember.ask', 'Remember your progress on this device for 90 days?');
    const answer = (yes: boolean) => async () => {
      box.querySelectorAll('button').forEach(b => (b.disabled = true));
      try {
        await fetch('/guest/remember', { method: 'POST', body: yes ? 'yes' : 'no', credentials: 'same-origin' });
      } catch {
        // nothing lost: the question comes back after the next solved puzzle
      }
      if (!yes) return box.remove();
      box.replaceChildren(question);
      question.textContent = txt('practice.remember.saved', 'Done. Your progress is remembered on this device.');
    };
    const button = (yes: boolean, text: string) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = yes ? 'button' : 'button button-empty';
      b.textContent = text;
      b.addEventListener('click', answer(yes));
      return b;
    };
    box.append(
      question,
      button(true, txt('practice.remember.yes', 'Yes, remember')),
      button(false, txt('practice.remember.no', 'No thanks')),
    );
    statusEl.after(box);
  }

  // ---------- Survival: the result at the end ----------

  function finishSurvival(answer: MoveAnswer) {
    cmCompleted(answer.outcome === 'survived' ? 'survived' : 'escaped');
    const s = answer.survival!;
    const fill = (key: string, fallback: string, ...args: (string | number)[]) =>
      args.reduce<string>((t, a, i) => t.replace(`{${i}}`, String(a)), txt(key, fallback));
    const lines: [string, boolean][] = [];
    if (answer.outcome === 'survived') {
      status(fill('practice.survival.done', 'Survival challenge completed'));
    } else {
      // a draw or a win against perfect play: recognised, and logged by the API for investigation
      status(
        answer.outcome === 'escaped-win'
          ? fill('practice.survival.escapedWin', 'You won! A remarkable result.')
          : fill('practice.survival.escapedDraw', 'You escaped with a draw! A remarkable result.'),
      );
      lines.push([fill('practice.survival.unexpected', 'This result is unexpected for this position.'), false]);
    }
    lines.push([fill('practice.survival.survived', 'You survived {0} of {1} moves.', s.survived, s.maxMoves), false]);
    lines.push([
      s.accuracy === null
        ? fill('practice.survival.accuracyNA', 'Defense accuracy: N/A')
        : fill('practice.survival.accuracy', 'Defense accuracy: {0}%', s.accuracy),
      true,
    ]);
    lines.push([
      s.decisions > 0
        ? fill('practice.survival.decisions', 'You found the best defense in {0} of {1} decisions.', s.correct, s.decisions)
        : fill('practice.survival.noDecisions', 'No real decisions in this game.'),
      false,
    ]);
    showResult(lines);
  }

  function showResult(lines: [string, boolean][] = []) {
    if (!resultEl) return;
    resultEl.replaceChildren(
      ...lines.map(([text, strong]) => {
        const p = document.createElement('p');
        if (strong) {
          const b = document.createElement('strong');
          b.textContent = text;
          p.append(b);
        } else p.textContent = text;
        return p;
      }),
    );
    resultEl.hidden = lines.length === 0;
  }

  // ---------- engine positions: Stockfish in the browser ----------

  async function postMove(body: object): Promise<MoveAnswer> {
    const res = await xhr.jsonAnyResponse(opts.moveUrl, { method: 'POST', body: JSON.stringify(body) });
    return await res.json();
  }

  const engine = browserEngine(opts.position.fen);
  const engineMove = (only?: string[], movetime = engineMovetime) => engine(steps, { movetime, only });

  // the game is over: the outcome code (the same codes as the API, texts practice.outcome.*), else undefined
  function gameEnd(): string | undefined {
    if (pos.isCheckmate()) return pos.turn === player ? 'loss' : goal === 'save' ? 'win-recovered' : 'win-clean';
    const repetition = keys.filter(k => k === keys[keys.length - 1]).length >= 3;
    if (pos.isStalemate() || pos.isInsufficientMaterial() || pos.halfmoves >= 100 || repetition)
      return goal === 'draw' ? 'held' : goal === 'save' ? 'saved' : 'draw';
    return undefined;
  }

  function finish(outcome: string, lastMove?: [Key, Key]) {
    finished = true;
    cmCompleted(cmOutcome(outcome));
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
    const best = ciMode() ? await ciMove() : await engineMove();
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
    status(yourMove());
  }

  // ---------- M-153: Strong or Human, Chess Intelligence in tbase ----------

  type CiSession = {
    sessionId: string;
    sessionToken: string;
    expires: string;
    engine?: { multiPv?: number; searchTimeMs?: number };
  };
  type CiCandidate = { move: string; score: { type: 'cp' | 'mate'; value: number } };
  let ciSession: CiSession | undefined;
  const lines = browserEngineLines(opts.position.fen);
  let ciTurn = 0;
  let ciGame = Date.now().toString(36);

  async function ciSessionGet(fresh = false): Promise<CiSession> {
    if (!fresh && ciSession && Date.parse(ciSession.expires) > Date.now() + 60_000) return ciSession;
    const res = await xhr.jsonAnyResponse('/position/ai-session', { method: 'POST', body: '{}' });
    const js = (await res.json().catch(() => undefined)) as (CiSession & { ok?: boolean }) | undefined;
    if (!res.ok || !js?.ok) throw new Error('session');
    return (ciSession = js);
  }

  // the AI Player's move at the chosen strength, or undefined when it cannot be had
  async function ciMove(): Promise<string | undefined> {
    const fen = makeFen(pos.toSetup());
    const legal: string[] = [];
    for (const [from, tos] of pos.allDests()) for (const to of tos) legal.push(makeUci({ from, to }));
    try {
      let s = await ciSessionGet();
      let candidates: CiCandidate[] = [];
      let depth = 0;
      let millis = 0;
      const promotes = legal.some(u => pos.board.get(parseSquareOf(u))?.role === 'pawn' && /[18]$/.test(u));
      if (legal.length === 1 && !promotes) candidates = [{ move: legal[0], score: { type: 'cp', value: 0 } }];
      else {
        const found = await lines(steps, s.engine?.multiPv || 10, s.engine?.searchTimeMs || 300);
        if (!found?.lines.length) return undefined;
        depth = found.depth;
        millis = found.millis;
        for (const l of found.lines) {
          const m = parseUci(l.uci);
          if (!m || !pos.isLegal(m) || candidates.some(c => c.move === l.uci)) continue;
          candidates.push({
            move: l.uci,
            score: l.mate !== undefined ? { type: 'mate', value: l.mate } : { type: 'cp', value: l.cp ?? 0 },
          });
        }
      }
      if (!candidates.length) return undefined;
      const requestId = `p${steps[steps.length - 1].ply}-${++ciTurn}`;
      const body = (sess: CiSession) => ({
        sessionId: sess.sessionId,
        sessionToken: sess.sessionToken,
        requestId,
        fen,
        ply: steps[steps.length - 1].ply,
        difficulty: strength,
        gameId: `practice-${opts.position.id}-${ciGame}`,
        timing: { timeControl: 'rapid' },
        engine: { name: 'Stockfish', depth, searchTimeMs: Math.round(millis), scorePerspective: 'white' },
        candidates,
      });
      const ask = async (sess: CiSession) => {
        const res = await xhr.jsonAnyResponse('/position/ai-move', {
          method: 'POST',
          body: JSON.stringify(body(sess)),
        });
        return (await res.json().catch(() => undefined)) as
          | { ok?: boolean; code?: string; move?: string }
          | undefined;
      };
      let answer = await ask(s);
      if (answer?.code === 'session') {
        s = await ciSessionGet(true);
        answer = await ask(s);
      }
      return answer?.ok && answer.move && legal.includes(answer.move.slice(0, 4)) ? answer.move : undefined;
    } catch {
      return undefined;
    }
  }

  function parseSquareOf(uci: string) {
    const m = parseUci(uci);
    return m && 'from' in m ? m.from : 0;
  }

  for (const radio of document.querySelectorAll<HTMLInputElement>('input[name="cm-strength"]'))
    radio.addEventListener('change', () => {
      if (!radio.checked) return;
      if (busy) {
        // the AI Player is moving: the choice waits for the next game
        const current = document.querySelector<HTMLInputElement>(`input[name="cm-strength"][value="${strength}"]`);
        if (current) current.checked = true;
        return;
      }
      strength = radio.value === 'strong' || radio.value === 'human' ? radio.value : 'perfect';
      ciGame = Date.now().toString(36);
      if (objectiveEl)
        objectiveEl.textContent =
          ciMode() && goal === 'save' ? txt('practice.holdDraw', 'Can you hold a draw?') : objectiveText;
      reset();
    });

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
