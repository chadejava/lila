// chessmen: lesson page (/lesson/:key), a student plays a lesson's chapters against the computer.
// The lesson player is in tbase (docs/LESSON_PLAYER.md): the browser only talks to lila (/lesson/move), lila
// forwards to tbase. The page never sees the lesson's rules or answers, only the chapters' start, intro and goal.
// Each call brings all moves since the chapter's start (tbase keeps nothing between moves). tbase answers with the
// computer's move, or asks the browser to choose among equal moves (`candidates`) or to search with Stockfish at a
// strength (`search`); the page then sends the move it found back as `reply`.

import { Chessground } from '@lichess-org/chessground';
import type { Api as CgApi } from '@lichess-org/chessground/api';
import { Chess, parseUci } from 'chessops';
import { chessgroundDests } from 'chessops/compat';
import { makeFen, parseFen } from 'chessops/fen';
import { makeSan } from 'chessops/san';
import { makeSquare } from 'chessops/util';

import type { Step } from 'lib/ceval';
import * as xhr from 'lib/xhr';

import { browserEngine, choosePromotion } from './chessmenBoard';

interface LessonChapter {
  id: string;
  title: string;
  kind: string; // play | read | drill | quiz (only "play" is played here so far)
  orientation?: string;
  intro?: string;
  fen: string;
  student?: 'white' | 'black' | null;
  computerFirst?: boolean;
  goal?: { student: string; moves: number } | null;
}

interface Lesson {
  key: string;
  version: string;
  title: string;
  chapters: LessonChapter[];
}

interface LessonOpts {
  lesson: Lesson;
  lang: string;
  moveUrl: string;
  chapter?: string;
  text?: Record<string, string>;
}

interface MoveAnswer {
  ok: boolean;
  error?: string;
  maintenance?: boolean;
  programMove?: string | null;
  candidates?: string[] | null;
  search?: { thinkMs: number; elo: number; only?: string[] | null } | null;
  finished?: boolean;
  outcome?: string | null;
}

// think time when Stockfish only chooses among moves that are equally good for the computer
const chooseMovetime = 1000;

export function initModule(opts: LessonOpts): void {
  const root = document.querySelector<HTMLElement>('.cm-lesson-page')!;
  const boardEl = root.querySelector<HTMLElement>('.cm-practice-board')!;
  const statusEl = root.querySelector<HTMLElement>('.cm-practice-page__status')!;
  const listEl = root.querySelector<HTMLElement>('.cm-practice-page__movelist')!;
  const titleEl = root.querySelector<HTMLElement>('.cm-lesson__chapter-title')!;
  const introEl = root.querySelector<HTMLElement>('.cm-lesson__intro')!;
  const goalEl = root.querySelector<HTMLElement>('.cm-lesson__goal')!;
  const chapterButtons = Array.from(root.querySelectorAll<HTMLButtonElement>('[data-chapter]'));

  const txt = (key: string, fallback: string) => opts.text?.[key] ?? fallback;
  const status = (text: string) => (statusEl.textContent = text);
  const playable = opts.lesson.chapters.filter(c => c.kind === 'play' && c.student);

  let ch: LessonChapter;
  let player: Color = 'white';
  let pos: Chess;
  let moves: string[] = []; // uci, student and computer, in order (sent to tbase)
  let sans: string[] = [];
  let steps: Step[] = [];
  let busy = false;
  let finished = false;
  let engine = browserEngine(playable[0]?.fen || 'rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1');

  const cg: CgApi = Chessground(boardEl, {
    coordinates: true,
    animation: { enabled: true, duration: 200 },
    movable: { free: false, showDests: true, events: { after: onUserMove } },
    premovable: { enabled: false },
    draggable: { enabled: true, showGhost: true },
    drawable: { enabled: true },
  });

  if (!playable.length) {
    status(txt('lesson.nothingToPlay', 'This lesson has no chapter to play yet.'));
    return;
  }
  chapterButtons.forEach(btn =>
    btn.addEventListener('click', () => {
      const c = playable.find(c => c.id === btn.dataset.chapter);
      if (c && !busy) start(c);
    }),
  );
  root.querySelector('.cm-practice-restart')!.addEventListener('click', () => !busy && start(ch));
  start(playable.find(c => c.id === opts.chapter) || playable[0]);

  function start(chapter: LessonChapter) {
    ch = chapter;
    player = ch.student || 'white';
    pos = Chess.fromSetup(parseFen(ch.fen).unwrap()).unwrap();
    moves = [];
    sans = [];
    steps = [{ ply: (pos.fullmoves - 1) * 2 + (pos.turn === 'white' ? 0 : 1), fen: makeFen(pos.toSetup()) }];
    finished = false;
    engine = browserEngine(ch.fen);
    titleEl.textContent = ch.title;
    introEl.textContent = ch.intro || '';
    introEl.hidden = !ch.intro;
    goalEl.textContent = goalText();
    chapterButtons.forEach(b => b.setAttribute('aria-current', String(b.dataset.chapter === ch.id)));
    const url = new URL(location.href);
    url.searchParams.set('chapter', ch.id);
    history.replaceState(null, '', url.toString());
    cg.set({ orientation: ch.orientation === 'black' || ch.orientation === 'white' ? ch.orientation : player });
    renderMoves();
    sync();
    if (ch.computerFirst) void ask(undefined);
    else status(txt('practice.yourMove', 'Your move.'));
  }

  function goalText(): string {
    const g = ch.goal;
    if (!g || !g.student || g.student === 'none') return txt('lesson.goal.none', 'Play it out.');
    const key = g.student === 'mate' && !g.moves ? 'lesson.goal.mateAny' : `lesson.goal.${g.student}`;
    return txt(key, g.student).replace('{0}', String(g.moves));
  }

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
    return 'from' in move ? [makeSquare(move.from), makeSquare(move.to)] : undefined;
  }

  async function onUserMove(orig: Key, dest: Key) {
    if (busy || finished) return;
    const piece = cg.state.pieces.get(dest);
    const promotes = piece?.role === 'pawn' && (dest[1] === '8' || dest[1] === '1');
    const promo = promotes ? await choosePromotion(boardEl, player, dest, txt) : '';
    if (promo === undefined) return sync();
    const uci = orig + dest + promo;
    const last = play(uci);
    if (!last) return sync();
    renderMoves();
    sync(last);
    await ask(uci, last);
  }

  async function post(body: object): Promise<MoveAnswer> {
    const res = await xhr.jsonAnyResponse(opts.moveUrl, {
      method: 'POST',
      body: JSON.stringify({
        key: opts.lesson.key,
        lang: opts.lang,
        version: opts.lesson.version,
        chapter: ch.id,
        ...body,
      }),
    });
    return await res.json();
  }

  // the student's move (or none, when the computer starts) to tbase, then the computer's answer
  async function ask(uci: string | undefined, last?: [Key, Key]) {
    const before = { pos: pos.clone(), sans: [...sans], steps: [...steps] };
    const sent = [...moves];
    if (uci) {
      // undo the local move for the snapshot: the student's move is already on the board
      before.pos = Chess.fromSetup(parseFen(steps[steps.length - 2].fen).unwrap()).unwrap();
      before.sans = sans.slice(0, -1);
      before.steps = steps.slice(0, -1);
    }
    busy = true;
    sync(last);
    status(txt('practice.thinking', 'AI Player is thinking…'));

    let answer: MoveAnswer;
    try {
      answer = await post({ moves: sent, uci: uci || '', choose: true });
      if (answer.ok && !answer.finished && !answer.programMove) {
        let pick: string | undefined;
        if (answer.candidates?.length) {
          pick = (await engine(steps, { movetime: chooseMovetime, only: answer.candidates })) ?? answer.candidates[0];
          if (!answer.candidates.includes(pick)) pick = answer.candidates[0];
        } else if (answer.search) {
          pick = await engine(steps, {
            movetime: answer.search.thinkMs || 1000,
            elo: answer.search.elo || undefined,
            only: answer.search.only?.length ? answer.search.only : undefined,
          });
          if (!pick) answer = { ok: false, error: 'engine' };
        }
        if (pick) answer = await post({ moves: sent, uci: uci || '', reply: pick });
      }
    } catch {
      answer = { ok: false, error: 'resting', maintenance: true };
    }
    busy = false;

    if (!answer.ok) {
      pos = before.pos;
      sans = before.sans;
      steps = before.steps;
      renderMoves();
      sync();
      status(
        answer.error === 'engine'
          ? txt('practice.engineFailed', 'The AI Player could not start in this browser.')
          : answer.maintenance
            ? txt('practice.resting', 'Practice is resting. Please come back later.')
            : answer.error === 'The lesson has changed. Please start again.'
              ? txt('lesson.changed', 'The lesson has changed. Please reload the page.')
              : txt('practice.refused', 'That move was not accepted. Try again.'),
      );
      return;
    }

    if (uci) moves.push(uci);
    let lastMove = last;
    if (answer.programMove) {
      moves.push(answer.programMove);
      lastMove = play(answer.programMove) || last;
    }
    finished = !!answer.finished;
    renderMoves();
    sync(lastMove);
    status(finished ? outcomeText(answer.outcome || '') : txt('practice.yourMove', 'Your move.'));
  }

  function outcomeText(outcome: string): string {
    const studentMoves = String(Math.ceil(moves.length / 2));
    const t =
      opts.text?.[`lesson.outcome.${outcome}`] ??
      opts.text?.[`practice.outcome.${outcome}`] ??
      txt('practice.over', 'The game is over.');
    return t.replace('{0}', studentMoves);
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
