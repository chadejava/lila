// M-210: analytics in production. Counts requests to Google before and after "Allow", and checks that the consent
// banner is never shown on a game page. usage: node chessmen/tests/analytics_prod_check.mjs <url> [gameUrl]
import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs'; import { join } from 'node:path'; import { tmpdir } from 'node:os';
const url = process.argv[2] || 'https://chess.men/';
const gameUrl = process.argv[3] || '';
const port = 9354;
const chrome = spawn(process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe', ['--headless=new', `--remote-debugging-port=${port}`, '--no-first-run', '--user-data-dir=' + mkdtempSync(join(tmpdir(), 'cdp')), 'about:blank']);
const sleep = ms => new Promise(r => setTimeout(r, ms)); await sleep(2500);
const t = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const ws = new WebSocket(t.find(x => x.type === 'page').webSocketDebuggerUrl); await new Promise(r => (ws.onopen = r));
let id = 0; const p = {}; const google = [];
ws.onmessage = e => {
  const m = JSON.parse(e.data);
  if (m.method === 'Network.requestWillBeSent' && /googletagmanager\.com|google-analytics\.com|analytics\.google\.com/.test(m.params.request.url)) {
    const u = new URL(m.params.request.url);
    google.push(`${u.host}${u.pathname}${u.searchParams.get('en') ? ' en=' + u.searchParams.get('en') : ''}${u.searchParams.get('dl') ? ' dl=' + u.searchParams.get('dl') : ''}`);
  }
  if (m.id && p[m.id]) { p[m.id](m.result); delete p[m.id]; }
};
const send = (method, params = {}) => new Promise(r => { p[++id] = r; ws.send(JSON.stringify({ id, method, params })); });
const ev = async x => (await send('Runtime.evaluate', { expression: x, returnByValue: true, awaitPromise: true })).result?.value;
await send('Network.enable');
await send('Network.setUserAgentOverride', { userAgent: 'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 cm-release-check' });
await send('Emulation.setDeviceMetricsOverride', { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
await send('Page.navigate', { url }); await sleep(5000);
console.log(`before yes: banner shown ${await ev(`!!document.querySelector('.cm-consent')`)}, Google requests ${google.length}`);
const before = google.length;
await ev(`document.querySelector('.cm-consent__allow') && document.querySelector('.cm-consent__allow').click()`);
await sleep(5000);
console.log(`after yes: Google requests ${google.length - before}`);
google.slice(before).forEach(g => console.log('   ' + g));
let fails = before > 0 ? 1 : 0;
if (google.length - before === 0) fails++;
if (gameUrl) {
  // a new browser state for the game page: no answer yet, so the banner would show anywhere else
  await send('Network.clearBrowserCookies');
  await send('Page.navigate', { url: gameUrl }); await sleep(5000);
  const onBoard = await ev(`!!document.querySelector('.cm-consent')`);
  console.log(`game page without an answer: banner shown ${onBoard}`);
  if (onBoard) fails++;
}
ws.close(); chrome.kill();
console.log(fails ? `${fails} check(s) failed` : 'all checks passed');
process.exit(fails ? 1 : 0);
