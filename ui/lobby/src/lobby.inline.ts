// these statements are wrapped in an iife to prevent scope pollution and injected into the html body
// after the DOM as an inline <script>. no imports or site globals are available here.

let cols = 0;

/* Move the timeline to/from the bottom depending on screen width. */

function layout() {
  const lobby = document.querySelector<HTMLElement>('main.lobby');
  if (!lobby) return;

  const newCols = Number(window.getComputedStyle(lobby).getPropertyValue('---cols'));
  if (newCols === cols) return;

  cols = newCols;

  const timeline = lobby.querySelector('.lobby__timeline');
  const newParent = cols > 2 ? lobby.querySelector<HTMLElement>('.lobby__side') : lobby;
  if (timeline && newParent) newParent.append(timeline);
}

layout();
window.addEventListener('resize', layout);

/* chessmen: the first Practice / Play tab of the home page on narrow screens (TASK #005 phase 2b.1),
   chosen here, inline, so the page does not jump: a link to play (#pool/…, #play, #more, #friend, #hook,
   #ai) or #practice wins, else the tab the visitor last chose, else Practice. Clicks: view/homeTabs.ts. */

(function chessmenHomeTab() {
  const home = document.querySelector<HTMLElement>('main.cm-home');
  if (!home) return;
  const hash = location.hash;
  let tab: string | null = null;
  if (/^#(pool\/|play|more|friend|hook|ai)/.test(hash)) tab = 'play';
  else if (hash === '#practice') tab = 'practice';
  else
    try {
      tab = localStorage.getItem('cm-home-tab');
    } catch {
      tab = null;
    }
  tab = tab === 'play' ? 'play' : 'practice';
  home.dataset.tab = tab;
  home.querySelectorAll<HTMLButtonElement>('.cm-tabs [role="tab"]').forEach(b => {
    const on = b.dataset.tab === tab;
    b.setAttribute('aria-selected', on ? 'true' : 'false');
    b.tabIndex = on ? 0 : -1;
  });
})();
