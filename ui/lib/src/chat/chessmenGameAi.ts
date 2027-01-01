// chessmen: M-316, the "Chessmen AI" tab beside Notes on a finished game of one's own. Play stays thin: the tab
// only asks the chess.men site (its api/play/game-ai, with the chess.men cookie). Who may ask, the facts, the words
// for the model, the call and the log all stay on the site. The tab stays hidden until the site says it is on.
// The answer comes as parts: text, a move of this game (click = show that position on the board) or a move of a
// better idea that was not played (M-321: click = the BIG board shows the idea as a side line, framed in violet with
// the label "Idea: 21.Qd1" and "Back to the game"; the moves come with the answer, so no call to the server).
// M-327: a question is a job on the site. While it works, the tab shows a calm line with the real step and asks the
// site every 3 seconds how far it is (never Claude). Each question has its own id: sending it again (a lost reply,
// a reload) finds the same job, so the tab never makes the member pay twice. Only "Try again" asks again.
// M-349: the site saves the chat: the tab shows it when it opens, on every device, with "Delete this chat". While
// the full check of the game is still running the line says so, and the answer comes by itself. A failed question
// goes back into the box, with one calm sentence and "Try again".

import { h, type VNode } from 'snabbdom';

import { dispatchChessgroundResize } from '../chessgroundResize';
import type { ChatPlugin } from './interfaces';

type Part =
  | { t: 'text'; v: string }
  | { t: 'ply'; ply: number; v: string }
  | { t: 'line'; v: string; idea: string; ucis: string[]; from: number; eval?: string; see?: string };

// M-321: an idea shown on the big board. `from` is the ply of the move that was played instead.
export interface CmIdea {
  from: number;
  ucis: string[];
  label: string; // "Idea: 21.Qd1"
  back: string; // "Back to the game"
}

// what the page (analysis or round) does for the tab
export interface CmAiHost {
  jump: (ply: number) => void; // a move of the game: also leaves an idea
  idea: (idea: CmIdea) => void; // show an idea on the big board
}

// the label on the edge of the board's frame and the button beside it; the page adds the class cm-idea to its board
export const cmIdeaBar = (idea: CmIdea, back: () => void): VNode =>
  h('div.cm-idea__bar', [
    h('span.cm-idea__label', idea.label),
    h(
      'button.button.button-thin.cm-idea__back',
      { attrs: { type: 'button' }, on: { click: back } },
      idea.back,
    ),
  ]);

// the board moves down a little while an idea is shown (room for the label): the board is measured again, so that a
// click still lands on the right square. The page calls this on every render with "is an idea shown".
let ideaShown = false;
export const cmIdeaTrack = (shown: boolean): void => {
  if (shown === ideaShown) return;
  ideaShown = shown;
  requestAnimationFrame(() => dispatchChessgroundResize());
};

// a board out of sight (a phone, where the tab is below the board) is scrolled into view; the chat itself never moves
export const cmShowBoard = (): void => {
  const board = document.querySelector('.main-board');
  if (!board) return;
  const r = board.getBoundingClientRect();
  if (r.top < 0 || r.bottom > window.innerHeight)
    board.scrollIntoView({ block: 'center', behavior: 'smooth' });
};

interface Texts {
  tab: string;
  intro: string;
  placeholder: string;
  ask: string;
  wait: string;
  notPlayed: string;
  back: string;
  played?: string;
  idea?: string;
  ideaLabel?: string;
  metaTitle?: string;
  quick: string[];
  thinking?: string[]; // M-327: game, moments, comparing, writing
  lost?: string;
  retry?: string;
  see?: Record<string, string>; // M-328: easy, moment, hard
  full?: string; // M-349: the full check of the game is still running
  deleteChat?: string;
  deleteConfirm?: string;
  queue?: string; // chessmen M-377: the place in the Free Model's queue ("{0}")
}

// chessmen M-377: under a free answer: "Ask Haiku or Sonnet" (the same question with that model and the member's
// own key), or a link to My AI when there is no key yet
interface Compare {
  text: string; // "Ask {0} or {1}"
  names: string[];
  models?: { id: string; label: string }[];
  url?: string;
}

interface Link {
  url: string;
  label: string;
}

interface Turn {
  q: string;
  parts?: Part[];
  message?: string;
  link?: Link;
  meta?: string;
  job?: string; // M-327: the question's id while the site works on it
  step?: string;
  since: number; // when the question (or its current step) started, for the thinking line
  stepSince: number;
  fails: number; // checks in a row without a reply
  retry?: boolean; // failed or too slow: "Try again"
  asked?: Asked; // chessmen M-344: one small question after a review (buttons and "Skip")
  place?: number; // chessmen M-377: questions ahead in the Free Model's queue
  compare?: Compare; // chessmen M-377
  model?: string; // chessmen M-377: this question asked with another model (from the compare link)
}

interface Asked {
  k: string;
  q: string;
  opts: { v: string; l: string }[];
  done?: string; // the site's thanks once answered
}

// M-327: a site answer that may be tried again by the member (never automatically)
const retryable = (state?: string) =>
  state === 'timeout' ||
  state === 'error' ||
  state === 'gone' ||
  state === 'busy' ||
  state === 'wait' ||
  !state;

const newJobId = (): string =>
  typeof crypto !== 'undefined' && 'randomUUID' in crypto
    ? crypto.randomUUID()
    : `j${Date.now().toString(36)}${Math.random().toString(36).slice(2, 12)}`;

export const chessmenGameAi = (
  siteMenuUrl: string,
  gameId: string,
  number: string,
  host: CmAiHost,
): ChatPlugin | undefined => {
  let site: string;
  try {
    site = new URL(siteMenuUrl).origin;
  } catch {
    return undefined;
  }
  const lang = document.documentElement.lang?.startsWith('id') ? 'id' : 'en';
  const url = `${site}/api/play/game-ai`;
  let texts: Texts | undefined;
  let hasKey = false;
  let keyNote = '';
  let settings: Link | undefined;
  let busy = false;
  const turns: Turn[] = [];
  let timer: number | undefined;

  const plugin: ChatPlugin = {
    key: 'chessmenAi',
    first: true, // M-321: the first tab, open by default
    name: lang === 'id' ? 'AI Saya' : 'My AI', // chessmen: M-374, the name "My AI" (was "Chessmen AI")
    kidSafe: true,
    isDisabled: () => !texts,
    view,
  };
  const redraw = () => plugin.redraw?.();

  fetch(`${url}?game=${gameId}&n=${number}&lang=${lang}`, {
    credentials: 'include',
  })
    .then(r => (r.ok ? r.json() : undefined))
    .then(d => {
      if (d?.on && d.texts) {
        texts = d.texts;
        hasKey = !!d.hasKey;
        keyNote = d.keyNote || '';
        settings = d.link;
        const now = Date.now();
        // chessmen M-349: the saved chat of this game (also from another device)
        if (Array.isArray(d.chat))
          for (const c of d.chat) {
            if (typeof c?.q !== 'string') continue;
            const turn: Turn = { q: c.q, since: now, stepSince: now, fails: 0, meta: c.meta };
            if (c.state === 'working' && c.job) Object.assign(turn, { job: c.job, step: 'game' });
            else if (c.state === 'ok' && Array.isArray(c.parts)) turn.parts = c.parts;
            else Object.assign(turn, { message: c.message || '…', retry: retryable(c.state) });
            turns.push(turn);
          }
        if (d.open?.job && d.open.q && !turns.some(t => t.job === d.open.job)) {
          // M-327: a question still open from before a reload: follow it, never send it again
          turns.push({ q: d.open.q, job: d.open.job, step: 'game', since: now, stepSince: now, fails: 0 });
        }
        if (turns.some(t => t.job)) {
          busy = true;
          tick();
        }
        redraw();
      }
    })
    .catch(() => {}); // no site, no tab: the game page works as usual

  const finish = (turn: Turn, d: any) => {
    turn.job = undefined;
    turn.fails = 0;
    turn.meta = typeof d?.meta === 'string' ? d.meta : undefined;
    if (d?.state === 'ok') {
      turn.parts = d.parts;
      if (d.compare?.text && Array.isArray(d.compare.names)) turn.compare = d.compare; // chessmen M-377
      if (d.ask?.k && d.ask.q && Array.isArray(d.ask.opts)) turn.asked = d.ask; // chessmen M-344
    }
    else {
      turn.message = d?.message || '…';
      turn.link = d?.link;
      turn.retry = retryable(d?.state);
      if (d?.state === 'nokey' || d?.state === 'wrong' || d?.state === 'nocredit') hasKey = false;
      // chessmen M-349: the question goes back into the box, so nothing typed is lost
      const input = document.querySelector<HTMLTextAreaElement>('.cm-gai__input');
      if (turn.retry && input && !input.value) input.value = turn.q;
    }
    busy = false;
    clearTimeout(timer);
    timer = undefined;
    redraw();
  };

  // a reply from the site: still working (the step), or the answer
  const handle = (turn: Turn, d: any) => {
    turn.fails = 0;
    // chessmen M-349: the same question already running (another device): follow that one
    if (typeof d?.job === 'string' && d.job && turn.job && d.job !== turn.job) turn.job = d.job;
    if (d?.state !== 'working') return finish(turn, d);
    if (d.step && d.step !== turn.step) {
      turn.step = d.step;
      turn.stepSince = Date.now();
    }
    turn.place = typeof d.place === 'number' ? d.place : undefined; // chessmen M-377
  };

  const failed = (turn: Turn) => {
    turn.fails++;
  };

  // M-327: every second the thinking line may change; every 3 seconds one light check at the site (never Claude).
  // No checks while the tab is out of sight or the page is hidden; they stop when the answer is there.
  let lastCheck = 0;
  const tick = () => {
    clearTimeout(timer);
    const turn = turns.find(t => t.job);
    if (!turn) return (timer = undefined);
    redraw();
    const shown = !document.hidden && !!document.querySelector('.cm-gai__turns');
    if (shown && Date.now() - lastCheck >= 3000) {
      lastCheck = Date.now();
      fetch(`${url}?game=${gameId}&n=${number}&job=${encodeURIComponent(turn.job!)}&lang=${lang}`, {
        credentials: 'include',
      })
        .then(r => (r.ok ? r.json() : Promise.reject()))
        .then(d => turn.job && handle(turn, d))
        .catch(() => turn.job && failed(turn))
        .finally(redraw);
    }
    timer = setTimeout(tick, 1000);
  };

  const send = (turn: Turn) => {
    const now = Date.now();
    Object.assign(turn, {
      parts: undefined,
      message: undefined,
      link: undefined,
      meta: undefined,
      retry: false,
      job: newJobId(),
      step: 'game',
      since: now,
      stepSince: now,
      fails: 0,
    });
    busy = true;
    lastCheck = now; // the first check comes 3 seconds after the question
    redraw();
    // chessmen M-344: caps=ask: this tab can show the small question after a review
    const body = new URLSearchParams({ game: gameId, n: number, q: turn.q, lang, job: turn.job!, caps: 'ask' });
    if (turn.model) body.set('model', turn.model); // chessmen M-377: the compare link
    fetch(url, { method: 'POST', credentials: 'include', body })
      .then(r => (r.ok ? r.json() : Promise.reject()))
      .then(d => turn.job && handle(turn, d))
      .catch(() => turn.job && failed(turn)) // the checks find out whether the site got it; never sent again
      .finally(() => {
        if (turn.job) tick();
      });
  };

  const ask = (q: string, model?: string) => {
    q = q.trim();
    if (!q || busy || !texts) return;
    const now = Date.now();
    const turn: Turn = { q, since: now, stepSince: now, fails: 0, model };
    turns.push(turn);
    send(turn);
  };

  // M-327: the words of the real step; while Claude works: "comparing", then "writing"; unknown: they rotate
  const thinkingLine = (turn: Turn): string => {
    const w = texts?.thinking?.length === 4 ? texts.thinking : undefined;
    if (!w) return texts?.wait || '…';
    const inStep = Date.now() - turn.stepSince;
    switch (turn.step) {
      case 'game':
        return w[0];
      case 'moments':
        return w[1];
      case 'asking':
        return inStep < 3000 ? w[2] : w[3];
      case 'writing':
        return w[3];
      case 'full': // chessmen M-349
        return texts?.full || w[1];
      case 'queue': // chessmen M-377
        return turn.place && texts?.queue ? texts.queue.replace('{0}', String(turn.place)) : w[2];
      default:
        return w[Math.floor((Date.now() - turn.since) / 2500) % 4];
    }
  };

  const waitView = (turn: Turn): VNode =>
    turn.fails >= 2
      ? h('div.cm-gai__a.cm-gai__a--wait.cm-gai__think', [texts?.lost || '…', h('span.cm-gai__dots')])
      : h('div.cm-gai__a.cm-gai__a--wait.cm-gai__think', { attrs: { 'aria-live': 'polite' } }, [
          thinkingLine(turn),
          h('span.cm-gai__dots'),
        ]);

  const renderPart = (p: Part): VNode | string => {
    if (p.t === 'text') return p.v;
    if (p.t === 'ply')
      return h(
        'a.cm-gai__move',
        { attrs: { title: texts?.played || '' }, on: { click: () => host.jump(p.ply) } },
        p.v,
      );
    // chessmen M-328: the engine number (player's side) and how hard the move is to see, small beside the idea
    const badge = [p.eval, p.see && texts?.see?.[p.see]].filter(Boolean).join(' · ');
    const move = h(
      'a.cm-gai__move.cm-gai__move--line',
      {
        attrs: { title: texts?.idea || '' },
        on: {
          click: () =>
            host.idea({
              from: p.from,
              ucis: p.ucis,
              label: (texts?.ideaLabel || '{0}').replace('{0}', p.idea),
              back: texts?.back || '',
            }),
        },
      },
      p.v,
    );
    return badge ? h('span.cm-gai__idea', [move, h('span.cm-gai__eval', badge)]) : move;
  };

  // chessmen M-344: the answer goes to the site (our code saves it); "Skip" too, so it is never asked again
  const answerAsk = (a: Asked, v: string) => {
    if (a.done !== undefined) return;
    a.done = '';
    redraw();
    const body = new URLSearchParams({ game: gameId, n: number, lang, ask: a.k, a: v });
    fetch(url, { method: 'POST', credentials: 'include', body })
      .then(r => (r.ok ? r.json() : Promise.reject()))
      .then(d => (a.done = v === 'skip' ? '' : d?.message || ''))
      .catch(() => (a.done = ''))
      .finally(redraw);
  };

  const askView = (a?: Asked) =>
    a
      ? h('div.cm-gai__ask', [
          h('p.cm-gai__ask-q', a.q),
          a.done === undefined
            ? h(
                'div.cm-gai__ask-opts',
                a.opts.map(o =>
                  h(
                    'button.button.button-thin' + (o.v === 'skip' ? '.button-empty' : ''),
                    { attrs: { type: 'button' }, on: { click: () => answerAsk(a, o.v) } },
                    o.l,
                  ),
                ),
              )
            : a.done
              ? h('p.cm-gai__ask-done', a.done)
              : null,
        ])
      : null;

  // chessmen M-349: delete the saved chat of this game (after a confirm)
  const deleteChat = () => {
    if (busy || !window.confirm(texts?.deleteConfirm || '?')) return;
    const body = new URLSearchParams({ game: gameId, n: number, lang, del: '1' });
    fetch(url, { method: 'POST', credentials: 'include', body })
      .then(r => (r.ok ? r.json() : Promise.reject()))
      .then(d => {
        if (d?.state === 'ok') turns.length = 0;
      })
      .catch(() => {})
      .finally(redraw);
  };

  // chessmen M-377: "Ask {0} or {1}": each name a quiet link (the same question again with that model), or the whole
  // line one link to My AI when the member has no key yet
  const compareView = (turn: Turn) => {
    const c = turn.compare;
    if (!c || busy) return null;
    if (c.url && /^https?:\/\//.test(c.url))
      return h('div.cm-gai__compare', [
        h('a', { attrs: { href: c.url } }, fill(c.text, c.names.map(n => n))),
      ]);
    if (!c.models?.length) return null;
    const links = c.models.map(m =>
      h('a', { attrs: { href: '#', role: 'button' }, on: { click: (e: Event) => { e.preventDefault(); ask(turn.q, m.id); } } }, m.label),
    );
    return h('div.cm-gai__compare', fill(c.text, links));
  };

  const fill = <T,>(text: string, items: T[]): (string | T)[] =>
    text.split(/(\{\d\})/).map(part => {
      const m = /^\{(\d)\}$/.exec(part);
      return m && items[+m[1]] !== undefined ? items[+m[1]] : part;
    });

  const linkView = (l?: Link) =>
    l && /^https?:\/\//.test(l.url) ? h('a.cm-gai__link', { attrs: { href: l.url } }, l.label) : null;

  function view(): VNode {
    if (!texts) return h('div.cm-gai');
    const t = texts;
    if (!hasKey && turns.length === 0)
      return h('div.cm-gai', [
        h('p.cm-gai__intro', t.intro),
        h('p.cm-gai__a--note', keyNote),
        linkView(settings),
      ]);
    return h('div.cm-gai', [
      h('p.cm-gai__intro', t.intro),
      h(
        'div.cm-gai__turns',
        turns.map(turn =>
          h('div.cm-gai__turn', [
            h('div.cm-gai__q', turn.q),
            turn.parts
              ? h('div.cm-gai__a', turn.parts.map(renderPart))
              : turn.message
                ? h('div.cm-gai__a.cm-gai__a--note', [
                    turn.message,
                    ' ',
                    linkView(turn.link),
                    turn.retry && hasKey && !busy
                      ? h(
                          'button.button.button-thin.cm-gai__retry',
                          { attrs: { type: 'button' }, on: { click: () => send(turn) } },
                          t.retry || '↻',
                        )
                      : null,
                  ])
                : waitView(turn),
            turn.parts ? askView(turn.asked) : null,
            turn.parts && turn === turns[turns.length - 1] ? compareView(turn) : null,
            turn.meta ? h('div.cm-gai__meta', { attrs: { title: t.metaTitle || '' } }, turn.meta) : null,
          ]),
        ),
      ),
      !hasKey
        ? null
        : turns.length === 0
          ? h(
              'div.cm-gai__quick',
              t.quick.map(q => h('button.button.button-empty', { on: { click: () => ask(q) } }, q)),
            )
          : null,
      !hasKey
        ? null
        : h(
            'form.cm-gai__form',
            {
              on: {
                submit: (e: Event) => {
                  e.preventDefault();
                  const input = (e.target as HTMLFormElement).querySelector('textarea')!;
                  ask(input.value);
                  input.value = '';
                },
              },
            },
            [
              h('textarea.cm-gai__input', {
                attrs: {
                  placeholder: t.placeholder,
                  maxlength: 400,
                  rows: 2,
                  disabled: busy,
                },
                on: {
                  keydown: (e: KeyboardEvent) => {
                    if (e.key === 'Enter' && !e.shiftKey) {
                      e.preventDefault();
                      (e.target as HTMLTextAreaElement).form?.requestSubmit();
                    }
                  },
                },
              }),
              h('button.button.cm-gai__ask', { attrs: { type: 'submit', disabled: busy } }, t.ask),
            ],
          ),
      turns.length && !busy && t.deleteChat
        ? h(
            'button.button.button-empty.button-thin.cm-gai__delete',
            { attrs: { type: 'button' }, on: { click: deleteChat } },
            t.deleteChat,
          )
        : null,
    ]);
  }

  return plugin;
};
