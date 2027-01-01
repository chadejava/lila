// chessmen: the player's own games page /my-games (TASK #017, lila.web.ui.ChessmenUi.myGames).
// Dates in the visitor's own time zone and language ("Today, 3:05 PM", "Yesterday, ...", then the date),
// and the filters apply as soon as one changes (the Apply button stays for browsers without scripts).
// M-351: the pencil renames the game (the own title is saved in the chess.men site).
// M-368: the pencil beside the title inside the box; the opening name on its own line under it.
// M-376: a small grey pencil; the field takes the place of the title, with the name already in it.

import { renameBox, type RenameTexts } from 'lib/chessmenGameTitle';

interface Opts {
  today: string;
  yesterday: string;
  site?: string;
  me?: string;
  rename?: RenameTexts;
  who?: { none: string; hint: string }; // M-386: members with students
}

export function initModule(opts: Opts): void {
  const lang = document.documentElement.lang || undefined;
  const time = new Intl.DateTimeFormat(lang, { hour: 'numeric', minute: '2-digit' });
  const date = new Intl.DateTimeFormat(lang, { day: 'numeric', month: 'short', year: 'numeric' });
  const dayStart = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const today = dayStart(new Date());
  document.querySelectorAll<HTMLTimeElement>('.cm-mg__date[datetime]').forEach(el => {
    const d = new Date(el.dateTime);
    if (isNaN(d.getTime())) return;
    const days = Math.round((today - dayStart(d)) / 86400000);
    const day = days === 0 ? opts.today : days === 1 ? opts.yesterday : date.format(d);
    el.textContent = `${day}, ${time.format(d)}`;
    el.title = d.toLocaleString(lang);
  });

  const form = document.querySelector<HTMLFormElement>('.cm-mg__filters');
  const whoSelect = form?.querySelector<HTMLSelectElement>('select.cm-mg__who');
  if (form && whoSelect && opts.who) whoCombo(form, whoSelect, opts.who);
  if (form) {
    form.classList.add('cm-mg__filters--auto');
    form.querySelectorAll('select').forEach(s =>
      s.addEventListener('change', () => {
        // empty choices stay out of the address; a new filter always starts at page 1 (no page field)
        form.querySelectorAll('select').forEach(x => (x.disabled = !x.value));
        form.submit();
      }),
    );
    // back from a game: the browser may restore this page as it was, with the empty filters still disabled
    window.addEventListener('pageshow', () => form.querySelectorAll('select').forEach(x => (x.disabled = false)));
  }

  const { site, me, rename } = opts;
  if (site && me && rename)
    document.querySelectorAll<HTMLButtonElement>('.cm-mg__rename[data-game]').forEach(pencil => {
      const game = pencil.dataset.game!;
      const row = pencil.closest<HTMLElement>('.cm-mg__row');
      const line = pencil.closest<HTMLElement>('.cm-mg__titleline');
      if (!row || !line) return;
      const shown = line.querySelector<HTMLElement>('.cm-mg__gametitle');
      const openingLine = row.querySelector<HTMLElement>('.cm-mg__opening');
      const link = row.querySelector<HTMLAnchorElement>('.cm-mg__link');
      const action = row.querySelector<HTMLElement>('.cm-mg__action')?.firstChild?.textContent ?? '';
      // M-368: the title on top, the opening under it (not twice), "Add a title" when there is neither
      const paint = () => {
        const top = pencil.dataset.title || pencil.dataset.default || '';
        const opening = pencil.dataset.opening || '';
        if (shown) shown.textContent = top;
        if (openingLine) openingLine.textContent = opening && opening !== top ? opening : '';
        pencil.classList.toggle('cm-mg__rename--add', !top);
        link?.setAttribute('aria-label', top ? `${top} · ${action}` : action);
      };
      pencil.addEventListener('click', e => {
        e.preventDefault();
        e.stopPropagation();
        pencil.disabled = true;
        row.classList.add('cm-mg__row--editing'); // M-376: the field takes the place of the title, over the box's width
        renameBox({
          site,
          me,
          game,
          current: pencil.dataset.title ?? '',
          fallback: pencil.dataset.default ?? '',
          plain: [pencil.dataset.opening ?? ''],
          texts: rename,
          student: pencil.dataset.student
            ? { number: pencil.dataset.student, name: pencil.dataset.studentName || '' }
            : undefined,
          after: row.lastElementChild as HTMLElement, // M-376: a part of the row itself, so it can use its whole width
          onDone: own => {
            pencil.dataset.title = own;
            paint();
          },
          onClose: () => {
            row.classList.remove('cm-mg__row--editing');
            pencil.disabled = false;
            pencil.focus();
          },
        });
      });
    });
}

/* M-386: "Whose games" as a combo box with typing over the plain list: type a few letters and the list gets
 * shorter (names anywhere in the word, no accents needed), arrows and Enter choose, Escape closes. The plain
 * <select> stays in the form, hidden, and carries the choice, so pages and the way back keep it. */
function whoCombo(form: HTMLFormElement, select: HTMLSelectElement, texts: { none: string; hint: string }): void {
  const fold = (s: string) =>
    s
      .normalize('NFD')
      .replace(/[\u0300-\u036f]/g, '')
      .toLowerCase();
  const options = [...select.options].map(o => ({ value: o.value, text: o.text, key: fold(o.text) }));
  const uid = 'cm-mg-who';
  const wrap = document.createElement('div');
  wrap.className = 'cm-mg__combo';
  const input = document.createElement('input');
  input.type = 'text';
  input.className = 'cm-mg__select cm-mg__combo-input';
  input.setAttribute('role', 'combobox');
  input.setAttribute('aria-autocomplete', 'list');
  input.setAttribute('aria-expanded', 'false');
  input.setAttribute('aria-controls', `${uid}-list`);
  input.setAttribute('aria-label', select.getAttribute('aria-label') || '');
  input.autocomplete = 'off';
  input.spellcheck = false;
  input.placeholder = texts.hint;
  const list = document.createElement('ul');
  list.className = 'cm-mg__combo-list';
  list.id = `${uid}-list`;
  list.setAttribute('role', 'listbox');
  list.hidden = true;
  wrap.append(input, list);
  select.hidden = true;
  select.after(wrap);
  const current = () => options.find(o => o.value === select.value) ?? options[0];
  input.value = current().text;
  let shown: typeof options = [];
  let active = -1;
  const paint = () => {
    list.replaceChildren(
      ...(shown.length
        ? shown.map((o, i) => {
            const li = document.createElement('li');
            li.id = `${uid}-${i}`;
            li.setAttribute('role', 'option');
            li.className = 'cm-mg__combo-option' + (i === active ? ' active' : '');
            li.setAttribute('aria-selected', String(o.value === select.value));
            li.textContent = o.text;
            li.addEventListener('mousedown', e => {
              e.preventDefault(); // keep the focus in the field until the choice is made
              choose(o.value);
            });
            return li;
          })
        : [Object.assign(document.createElement('li'), { className: 'cm-mg__combo-none', textContent: texts.none })]),
    );
    if (active >= 0) {
      input.setAttribute('aria-activedescendant', `${uid}-${active}`);
      list.children[active]?.scrollIntoView({ block: 'nearest' });
    } else input.removeAttribute('aria-activedescendant');
  };
  const open = (filter: string) => {
    const f = fold(filter.trim());
    // the first two entries (own games, all students) always stay; names match anywhere
    shown = f ? options.filter((o, i) => i < 2 || o.key.includes(f)) : options;
    if (f && shown.length > 2) shown = [...shown.slice(2), ...shown.slice(0, 2)]; // typed: the names first
    active = shown.findIndex(o => o.value === select.value);
    if (f) active = shown.length > 2 ? 0 : -1;
    list.hidden = false;
    input.setAttribute('aria-expanded', 'true');
    paint();
  };
  const close = () => {
    list.hidden = true;
    input.setAttribute('aria-expanded', 'false');
    input.removeAttribute('aria-activedescendant');
  };
  const choose = (value: string) => {
    close();
    input.value = options.find(o => o.value === value)?.text ?? '';
    if (value === select.value) return;
    select.value = value;
    select.dispatchEvent(new Event('change')); // the filters apply at once, from page 1
  };
  input.addEventListener('focus', () => {
    input.select();
    open('');
  });
  input.addEventListener('click', () => list.hidden && open(''));
  input.addEventListener('input', () => open(input.value));
  input.addEventListener('keydown', e => {
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      if (list.hidden) return open('');
      if (!shown.length) return;
      active = (active + (e.key === 'ArrowDown' ? 1 : -1) + shown.length) % shown.length;
      paint();
    } else if (e.key === 'Enter') {
      e.preventDefault(); // never sends the form with a half-typed name
      if (!list.hidden && active >= 0 && shown[active]) choose(shown[active].value);
    } else if (e.key === 'Escape') {
      if (!list.hidden) e.stopPropagation();
      close();
      input.value = current().text;
    } else if (e.key === 'Tab') close();
  });
  input.addEventListener('blur', () => {
    close();
    input.value = current().text;
  });
  form.addEventListener('submit', () => (input.disabled = true)); // only the hidden list goes into the address
  window.addEventListener('pageshow', () => {
    input.disabled = false;
    input.value = current().text;
  });
}
