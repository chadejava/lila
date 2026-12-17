// chessmen: "Can you win this position?" card on the home page (ChessmenUi.practiceFlagship).
// A one-minute countdown, then a new position from lila (/position/random), shown in place.
// Paused while the pointer is over the card or the keyboard focus is in it: the player may be thinking.
// The countdown is a button: pointing at it shows "↻ New position", a click loads a new position at once.
// TASK #027 phase 1.2: now and then queen odds instead ("Can you win with an extra queen?"), chosen by lila.

import { initMiniBoard } from 'lib/view';
import * as xhr from 'lib/xhr';
import { cmTrack } from 'lib/chessmenAnalytics';

const period = 60;

export function startPracticeRefresh(): void {
  const card = document.querySelector<HTMLElement>('.cm-flagship');
  const timer = card?.querySelector<HTMLButtonElement>('.cm-refresh');
  if (!card || !timer) return;

  let id = timer.dataset.id || '0';
  // TASK #027 phase 1.2: the card may show queen odds instead of a winning position (never twice in a row)
  let queenOdds = timer.dataset.qo === '1';
  const shown = () =>
    cmTrack(
      'featured_position_shown',
      { practice_type: 'queen_odds', entry_point: 'home' },
      { once: 'qo-hero', onceMinutes: 30 },
    );
  if (queenOdds) shown();
  let left = period;
  let hovered = false;
  let onTimer = false;
  let focused = false;
  let loading = false;

  const paused = () => hovered || focused || loading || document.hidden;
  // seconds only ("60s"), so it never reads like one hour; "⏸" while paused (pointer over the card)
  const show = () => {
    const pausedNow = hovered || focused;
    timer.textContent = onTimer ? `↻ ${timer.dataset.now || ''}` : `${pausedNow ? '⏸ ' : ''}${left}s`;
    timer.classList.toggle('cm-refresh--paused', pausedNow && !onTimer);
  };

  card.addEventListener('mouseenter', () => ((hovered = true), show()));
  card.addEventListener('mouseleave', () => ((hovered = false), show()));
  card.addEventListener('focusin', () => ((focused = true), show()));
  card.addEventListener('focusout', () => ((focused = card.contains(document.activeElement)), show()));
  timer.addEventListener('mouseenter', () => ((onTimer = true), show()));
  timer.addEventListener('mouseleave', () => ((onTimer = false), show()));
  timer.addEventListener('click', () => {
    if (!loading) load();
  });

  setInterval(() => {
    if (paused()) return;
    left--;
    if (left <= 0) load();
    show();
  }, 1000);

  async function load() {
    loading = true;
    try {
      // text: objective and topic name in the visitor's language (Main.practiceRandom)
      const { position, queenOdds: qo, text } = await xhr.json(
        `/position/random?exclude=${id}${queenOdds ? '&qo=1' : ''}`,
      );
      if (qo?.fen) renderQueenOdds(qo, text || {});
      else if (position?.fen) render(position, text || {});
    } catch {
      // the API is resting: keep the current position and try again next minute
    }
    left = period;
    loading = false;
    show();
  }

  function setTitle(title?: string) {
    const h = card!.querySelector('#cm-flagship-title');
    if (h && title) h.textContent = title;
  }

  function setBoard(fen: string, color: string) {
    const old = card!.querySelector<HTMLElement>('.cm-flagship__board .mini-board');
    if (!old) return;
    const board = document.createElement('div');
    board.className = 'mini-board cg-wrap is2d';
    board.setAttribute('data-state', `${fen.split(' ')[0]},${color === 'black' ? 'black' : 'white'},`);
    old.replaceWith(board);
    initMiniBoard(board);
  }

  // queen odds: the start without the computer's queen, seen from the visitor's colour; Play opens /queen-odds
  function renderQueenOdds(
    q: { fen: string; color: string; url: string },
    text: { title?: string; objective?: string; name?: string; button?: string },
  ) {
    id = '0';
    queenOdds = true;
    setTitle(text.title);
    const params = JSON.stringify({ practice_type: 'queen_odds', entry_point: 'home' });
    card!.querySelectorAll<HTMLAnchorElement>('.cm-flagship__board, .cm-flagship__play').forEach(a => {
      a.href = q.url;
      a.setAttribute('data-cm-params', params);
    });
    const goal = card!.querySelector('.cm-flagship__goal');
    if (goal && text.objective) goal.textContent = text.objective;
    const name = card!.querySelector('.cm-flagship__name');
    if (name) name.textContent = text.name || '';
    const label = card!.querySelector<HTMLElement>('.cm-flagship__collection');
    if (label) label.hidden = true;
    const play = card!.querySelector('.cm-flagship__play-text');
    if (play && text.button) play.textContent = text.button;
    setBoard(q.fen, q.color);
    shown();
  }

  function render(
    p: { id: number; fen: string; sideToMove: string; topic?: string; objective?: string; goal?: string },
    text: { title?: string; objective?: string; name?: string; button?: string; collection?: string },
  ) {
    id = String(p.id);
    queenOdds = false;
    setTitle(text.title);
    const url = `/position/${p.id}`;
    // only the board and the main button: the "Survive" and "Hold" links point elsewhere (/position/next?goal=…)
    card!
      .querySelectorAll<HTMLAnchorElement>('.cm-flagship__board, .cm-flagship__play')
      .forEach(a => (a.href = url));
    const goal = card!.querySelector('.cm-flagship__goal');
    if (goal && (text.objective || p.objective)) goal.textContent = text.objective || p.objective!;
    const name = card!.querySelector('.cm-flagship__name');
    if (name) name.textContent = text.name || p.topic || '';
    // a curated collection's puzzle (TASK #018): its small label and "Try this puzzle"; hidden for the others
    const puzzle = p.goal === 'mate' && !!text.collection;
    const label = card!.querySelector<HTMLElement>('.cm-flagship__collection');
    if (label) {
      label.hidden = !puzzle;
      const span = label.querySelector('.cm-collection-label');
      if (span) span.textContent = puzzle ? text.collection! : '';
    }
    const play = card!.querySelector('.cm-flagship__play-text');
    if (play && text.button) play.textContent = text.button;
    const params = JSON.stringify({ practice_type: puzzle ? 'puzzle' : 'win', entry_point: 'home' });
    card!
      .querySelectorAll<HTMLElement>('.cm-flagship__board, .cm-flagship__play')
      .forEach(a => a.setAttribute('data-cm-params', params));
    setBoard(p.fen, p.sideToMove);
  }
}
