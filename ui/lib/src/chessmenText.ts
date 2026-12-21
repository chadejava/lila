// chessmen: CM-P050, chess.men texts in the visitor's language for browser code outside our own pages.
// The page sends them in <script id="cm-text" type="application/json"> (app/views/base/page.scala,
// ChessmenText.forPage); a key that is not there falls back to the English given here. {0}, {1}... are filled in.

let texts: Record<string, string> | undefined;

function load(): Record<string, string> {
  if (!texts) {
    try {
      texts = JSON.parse(document.getElementById('cm-text')?.textContent || '{}');
    } catch {
      texts = {};
    }
  }
  return texts!;
}

export const cmText = (key: string, fallback: string, ...args: (string | number)[]): string =>
  args.reduce<string>((text, arg, i) => text.replace(`{${i}}`, String(arg)), load()[key] ?? fallback);
