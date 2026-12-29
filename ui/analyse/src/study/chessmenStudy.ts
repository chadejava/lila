// chessmen M-294: our lesson commands in Study on Play (same tags as the chess.men Coach Studio, lib/chessmenTags):
// - the chapter's video ([%cm_video] in the first comment), never autoplayed;
// - "Play it out" ([%cm_play] in the first comment): a link to the chess.men site, which reads the chapter from the
//   playground itself and starts a real game from its first position at full strength;
// - lesson tools for whoever may write in the study: set the three without typing tags. They are saved as normal
//   comments, so exporting and importing a study keeps them, and a chapter without them works exactly as before.
import { cmTag, cmTagSet, type CmAttrs } from 'lib/chessmenTags';
import { cmText } from 'lib/chessmenText';
import { json as xhrJson, form as xhrForm } from 'lib/xhr';
import type { TreeNode, TreePath } from 'lib/tree/types';
import { type VNode, bind, hl } from 'lib/view';

import type AnalyseCtrl from '../ctrl';

const allText = (node: TreeNode | undefined): string => (node?.comments || []).map(c => c.text).join(' ');

/** A command in the chapter's first comment (the root node). */
export const chapterTag = (ctrl: AnalyseCtrl, name: string): CmAttrs | undefined =>
  cmTag(allText(ctrl.tree.root), name);

/** The exercise on a node ([%cm_exercise] in its comment), with "acc" as a list of moves. */
export function exerciseOf(node: TreeNode | undefined) {
  const ex = cmTag(allText(node), 'exercise');
  return (
    ex && {
      q: ex.q,
      h: ex.h,
      x: ex.x,
      acc: (ex.acc || '').split(/\s+/).filter(Boolean),
    }
  );
}

const youtubeId = (link: string): string | undefined => {
  const s = link.trim();
  if (/^[\w-]{11}$/.test(s)) return s;
  const m =
    /(?:youtu\.be\/|youtube(?:-nocookie)?\.com\/(?:watch\?(?:.*&)?v=|embed\/|shorts\/|live\/))([\w-]{11})/.exec(
      s,
    );
  return m?.[1];
};

const linkTime = (link: string): number => {
  const m = /[?&#]t=(?:(\d+)h)?(?:(\d+)m)?(\d+)s?/.exec(link);
  return m ? parseInt(m[1] || '0') * 3600 + parseInt(m[2] || '0') * 60 + parseInt(m[3] || '0') : 0;
};

const seconds = (s: string): number => {
  const p = s
    .trim()
    .split(':')
    .map(x => parseInt(x));
  if (!s.trim() || p.some(isNaN)) return 0;
  return p.reduce((a, b) => a * 60 + b, 0);
};

const clock = (n: number): string =>
  n > 0 ? `${Math.floor(n / 60)}:${String(n % 60).padStart(2, '0')}` : '';

/** The chapter's video, as in the Coach Studio: youtube-nocookie, start and end, no autoplay. */
export function videoView(ctrl: AnalyseCtrl): VNode | undefined {
  const v = chapterTag(ctrl, 'video');
  const id = v?.youtube && youtubeId(v.youtube);
  if (!id) return undefined;
  const start = parseInt(v!.start || '0') || 0,
    end = parseInt(v!.end || '0') || 0;
  const src =
    `https://www.youtube-nocookie.com/embed/${id}?rel=0&playsinline=1&enablejsapi=1` +
    (start > 0 ? `&start=${start}` : '') +
    (end > start ? `&end=${end}` : '');
  const watch = `https://www.youtube.com/watch?v=${id}` + (start > 0 ? `&t=${start}s` : '');
  // M-305: the video can be moved: on a computer drag its bar (it then floats, keeps its place and width in the
  // browser, "Put back" returns it under the board); on a phone it stays small at the top while scrolling.
  // Only CSS changes, the frame is never moved in the page, so the video keeps playing.
  return hl(
    'div.cm-study-video',
    {
      key: 'cm-video-' + src,
      hook: {
        insert: v => videoMover(v.elm as HTMLElement),
        destroy: v => (v.elm as CmMover).cmStop?.(),
      },
    },
    [
      hl('div.cm-study-video__box', [
        hl('div.cm-study-video__bar', [
          hl(
            'span.cm-study-video__grip',
            {
              attrs: {
                title: cmText('study.cm.videoDrag', 'Drag to move the video'),
              },
            },
            cmText('study.cm.video', 'Video'),
          ),
          hl(
            'button.button.button-empty.cm-study-video__back',
            { attrs: { type: 'button' } },
            cmText('study.cm.videoBack', 'Put back'),
          ),
        ]),
        hl('iframe', {
          attrs: {
            // chessmen M-297: the study page is cross-origin isolated (engine): without this the frame is blocked
            credentialless: true,
            src,
            title: cmText('study.cm.video', 'Video'),
            allow: 'encrypted-media; picture-in-picture; fullscreen',
            allowfullscreen: true,
            referrerpolicy: 'strict-origin-when-cross-origin',
            loading: 'lazy',
          },
        }),
        hl(
          'a.cm-study-video__watch',
          {
            attrs: {
              href: watch,
              target: '_blank',
              rel: 'noopener noreferrer',
            },
          },
          cmText('study.cm.videoWatch', 'Watch on YouTube'),
        ),
      ]),
    ],
  );
}

type CmMover = HTMLElement & { cmStop?: () => void };
type CmPlace = { x: number; y: number; w: number };
const videoStore = 'cm.study.video';

function videoMover(wrap: CmMover) {
  const box = wrap.querySelector<HTMLElement>('.cm-study-video__box')!,
    bar = wrap.querySelector<HTMLElement>('.cm-study-video__bar')!,
    back = wrap.querySelector<HTMLElement>('.cm-study-video__back')!,
    frame = wrap.querySelector('iframe');
  const desktop = () => matchMedia('(min-width: 980px) and (pointer: fine)').matches;
  const has = (c: string) => wrap.classList.contains('cm-study-video--' + c);
  const set = (c: string, on: boolean) => wrap.classList.toggle('cm-study-video--' + c, on);
  const load = (): CmPlace | undefined => {
    try {
      return JSON.parse(localStorage.getItem(videoStore) || 'null') || undefined;
    } catch {
      return undefined;
    }
  };
  const save = (p?: CmPlace) =>
    p ? localStorage.setItem(videoStore, JSON.stringify(p)) : localStorage.removeItem(videoStore);
  const place = (p: CmPlace) => {
    const w = Math.round(Math.min(Math.max(p.w, 260), window.innerWidth - 16));
    box.style.width = w + 'px';
    box.style.left = Math.round(Math.min(Math.max(p.x, 0), window.innerWidth - w)) + 'px';
    // below the site header
    const top = Math.max(0, document.querySelector('header#top')?.getBoundingClientRect().bottom ?? 0);
    box.style.top = Math.round(Math.min(Math.max(p.y, top), window.innerHeight - 48)) + 'px';
    set('float', true);
  };
  const here = (): CmPlace => {
    const r = box.getBoundingClientRect();
    return { x: r.left, y: r.top, w: r.width };
  };
  const putBack = () => {
    set('float', false);
    set('mini', false);
    wrap.style.height = '';
    box.style.left = box.style.top = box.style.width = '';
    save(undefined);
  };
  const saved = load();
  if (saved && desktop()) place(saved);

  let drag: { dx: number; dy: number } | undefined;
  bar.addEventListener('pointerdown', e => {
    if (!desktop() || (e.target as HTMLElement).closest('button')) return;
    const r = box.getBoundingClientRect();
    if (!has('float')) place(here());
    drag = { dx: e.clientX - r.left, dy: e.clientY - r.top };
    set('drag', true);
    bar.setPointerCapture(e.pointerId);
    e.preventDefault();
  });
  bar.addEventListener('pointermove', e => {
    if (drag)
      place({
        x: e.clientX - drag.dx,
        y: e.clientY - drag.dy,
        w: box.offsetWidth,
      });
  });
  const drop = () => {
    if (!drag) return;
    drag = undefined;
    set('drag', false);
    save(here());
  };
  bar.addEventListener('pointerup', drop);
  bar.addEventListener('pointercancel', drop);
  // the width, changed with the corner of the floating video
  const sized = new ResizeObserver(() => {
    if (has('float') && !drag) save(here());
  });
  sized.observe(box);

  // phone: small at the top while the page scrolls past the video, as long as it plays. The player tells its
  // state by message (enablejsapi): 1 = playing.
  let playing = false,
    inView = true,
    dismissed = false;
  const update = () => {
    const mini = !desktop() && playing && !inView && !dismissed;
    if (mini && !has('mini')) wrap.style.height = wrap.offsetHeight + 'px'; // keeps its place in the page
    if (!mini) wrap.style.height = '';
    if (!mini && has('mini')) box.style.top = '';
    set('mini', mini);
    miniTop();
  };
  // the small video stays below the site header
  const miniTop = () => {
    if (!has('mini')) return;
    const header = document.querySelector('header#top')?.getBoundingClientRect().bottom ?? 0;
    box.style.top = Math.round(Math.max(0, header) + 4) + 'px';
  };
  window.addEventListener('scroll', miniTop, { passive: true });
  const onMessage = (e: MessageEvent) => {
    if (e.source !== frame?.contentWindow || typeof e.data !== 'string') return;
    try {
      const state = JSON.parse(e.data)?.info?.playerState;
      if (typeof state === 'number') {
        playing = state === 1 || (playing && state === 3); // 3 = buffering
        update();
      }
    } catch {}
  };
  window.addEventListener('message', onMessage);
  frame?.addEventListener('load', () =>
    frame.contentWindow?.postMessage(JSON.stringify({ event: 'listening', id: 'cm-video' }), '*'),
  );
  const seen = new IntersectionObserver(([e]) => {
    inView = e.isIntersecting;
    if (inView) dismissed = false;
    update();
  });
  seen.observe(wrap);
  back.addEventListener('click', () => {
    if (has('mini')) {
      dismissed = true;
      set('mini', false);
      wrap.style.height = '';
      wrap.scrollIntoView({ behavior: 'smooth', block: 'center' });
    } else putBack();
  });
  const onResize = () => {
    if (!has('float')) return;
    if (desktop()) place(here());
    else putBack();
  };
  window.addEventListener('resize', onResize);
  wrap.cmStop = () => {
    sized.disconnect();
    seen.disconnect();
    window.removeEventListener('message', onMessage);
    window.removeEventListener('scroll', miniTop);
    window.removeEventListener('resize', onResize);
  };
}

/** "Play it out": a button to the chess.men site (only when the chapter has [%cm_play] and Study on Play is on). */
export function playOutView(ctrl: AnalyseCtrl): VNode | undefined {
  const study = ctrl.study;
  const p = chapterTag(ctrl, 'play');
  const site = (study?.data as { cmSite?: string } | undefined)?.cmSite;
  if (!study || !p || !site) return undefined;
  const goal = p.goal === 'draw' || p.goal === 'play' ? p.goal : 'mate';
  const line =
    goal === 'draw'
      ? cmText('study.cm.line.draw', 'Play it out: hold the draw.')
      : goal === 'play'
        ? cmText('study.cm.line.play', 'Play it out: play the position to the end.')
        : cmText('study.cm.line.mate', 'Play it out: give mate.');
  const href = `${site}/finish/study?s=${study.data.id}&c=${study.vm.chapterId}`;
  return hl('div.cm-study-playout', [
    hl('p', line),
    hl(
      'a.button.button-green',
      { attrs: { href, rel: 'noopener' } },
      cmText('study.cm.playOut', 'Play it out'),
    ),
  ]);
}

/* ---------- lesson tools (whoever may write in the study) ---------- */

/** The comment text of this browser's user on a node (the one setComment replaces). */
const myText = (ctrl: AnalyseCtrl, node: TreeNode): string =>
  (node.comments || []).find(c => typeof c.by === 'object' && c.by.id === ctrl.opts.userId)?.text || '';

function save(ctrl: AnalyseCtrl, path: TreePath, node: TreeNode, name: string, attrs: CmAttrs | undefined) {
  const study = ctrl.study!;
  study.makeChange('setComment', {
    ch: study.vm.chapterId,
    path,
    text: cmTagSet(myText(ctrl, node), name, attrs),
  });
}

const field = (id: string, label: string, value: string, attrs: Record<string, string | number> = {}) =>
  hl('label.cm-study-tools__field', [
    hl('span', label),
    hl('input.form-control', {
      attrs: { id, value, autocomplete: 'off', ...attrs },
    }),
  ]);

const valueOf = (root: Element, id: string): string =>
  (root.querySelector<HTMLInputElement | HTMLSelectElement>('#' + id)?.value || '').trim();

export function toolsView(ctrl: AnalyseCtrl): VNode | undefined {
  const study = ctrl.study;
  if (!study || !study.isWriting() || !(study.data as { cmSite?: string }).cmSite) return undefined;
  const root = ctrl.tree.root;
  const video = chapterTag(ctrl, 'video');
  const play = chapterTag(ctrl, 'play');
  const node = ctrl.node,
    path = ctrl.path;
  const ex = cmTag(allText(node), 'exercise');
  const exTitle = path
    ? cmText('study.cm.exHere', 'Exercise after {0}', node.san || '')
    : cmText('study.cm.exStart', 'Exercise from the start position');
  const button = (label: string, act: (box: Element) => void, quiet = false) =>
    hl(
      'button.button.button-thin' + (quiet ? '.button-empty' : ''),
      {
        attrs: { type: 'button' },
        hook: bind('click', (e: Event) => act((e.target as Element).closest('.cm-study-tools__box')!)),
      },
      label,
    );
  return hl('details.cm-study-tools', { key: 'cm-tools' }, [
    hl('summary', cmText('study.cm.tools', 'Lesson tools')),
    // video, in the first comment of the chapter
    hl('div.cm-study-tools__box', { key: 'cm-tools-video-' + (video?.youtube || '') }, [
      hl('strong', cmText('study.cm.video', 'Video')),
      field(
        'cm-video-link',
        cmText('study.cm.videoLink', 'YouTube link'),
        video?.youtube ? `https://youtu.be/${video.youtube}` : '',
        { placeholder: 'https://youtu.be/…', inputmode: 'url' },
      ),
      hl('div.cm-study-tools__row', [
        field(
          'cm-video-start',
          cmText('study.cm.videoStart', 'Start'),
          clock(parseInt(video?.start || '0')),
          {
            placeholder: '0:00',
          },
        ),
        field('cm-video-end', cmText('study.cm.videoEnd', 'End'), clock(parseInt(video?.end || '0')), {
          placeholder: '',
        }),
      ]),
      hl('small', cmText('study.cm.videoTimes', 'Times as minutes:seconds, for example 1:25.')),
      hl('p.cm-study-tools__error', { attrs: { 'aria-live': 'polite' } }),
      hl('div.cm-study-tools__row', [
        button(cmText('study.cm.save', 'Save'), box => {
          const link = valueOf(box, 'cm-video-link');
          const id = youtubeId(link);
          const err = box.querySelector('.cm-study-tools__error')!;
          err.textContent = id ? '' : cmText('study.cm.videoBad', 'This is not a YouTube link.');
          if (!id) return;
          const start = seconds(valueOf(box, 'cm-video-start')) || linkTime(link);
          const end = seconds(valueOf(box, 'cm-video-end'));
          save(ctrl, '', root, 'video', {
            youtube: id,
            start: start > 0 ? String(start) : '',
            end: end > start ? String(end) : '',
          });
        }),
        video &&
          button(
            cmText('study.cm.videoRemove', 'Remove video'),
            () => save(ctrl, '', root, 'video', undefined),
            true,
          ),
      ]),
    ]),
    // Play it out, in the first comment of the chapter (full strength for now: opponent=full)
    hl('div.cm-study-tools__box', { key: 'cm-tools-play-' + (play?.goal || '') }, [
      hl('strong', cmText('study.cm.playOut', 'Play it out')),
      hl(
        'small',
        cmText('study.cm.playOutHint', 'After this chapter the student plays its first position to the end.'),
      ),
      hl('label.cm-study-tools__field', [
        hl('span', cmText('study.cm.goal', 'Goal')),
        hl(
          'select#cm-play-goal.form-control',
          (
            [
              ['mate', cmText('study.cm.goalMate', 'Give mate')],
              ['draw', cmText('study.cm.goalDraw', 'Hold the draw')],
              ['play', cmText('study.cm.goalPlay', 'Play it to the end')],
            ] as const
          ).map(([v, label]) =>
            hl('option', { attrs: { value: v, selected: (play?.goal || 'mate') === v } }, label),
          ),
        ),
      ]),
      hl('div.cm-study-tools__row', [
        button(cmText('study.cm.save', 'Save'), box =>
          save(ctrl, '', root, 'play', {
            opponent: play?.opponent || 'full',
            goal: valueOf(box, 'cm-play-goal'),
          }),
        ),
        play &&
          button(
            cmText('study.cm.playOutRemove', 'Remove Play it out'),
            () => save(ctrl, '', root, 'play', undefined),
            true,
          ),
      ]),
    ]),
    // exercise at the current move
    hl('div.cm-study-tools__box', { key: 'cm-tools-ex-' + path + (ex ? '1' : '0') }, [
      hl('strong', exTitle),
      hl('small', cmText('study.cm.exSolution', 'The solution is the main line from this position.')),
      !path &&
        hl(
          'small',
          cmText(
            'study.cm.exInteractive',
            'For the students to solve it, set this chapter to Interactive lesson in its settings.',
          ),
        ),
      field('cm-ex-q', cmText('study.cm.exQuestion', 'Question for the student'), ex?.q || ''),
      field('cm-ex-h', cmText('study.cm.exHint', 'Hint (optional)'), ex?.h || ''),
      field(
        'cm-ex-x',
        cmText('study.cm.exExplanation', 'Explanation (optional, shown after solving)'),
        ex?.x || '',
      ),
      field(
        'cm-ex-acc',
        cmText('study.cm.exAccepted', 'Other first moves that also count as solved'),
        ex?.acc || '',
        {
          placeholder: 'Nf3 d4',
        },
      ),
      hl('div.cm-study-tools__row', [
        button(cmText('study.cm.save', 'Save'), box =>
          save(ctrl, path, node, 'exercise', {
            q: valueOf(box, 'cm-ex-q'),
            h: valueOf(box, 'cm-ex-h'),
            x: valueOf(box, 'cm-ex-x'),
            acc: valueOf(box, 'cm-ex-acc').replace(/[,;]+/g, ' ').replace(/\s+/g, ' '),
          }),
        ),
        ex &&
          button(
            cmText('study.cm.exRemove', 'Remove exercise'),
            () => save(ctrl, path, node, 'exercise', undefined),
            true,
          ),
      ]),
    ]),
  ]);
}

/** M-305: study settings are saved over HTTP, and the page says whether they were really saved. */
export async function saveSettings(studyId: string, d: object): Promise<void> {
  let saved = false;
  try {
    const res = await xhrJson(`/study/${studyId}/cm-edit?sri=${site.sri}`, {
      method: 'POST',
      body: xhrForm(d as Record<string, string | boolean | undefined>),
    });
    saved = !!res?.saved;
  } catch {
    saved = false;
  }
  notice(
    saved ? cmText('study.cm.saved', 'Saved.') : cmText('study.cm.notSaved', 'Not saved. Please try again.'),
    saved,
  );
}

function notice(text: string, ok: boolean) {
  document.querySelector('.cm-study-notice')?.remove();
  const el = document.createElement('div');
  el.className = 'cm-study-notice' + (ok ? '' : ' cm-study-notice--bad');
  el.setAttribute('role', 'status');
  el.textContent = text;
  document.body.appendChild(el);
  setTimeout(() => el.remove(), ok ? 2500 : 6000);
}
