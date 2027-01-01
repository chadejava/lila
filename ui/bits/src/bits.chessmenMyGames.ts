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
