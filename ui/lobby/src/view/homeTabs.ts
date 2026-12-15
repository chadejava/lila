// chessmen: the Practice / Play tabs of the home page on narrow screens (TASK #005 phase 2b.1).
// The first choice is made before the page is drawn, by the inline script in ChessmenUi.homeTabsScript
// (hash first, then the last tab the visitor chose, else Practice). This adds clicks and arrow keys,
// and remembers a deliberate choice. On wide screens both panels show side by side and the tabs are hidden.

const storeKey = 'cm-home-tab';

export function startHomeTabs(): void {
  const home = document.querySelector<HTMLElement>('main.cm-home');
  const tabs = Array.from(document.querySelectorAll<HTMLButtonElement>('.cm-tabs [role="tab"]'));
  if (!home || !tabs.length) return;

  const select = (tab: HTMLButtonElement, remember: boolean, focus = false) => {
    const name = tab.dataset.tab === 'play' ? 'play' : 'practice';
    home.dataset.tab = name;
    tabs.forEach(t => {
      const on = t === tab;
      t.setAttribute('aria-selected', on ? 'true' : 'false');
      t.tabIndex = on ? 0 : -1;
    });
    if (focus) tab.focus();
    if (remember)
      try {
        localStorage.setItem(storeKey, name);
      } catch {
        // private mode: the choice is simply not remembered
      }
  };

  tabs.forEach((tab, i) => {
    tab.addEventListener('click', () => select(tab, true));
    tab.addEventListener('keydown', e => {
      const next =
        e.key === 'ArrowRight'
          ? tabs[(i + 1) % tabs.length]
          : e.key === 'ArrowLeft'
            ? tabs[(i - 1 + tabs.length) % tabs.length]
            : e.key === 'Home'
              ? tabs[0]
              : e.key === 'End'
                ? tabs[tabs.length - 1]
                : undefined;
      if (next) {
        e.preventDefault();
        select(next, true, true);
      }
    });
  });
}
