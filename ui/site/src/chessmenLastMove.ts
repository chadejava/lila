// chessmen: Soft Gold last-move highlight on the chess.men board (TASK #021).
//
// The two golds are exact final colours (light squares #f6e58d, dark squares #d4b94e). One translucent layer
// over the board cannot give both (the light/dark difference would have to shrink by a different factor in
// each colour channel), so each last-move square is marked light or dark here and the CSS
// (lib/css/theme/board/_chessground.scss) paints the exact gold. Chessground keeps the square's key on the
// element (cgKey) and never touches data attributes. One observer for the whole page covers every board:
// games, AI games, practice, replay and analysis, puzzles, mini boards. Squares not marked yet (or on boards
// drawn before this runs) get a close translucent gold from the CSS.
type CgSquare = HTMLElement & { cgKey?: string };

const mark = (el: CgSquare): void => {
  if (!el.classList.contains('last-move') || !el.cgKey) {
    if (el.dataset.cmSq) delete el.dataset.cmSq;
    return;
  }
  // a1 is dark: file index + rank index even
  const dark = (el.cgKey.charCodeAt(0) - 97 + el.cgKey.charCodeAt(1) - 49) % 2 === 0;
  const tone = dark ? 'dark' : 'light';
  if (el.dataset.cmSq !== tone) el.dataset.cmSq = tone;
};

export function chessmenLastMove(): void {
  const isSquare = (n: Node): n is CgSquare => n.nodeName === 'SQUARE';
  new MutationObserver(records => {
    for (const r of records) {
      if (r.type === 'attributes') {
        if (isSquare(r.target)) mark(r.target);
      } else
        r.addedNodes.forEach(n => {
          if (isSquare(n)) mark(n);
          else if (n instanceof Element) n.querySelectorAll<CgSquare>('square.last-move').forEach(mark);
        });
    }
  }).observe(document.body, { subtree: true, childList: true, attributes: true, attributeFilter: ['class', 'style'] });
  document.querySelectorAll<CgSquare>('square.last-move').forEach(mark);
}
