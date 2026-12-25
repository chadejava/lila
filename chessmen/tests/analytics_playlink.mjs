// M-201: analytics steps of a play link, in debug mode (nothing is sent to Google; events stay in the browser).
// Opens a play link on the chess.men dev site, starts the game, then a second one, and prints the events:
// play_link_opened (named/open), game_started with entry_point play_link and game_in_visit 1, then 2.
// Both games are aborted at once (no move), so they count nowhere.
// usage: node chessmen/tests/analytics_playlink.mjs [web] [link]   default https://web.chess.men test-easy
import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs'; import { join } from 'node:path'; import { tmpdir } from 'node:os';
const web = process.argv[2] || 'https://web.chess.men';
const link = process.argv[3] || 'test-easy';
const port = 9352;
const chrome = spawn(process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe', ['--headless=new', `--remote-debugging-port=${port}`, '--no-first-run', '--user-data-dir=' + mkdtempSync(join(tmpdir(), 'cdp')), 'about:blank']);
const sleep = ms => new Promise(r => setTimeout(r, ms)); await sleep(2500);
const t = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const ws = new WebSocket(t.find(x => x.type === 'page').webSocketDebuggerUrl); await new Promise(r => (ws.onopen = r));
let id = 0; const p = {}; ws.onmessage = e => { const m = JSON.parse(e.data); if (m.id && p[m.id]) { p[m.id](m.result); delete p[m.id]; } };
const send = (method, params = {}) => new Promise(r => { p[++id] = r; ws.send(JSON.stringify({ id, method, params })); });
const ev = async x => (await send('Runtime.evaluate', { expression: x, returnByValue: true, awaitPromise: true })).result?.value;
await send('Network.enable');
await send('Emulation.setDeviceMetricsOverride', { width: 390, height: 844, deviceScaleFactor: 1, mobile: true });
// the visitor said yes (dev cookie): events show as would-send
await send('Network.setCookie', { name: 'cm_consent_dev', value: 'granted', domain: '.chess.men', path: '/', secure: true });
const evs = () => ev(`JSON.stringify((window.cmAnalytics ? cmAnalytics.events() : []).map(e => [e.event, e.status, e.params]))`);
let fails = 0;
const check = (what, ok) => { console.log(`${ok ? 'OK  ' : 'FAIL'} ${what}`); if (!ok) fails++; };

async function oneGame(n) {
  await send('Page.navigate', { url: `${web}/play/${link}` }); await sleep(3000);
  const e1 = JSON.parse((await evs()) || '[]');
  const opened = e1.filter(e => e[0] === 'play_link_opened');
  console.log(`play link page events: ${JSON.stringify(e1.slice(-3))}`);
  if (n === 1) check('play_link_opened named/open', opened.some(e => e[2].link_kind === 'named' && e[2].link_state === 'open'));
  await ev(`document.querySelector('.cm-playlink__play').click()`);
  let url = '';
  const webHost = new URL(web).host;
  for (let i = 0; i < 25; i++) { await sleep(1000); url = await ev('location.href'); if (new URL(url).host !== webHost && (await ev('!!document.querySelector(".round__app, main.round")'))) break; }
  await sleep(4000);
  console.log(`game page: ${new URL(url).host}${new URL(url).pathname.slice(0, 5)}...`);
  const e2 = JSON.parse((await evs()) || '[]');
  const gs = e2.filter(e => e[0] === 'game_started').slice(-1)[0];
  console.log(`game_started: ${JSON.stringify(gs)}`);
  check(`game ${n}: game_started entry_point play_link`, gs && gs[2].entry_point === 'play_link');
  check(`game ${n}: game_in_visit ${n}`, gs && gs[2].game_in_visit === String(n));
  check(`game ${n}: marker cookie removed`, !(await ev('document.cookie')).includes('cm_a_link'));
  // abort (no move yet): the game counts nowhere
  const aborted = await ev(`(async () => { const b = [...document.querySelectorAll('button')].find(x => /abort/i.test(x.className + ' ' + (x.title || '') + ' ' + x.textContent)); if (!b) return false; b.click(); await new Promise(r => setTimeout(r, 1500)); return true; })()`);
  console.log(`aborted: ${aborted}`);
}
await oneGame(1);
await oneGame(2);
ws.close(); chrome.kill();
console.log(fails ? `${fails} check(s) failed` : 'all checks passed');
process.exit(fails ? 1 : 0);
