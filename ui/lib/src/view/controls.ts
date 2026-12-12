// no side effects allowed due to re-export by index.ts

import { h, type Hooks, type VNode, type Attrs, type On } from 'snabbdom';

import { isComposing } from '@/common';
import { toggle as baseToggle, type Toggle } from '@/index';
import { licon } from '@/licon';
import { onInsert } from '@/view/snabbdom';
import * as xhr from '@/xhr';

export function enter<E extends HTMLElement>(effect: (target: E) => void) {
  return (e: Event): void => {
    if (e instanceof KeyboardEvent && e.key === 'Enter' && !isComposing(e)) effect(e.target as E);
  };
}

export function toggleBoxInit(): void {
  $('.toggle-box--toggle:not(.toggle-box--ready)').each(function (this: HTMLFieldSetElement) {
    const toggle = () => this.classList.toggle('toggle-box--toggle-off');
    $(this).addClass('toggle-box--ready').children('legend').on('click', toggle).on('keydown', enter(toggle));
  });
}

export function rangeConfig(read: () => number, write: (value: number) => void): Hooks {
  return {
    ...onInsert<HTMLInputElement>(el => {
      el.value = String(read());
      el.addEventListener('input', () => write(parseInt(el.value)));
      el.addEventListener('mouseout', () => el.blur());
    }),
    update: (_, v: VNode) => {
      (v.elm as HTMLInputElement).value = `${read()}`; // force redraw on external value change
    },
  };
}

export const boolPrefXhrToggle = (prefKey: string, val: boolean, effect: () => void = site.reload): Toggle =>
  baseToggle(val, async v => {
    await xhr.text(`/pref/${prefKey}`, { method: 'post', body: xhr.form({ [prefKey]: v ? '1' : '0' }) });
    effect();
  });

export function copyMeInput(content: string, opts: { inputAttrs?: Attrs; on?: On } = {}): VNode {
  return h('div.copy-me', [
    h('input.copy-me__target', {
      attrs: { spellcheck: 'false', ...opts.inputAttrs },
      props: { value: content },
      on: opts.on,
    }),
    h('button.copy-me__button.button.button-metal', {
      attrs: { 'data-icon': licon.Clipboard, title: i18n.site.copyToClipboard },
    }),
  ]);
}

export const addPasswordVisibilityToggleListener = (): void => {
  $('.password-wrapper').each(function (this: HTMLElement) {
    const $wrapper = $(this);
    const $button = $wrapper.find('.password-reveal');
    $button.on('click', (e: PointerEvent) => {
      e.preventDefault();
      const $input = $wrapper.find('input');
      const type = $input.attr('type') === 'password' ? 'text' : 'password';
      $input.attr('type', type);
      $button.toggleClass('revealed', type === 'text');
      $button.attr('aria-pressed', String(type === 'text'));
    });
  });
};

// chessmen: plain ring (three arcs of one circle) instead of the Lichess horse-head outline
const pathAttrs = [
  {
    'stroke-width': 4,
    d: 'M25 3A22 22 0 0 1 45.339 16.614',
  },
  {
    'stroke-width': 4,
    d: 'M45.339 16.614A22 22 0 0 1 35.198 44.494',
  },
  {
    'stroke-width': 4,
    d: 'M35.198 44.494A22 22 0 1 1 25 3',
  },
];

export const spinnerHtml: string = $html`
  <div class="spinner" aria-label="loading">
    <svg viewBox="-2 -2 54 54">
      <g mask="url(#spinner-mask)" fill="none">
        ${pathAttrs.map(
          (a, i) =>
            `<path id="${String.fromCharCode(97 + i)}" stroke-width="${a['stroke-width']}" d="${a.d}"/>`,
        )}
      </g>
    </svg>
  </div>`;

export const spinnerVdom = (box = '-2 -2 54 54'): VNode =>
  h('div.spinner', { 'aria-label': 'loading' }, [
    h('svg', { attrs: { viewBox: box } }, [
      h(
        'g',
        { attrs: { mask: 'url(#spinner-mask)', fill: 'none' } },
        pathAttrs.map(attrs => h('path', { attrs })),
      ),
    ]),
  ]);
