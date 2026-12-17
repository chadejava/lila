// Board fit check (TASK #031 part A): the whole practice board must be visible without scrolling.
// Opens each page at each window size (CSS pixels; a zoom of 125% / 150% = the window divided by 1.25 / 1.5)
// and prints the board's box, the viewport height and whether the board's bottom edge is inside it.
// usage: node chessmen/tests/board_fit.mjs [baseUrl]   default https://dev.chess.men ; exit code 1 if any board is cut
import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs'; import { join } from 'node:path'; import { tmpdir } from 'node:os';
const base = process.argv[2] || 'https://dev.chess.men';
const pages = ['/position/20000890', '/position/20000996', '/position/next?goal=win', '/position/next?goal=draw', '/position/next?goal=save', '/ai'];
// [label, width, height]: the viewport (window minus browser chrome, about 130 px on desktop Chrome)
const sizes = [
  ['1280x720', 1280, 590], ['1366x768', 1366, 638], ['1440x900', 1440, 770], ['1536x864', 1536, 734],
  ['1585x958 (report)', 1585, 828], ['1920x1080', 1920, 950], ['1920x1080 @125%', 1536, 760], ['1920x1080 @150%', 1280, 633],
  ['1366x768 @125%', 1093, 510], ['tablet 768x1024', 768, 1024], ['tablet 1024x768', 1024, 768],
  ['phone 390x844', 390, 844], ['phone 360x800', 360, 800], ['phone 430x932', 430, 932]
];
const port = 9351;
const chrome = spawn(process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe', ['--headless=new', `--remote-debugging-port=${port}`, '--no-first-run', '--user-data-dir=' + mkdtempSync(join(tmpdir(), 'cdp')), 'about:blank']);
const sleep = ms => new Promise(r => setTimeout(r, ms)); await sleep(2500);
const t = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const ws = new WebSocket(t.find(x => x.type === 'page').webSocketDebuggerUrl); await new Promise(r => (ws.onopen = r));
let id = 0; const p = {}; ws.onmessage = e => { const m = JSON.parse(e.data); if (m.id && p[m.id]) { p[m.id](m.result); delete p[m.id]; } };
const send = (method, params = {}) => new Promise(r => { p[++id] = r; ws.send(JSON.stringify({ id, method, params })); });
const ev = async x => (await send('Runtime.evaluate', { expression: x, returnByValue: true })).result?.value;
let bad = 0;
for (const path of pages) {
  console.log(`\n${base}${path}`);
  for (const [label, w, h] of sizes) {
    const mobile = w < 800 && h > w;
    await send('Emulation.setDeviceMetricsOverride', { width: w, height: h, deviceScaleFactor: 1, mobile });
    await send('Page.navigate', { url: base + path }); await sleep(2200);
    const r = await ev(`(() => { const b = document.querySelector('.cm-practice-board'); if (!b) return null;
      const x = b.getBoundingClientRect(); const s = document.querySelector('.cm-practice-page__side').getBoundingClientRect();
      return { top: Math.round(x.top), size: Math.round(x.width), h: Math.round(x.height), vh: innerHeight, side: Math.round(s.top), url: location.pathname }; })()`);
    if (!r) { console.log(`  ${label.padEnd(20)} no board`); continue; }
    const fits = r.top + r.h <= r.vh + 1;
    if (!fits) bad++;
    console.log(`  ${label.padEnd(20)} board ${r.size}x${r.h} at y=${r.top}, bottom ${r.top + r.h} / viewport ${r.vh} ${fits ? 'OK' : 'CUT by ' + (r.top + r.h - r.vh)}  ${r.url}`);
  }
}
ws.close(); chrome.kill();
process.exit(bad ? 1 : 0);
