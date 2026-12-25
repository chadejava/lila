// Release check: a guest gets a game (Quick Pairing tile on the home page, or a play link), plays one move if it is
// White, and the AI Player's move must arrive through the live connection. Then the guest resigns (or aborts).
// usage: node chessmen/tests/release_game_check.mjs tile <playUrl>      e.g. tile https://play.chess.men
//        node chessmen/tests/release_game_check.mjs link <linkUrl>      e.g. link https://chess.men/play/<name>
import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs'; import { join } from 'node:path'; import { tmpdir } from 'node:os';
const mode = process.argv[2] || 'tile';
const start = process.argv[3] || 'https://play.chess.men';
const port = 9355;
const chrome = spawn(process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe', ['--headless=new', `--remote-debugging-port=${port}`, '--no-first-run', '--user-data-dir=' + mkdtempSync(join(tmpdir(), 'cdp')), 'about:blank']);
const sleep = ms => new Promise(r => setTimeout(r, ms)); await sleep(2500);
const t = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const ws = new WebSocket(t.find(x => x.type === 'page').webSocketDebuggerUrl); await new Promise(r => (ws.onopen = r));
let id = 0; const p = {}; ws.onmessage = e => { const m = JSON.parse(e.data); if (m.id && p[m.id]) { p[m.id](m.result); delete p[m.id]; } };
const send = (method, params = {}) => new Promise(r => { p[++id] = r; ws.send(JSON.stringify({ id, method, params })); });
const ev = async x => (await send('Runtime.evaluate', { expression: x, returnByValue: true, awaitPromise: true })).result?.value;
const now = () => new Date().toISOString().slice(11, 19);
await send('Emulation.setDeviceMetricsOverride', { width: 1280, height: 900, deviceScaleFactor: 1, mobile: false });
// a normal browser name: lila treats "HeadlessChrome" as a crawler (no live connection)
await send('Network.setUserAgentOverride', { userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 cm-release-check' });
await send('Page.navigate', { url: start }); await sleep(4000);
if (mode === 'tile') {
  const tc = await ev(`(() => { const b = [...document.querySelectorAll('.cm-preset')].find(x => !x.disabled && ((x.querySelector('.cm-preset__clock') || {}).textContent || '') === '3+2') || [...document.querySelectorAll('.cm-preset')].find(x => !x.disabled && /\\+/.test((x.querySelector('.cm-preset__clock') || {}).textContent || '')); if (!b) return null; b.click(); return b.querySelector('.cm-preset__clock').textContent; })()`);
  console.log(`${now()} tile ${tc}`);
} else {
  await ev(`document.querySelector('.cm-playlink__play') && document.querySelector('.cm-playlink__play').click()`);
  console.log(`${now()} play link: Play clicked`);
}
let path = '';
for (let i = 0; i < 120; i++) { await sleep(1000); path = await ev('location.pathname'); if (/^\/game\//.test(path || '') && (await ev(`!!document.querySelector('cg-board')`))) break; }
if (!/^\/game\//.test(path || '')) { console.log(`${now()} FAIL no game page (${path})`); chrome.kill(); process.exit(1); }
console.log(`${now()} game page ${path.slice(0, 14)}...`);
await sleep(2500);
// plies on the board: the move list, else the last-move squares (they move with every ply)
let lastSq = '';
const moves = () => ev(`(() => { const n = document.querySelectorAll('kwdb, l4x move, .moves move').length; return n; })()`);
const lastMove = () => ev(`[...document.querySelectorAll('cg-board square.last-move')].map(x => x.style.transform).join('|')`);
const color = await ev(`document.querySelector('.cg-wrap').classList.contains('orientation-black') ? 'black' : 'white'`);
console.log(`${now()} guest plays ${color}; globals: ${await ev(`Object.keys(window).filter(k => /^(site|lichess)$|socket/i.test(k)).join(',') + ' site.socket=' + !!(window.site && window.site.socket)`)}`);
// a click on a square like a player (chessground: click the piece, then the target square)
async function clickSquare(sq) {
  const r = await ev(`(() => { const b = document.querySelector('cg-board').getBoundingClientRect(); return { x: b.left, y: b.top, s: b.width / 8 }; })()`);
  const f = sq.charCodeAt(0) - 97, rank = Number(sq[1]);
  const x = r.x + (color === 'white' ? f + 0.5 : 7 - f + 0.5) * r.s, y = r.y + (color === 'white' ? 8 - rank + 0.5 : rank - 0.5) * r.s;
  for (const type of ['mouseMoved', 'mousePressed', 'mouseReleased']) await send('Input.dispatchMouseEvent', { type, x, y, button: 'left', clickCount: 1 });
  await sleep(300);
}
async function clickButton(re) {
  return ev(`(() => { const b = [...document.querySelectorAll('button, a.fbt')].find(x => ${re}.test((x.className || '') + ' ' + (x.title || '') + ' ' + (x.textContent || '')) && x.offsetParent); if (!b) return false; b.click(); return true; })()`);
}
if (color === 'white') {
  await clickSquare('e2'); await clickSquare('e4');
  await sleep(1500); console.log(`${now()} played e2-e4 by clicks`);
}
const want = color === 'white' ? 2 : 1;
let n = 0; const mine = color === 'white' ? await lastMove() : '';
let ok = false;
for (let i = 0; i < 90; i++) { await sleep(500); n = await moves(); const lm = await lastMove(); if (n >= want || (lm && lm !== mine)) { ok = true; break; } }
console.log(`${now()} moves on the board: ${n} (${ok ? "the AI Player's move arrived" : 'no AI move'})`);
// end the game: abort when still possible, else resign and confirm
let ended = await clickButton('/abort/i');
if (!ended) { ended = await clickButton('/resign/i'); await sleep(800); await clickButton('/\\byes\\b|confirm/i'); }
await sleep(2000);
console.log(`${now()} ended: ${await ev(`!!document.querySelector('.result-wrap, .status, rm6 .result, l4x .result')`)}`);
ws.close(); chrome.kill();
console.log(ok ? 'PASS' : 'FAIL');
process.exit(ok ? 0 : 1);
