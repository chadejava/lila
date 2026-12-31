// chessmen: the player's own games page /my-games (TASK #017, lila.web.ui.ChessmenUi.myGames).
// Dates in the visitor's own time zone and language ("Today, 3:05 PM", "Yesterday, ...", then the date),
// and the filters apply as soon as one changes (the Apply button stays for browsers without scripts).
// M-351: the pencil under a row renames the game (the own title is saved in the chess.men site).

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
    document.querySelectorAll<HTMLButtonElement>('.cm-mg__rename[data-game]').forEach(pencil =>
      pencil.addEventListener('click', () => {
        const game = pencil.dataset.game!;
        const shown = document.querySelector<HTMLElement>(`.cm-mg__gametitle[data-game="${game}"]`);
        const under = pencil.closest<HTMLElement>('.cm-mg__under');
        if (!under) return;
        pencil.disabled = true;
        renameBox({
          site,
          me,
          game,
          current: pencil.dataset.title ?? '',
          fallback: pencil.dataset.default ?? '',
          texts: rename,
          after: under.lastElementChild as HTMLElement,
          onDone: own => {
            pencil.dataset.title = own;
            if (shown) shown.textContent = own || pencil.dataset.default || '';
          },
          onClose: () => {
            pencil.disabled = false;
            pencil.focus();
          },
        });
      }),
    );
}
