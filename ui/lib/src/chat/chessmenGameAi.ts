// chessmen: M-316, the "Chessmen AI" tab beside Notes on a finished game of one's own. Play stays thin: the tab
// only asks the chess.men site (its api/play/game-ai, with the chess.men cookie). Who may ask, the facts, the words
// for the model, the call and the log all stay on the site. The tab stays hidden until the site says it is on.
// The answer comes as parts: text, a move of this game (click = show that position on the board) or a move of a
// line that was not played (click = a small board with that position).

import { h, type VNode } from 'snabbdom';

import type { ChatPlugin } from './interfaces';
import { initMiniBoardWith } from '@/view';

type Part =
  | { t: 'text'; v: string }
  | { t: 'ply'; ply: number; v: string }
  | { t: 'line'; v: string; fen: string; uci: string; from: number };

interface Texts {
  tab: string;
  intro: string;
  placeholder: string;
  ask: string;
  wait: string;
  notPlayed: string;
  back: string;
  metaTitle?: string;
  quick: string[];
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
}

export const chessmenGameAi = (
  siteMenuUrl: string,
  gameId: string,
  number: string,
  orientation: Color,
  jump: (ply: number) => void,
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
  let board: Part | undefined;
  const turns: Turn[] = [];

  const plugin: ChatPlugin = {
    key: 'chessmenAi',
    name: 'Chessmen AI',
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
        redraw();
      }
    })
    .catch(() => {}); // no site, no tab: the game page works as usual

  const ask = (q: string) => {
    q = q.trim();
    if (!q || busy || !texts) return;
    const turn: Turn = { q };
    turns.push(turn);
    busy = true;
    board = undefined;
    redraw();
    const body = new URLSearchParams({ game: gameId, n: number, q, lang });
    fetch(url, { method: 'POST', credentials: 'include', body })
      .then(r => (r.ok ? r.json() : undefined))
      .then(d => {
        turn.meta = typeof d?.meta === 'string' ? d.meta : undefined;
        if (d?.state === 'ok') turn.parts = d.parts;
        else {
          turn.message = d?.message || '…';
          turn.link = d?.link;
          if (d?.state === 'nokey' || d?.state === 'wrong' || d?.state === 'nocredit') hasKey = false;
        }
      })
      .catch(() => (turn.message = '…'))
      .finally(() => {
        busy = false;
        redraw();
      });
  };

  const renderPart = (p: Part): VNode | string => {
    if (p.t === 'text') return p.v;
    if (p.t === 'ply') return h('a.cm-gai__move', { on: { click: () => jump(p.ply) } }, p.v);
    return h(
      'a.cm-gai__move.cm-gai__move--line',
      {
        on: {
          click: () => {
            board = p;
            redraw();
          },
        },
      },
      p.v,
    );
  };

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
      board?.t === 'line'
        ? h('div.cm-gai__board', [
            h('div.cm-gai__label', t.notPlayed),
            h('div.mini-board.cg-wrap.is2d', {
              key: board.fen,
              hook: {
                insert: vn =>
                  initMiniBoardWith(vn.elm as HTMLElement, {
                    fen: (board as { fen: string }).fen,
                    orientation,
                    lastMove: [
                      (board as { uci: string }).uci.slice(0, 2),
                      (board as { uci: string }).uci.slice(2, 4),
                    ] as Key[],
                  }),
              },
            }),
            h(
              'button.button.button-empty.cm-gai__back',
              {
                on: {
                  click: () => {
                    const from = (board as { from: number }).from;
                    board = undefined;
                    jump(from - 1);
                    redraw();
                  },
                },
              },
              t.back,
            ),
          ])
        : null,
      h(
        'div.cm-gai__turns',
        turns.map(turn =>
          h('div.cm-gai__turn', [
            h('div.cm-gai__q', turn.q),
            turn.parts
              ? h('div.cm-gai__a', turn.parts.map(renderPart))
              : turn.message
                ? h('div.cm-gai__a.cm-gai__a--note', [turn.message, ' ', linkView(turn.link)])
                : h('div.cm-gai__a.cm-gai__a--wait', t.wait),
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
    ]);
  }

  return plugin;
};
