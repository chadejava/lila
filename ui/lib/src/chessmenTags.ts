// chessmen M-294: our own lesson commands in PGN comments, the same format as the chess.men Coach Studio (M-281):
//   [%cm_video youtube=ID start=85 end=130]
//   [%cm_play opponent=level goal=mate]
//   [%cm_exercise q="question" h="hint" x="explanation" acc="Nf3 d4"]
// A value is a bare word or text in double quotes, where \" = a quote, \\ = a backslash, \n = a new line and
// \x5d \x7b \x7d = ] { }. A line that a PGN tool broke at a space is joined again. On screen these commands are
// never shown as text (lib/richText enrichText removes them); an unknown or broken command is ignored.

export type CmAttrs = Record<string, string>;

const tagRx = /\[%cm_([a-z]+)((?:\s+[a-z]+=(?:"(?:[^"\\]|\\.)*"|[^\s\]"]+))*)\s*\]/g;
const attrRx = /([a-z]+)=(?:"((?:[^"\\]|\\.)*)"|([^\s\]"]+))/g;

const unescape = (s: string): string =>
  s
    .replace(/\s*\r?\n\s*/g, ' ')
    .replace(/\\(x5d|x7b|x7d|n|"|\\)/g, (_, c: string) =>
      c === 'x5d' ? ']' : c === 'x7b' ? '{' : c === 'x7d' ? '}' : c === 'n' ? '\n' : c,
    );

const escape = (s: string): string =>
  s
    .replace(/\\/g, '\\\\')
    .replace(/"/g, '\\"')
    .replace(/\r?\n/g, '\\n')
    .replace(/\]/g, '\\x5d')
    .replace(/\{/g, '\\x7b')
    .replace(/\}/g, '\\x7d');

/** The first [%cm_<name> ...] in a comment text, or undefined. */
export function cmTag(text: string | undefined, name: string): CmAttrs | undefined {
  if (!text || !text.includes('[%cm_')) return undefined;
  for (const m of text.matchAll(tagRx)) {
    if (m[1] !== name) continue;
    const attrs: CmAttrs = {};
    for (const a of (m[2] || '').matchAll(attrRx)) attrs[a[1]] = a[2] !== undefined ? unescape(a[2]) : a[3];
    return attrs;
  }
  return undefined;
}

/** A comment text with every [%cm_<name> ...] removed (other text and commands stay). */
export const cmTagRemove = (text: string, name: string): string =>
  text.replace(tagRx, (all, n: string) => (n === name ? '' : all)).replace(/[ \t]{2,}/g, ' ').trim();

/** The command for a comment: [%cm_<name> k=v k="text"]; empty values are left out. */
export function cmTagMake(name: string, attrs: CmAttrs): string {
  const parts = Object.entries(attrs)
    .filter(([, v]) => v !== undefined && v !== '')
    .map(([k, v]) => (/^[A-Za-z0-9_+#=-]+$/.test(v) && k !== 'q' && k !== 'h' && k !== 'x' ? `${k}=${v}` : `${k}="${escape(v)}"`));
  return `[%cm_${name}${parts.length ? ' ' + parts.join(' ') : ''}]`;
}

/** A comment text with its [%cm_<name>] replaced by this one (or added at the end); attrs undefined = removed. */
export function cmTagSet(text: string, name: string, attrs: CmAttrs | undefined): string {
  const rest = cmTagRemove(text || '', name);
  return attrs ? (rest ? rest + ' ' : '') + cmTagMake(name, attrs) : rest;
}
