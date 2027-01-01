// chessmen: M-351, the player's own title for one of their games (max 60 characters, plain text), saved in the
// chess.men site (/api/play/game-title, with the chess.men cookie). Empty = back to the opening name or the finish
// title. Used by My games (ui/bits/src/bits.chessmenMyGames.ts) and the game page (chessmenGameTitle below).

export interface RenameTexts {
  save: string;
  cancel: string;
  hint: string;
  failed: string;
  label: string;
  add?: string; // M-368: "Add a title", beside the pencil when a game has no title and no opening name
  student?: string; // M-386: "⚠️ This is {0}'s game. {0} will see this title too."
}

export interface RenameOpts {
  site: string; // the chess.men site origin
  me: string; // the signed-in player's number (the site checks it is the signed-in one and a player of the game)
  game: string;
  current: string; // the own title now ("" = none)
  fallback: string; // what shows without an own title
  plain?: string[]; // M-376: names that are not an own title when saved (the opening, the finish title)
  texts: RenameTexts;
  after: HTMLElement; // the box goes right after this element
  onDone: (own: string) => void; // saved: the new own title ("" = none)
  onClose?: () => void;
  student?: { number: string; name: string }; // M-386: a coach titles a student's game (the student's one title)
}

const lang = (): string => (document.documentElement.lang?.startsWith('id') ? 'id' : 'en');

export function saveTitle(site: string, me: string, game: string, title: string, student?: string): Promise<string> {
  const body = new URLSearchParams({ game, n: me, title, lang: lang() });
  if (student) body.set('student', student); // M-386: chess.men checks again that this student is visible
  return fetch(`${site}/api/play/game-title`, { method: 'POST', credentials: 'include', body })
    .then(r => (r.ok ? r.json() : Promise.reject(r.status)))
    .then(d => (d?.ok ? String(d.title ?? '') : Promise.reject('not saved')));
}

const maxTitle = 60;

/** An input with Save and Cancel right after `opts.after`; Enter saves, Escape cancels.
 * M-376: the field opens with the shown name as real text, all selected (like renaming a file): typing replaces
 * it, a click or an arrow key keeps it. Saved unchanged, empty or as the opening or finish name = no own title. */
export function renameBox(opts: RenameOpts): HTMLElement {
  const box = document.createElement('form');
  box.className = 'cm-mg__renamebox cm-title-box';
  const input = document.createElement('input');
  input.type = 'text';
  input.maxLength = maxTitle;
  const cut = (s: string) => s.trim().slice(0, maxTitle).trim();
  const shown = cut(opts.current || opts.fallback);
  const plain = [opts.fallback, ...(opts.plain ?? [])].map(cut).filter(Boolean);
  input.value = shown;
  input.placeholder = opts.fallback;
  input.setAttribute('aria-label', opts.texts.label);
  input.className = 'form-control';
  const save = document.createElement('button');
  save.type = 'submit';
  save.className = 'button button-thin';
  save.textContent = opts.texts.save;
  const cancel = document.createElement('button');
  cancel.type = 'button';
  cancel.className = 'button button-empty button-thin';
  cancel.textContent = opts.texts.cancel;
  const hint = document.createElement('small');
  hint.textContent = opts.texts.hint;
  box.append(input, save, cancel, hint);
  // M-386: always visible at the field of a student's game, no extra question on save
  if (opts.student && opts.texts.student) {
    const warn = document.createElement('p');
    warn.className = 'cm-title-box__student';
    warn.id = `cm-title-student-${opts.game}`;
    warn.textContent = opts.texts.student.replaceAll('{0}', opts.student.name);
    input.setAttribute('aria-describedby', warn.id);
    box.prepend(warn);
  }
  const close = () => {
    box.remove();
    opts.onClose?.();
  };
  cancel.addEventListener('click', close);
  input.addEventListener('keydown', e => {
    if (e.key === 'Escape') close();
  });
  box.addEventListener('submit', e => {
    e.preventDefault();
    const value = cut(input.value);
    if (opts.current && value === cut(opts.current)) return close(); // unchanged own title: nothing to save
    const title = plain.includes(value) ? '' : value; // the opening or finish name is never saved as an own title
    if (!opts.current && !title) return close(); // no own title before, none now
    save.disabled = true;
    saveTitle(opts.site, opts.me, opts.game, title, opts.student?.number)
      .then(own => {
        opts.onDone(own);
        close();
      })
      .catch(() => {
        save.disabled = false;
        hint.textContent = opts.texts.failed;
      });
  });
  opts.after.after(box);
  input.focus();
  input.select();
  return box;
}

/** The game page: the own title instead of the shown one, and a pencil, when the signed-in player played the game. */
export function chessmenGameTitle(siteMenuUrl: string, gameId: string, me: string): void {
  let site: string;
  try {
    site = new URL(siteMenuUrl).origin;
  } catch {
    return;
  }
  if (!document.querySelector('.game__meta .header')) return;
  fetch(`${site}/api/play/game-title?game=${gameId}&n=${encodeURIComponent(me)}&lang=${lang()}`, {
    credentials: 'include',
  })
    .then(r => (r.ok ? r.json() : undefined))
    .then(d => {
      if (!d?.mine || !d.texts) return;
      // M-368: looked up only now: the analysis page draws a copy of the side panel after it starts
      const holder = document.querySelector<HTMLElement>('.game__meta .header');
      if (!holder) return;
      let el = holder.querySelector<HTMLElement>('.game__meta__title');
      if (!el) {
        el = document.createElement('div');
        el.className = 'game__meta__title';
        holder.append(el);
      }
      const title = el;
      const fallback = title.dataset.default ?? title.textContent ?? '';
      // M-368: the opening name on its own line under the title (from the page; not repeated when it is the title)
      const opening = title.dataset.opening ?? '';
      let openingLine = holder.querySelector<HTMLElement>('.game__meta__opening');
      if (!openingLine) {
        openingLine = document.createElement('div');
        openingLine.className = 'game__meta__opening';
        title.after(openingLine);
      }
      const below = openingLine;
      let own = String(d.title ?? '');
      const text = document.createElement('span');
      const pencil = document.createElement('button');
      pencil.type = 'button';
      pencil.className = 'game__meta__rename';
      pencil.dataset.icon = '\ue04b';
      pencil.title = d.texts.edit;
      pencil.setAttribute('aria-label', d.texts.edit);
      const add = document.createElement('span');
      add.className = 'game__meta__add';
      add.textContent = title.dataset.add || d.texts.edit;
      pencil.append(add);
      const show = () => {
        const top = own || fallback;
        text.textContent = top;
        below.textContent = opening && opening !== top ? opening : '';
        pencil.classList.toggle('game__meta__rename--add', !top);
      };
      show();
      title.replaceChildren(text, pencil);
      pencil.addEventListener('click', () => {
        pencil.disabled = true;
        title.classList.add('game__meta__title--editing'); // M-376: the field takes the place of the title
        renameBox({
          site,
          me,
          game: gameId,
          current: own,
          fallback,
          plain: [opening],
          texts: { ...d.texts, hint: d.texts.hint, label: d.texts.edit },
          after: holder.closest<HTMLElement>('.game__meta__infos') ?? title, // M-376: the whole width of the game's box
          onDone: t => {
            own = t;
            show();
          },
          onClose: () => {
            title.classList.remove('game__meta__title--editing');
            pencil.disabled = false;
            pencil.focus();
          },
        });
      });
    })
    .catch(() => {});
}
