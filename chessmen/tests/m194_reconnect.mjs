// M-194 test C: a phone-size page waits for Quick Pairing, its connection is cut, the AI game starts meanwhile,
// the connection comes back: the game must open within 5 seconds of being back online. The game is aborted after.
// usage: node chessmen/tests/m194_reconnect.mjs [base] [offlineSeconds] [onlineFirstSeconds]   default https://dev.chess.men 20 40
import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs'; import { join } from 'node:path'; import { tmpdir } from 'node:os';
const base = process.argv[2] || 'https://dev.chess.men';
const offlineSec = Number(process.argv[3] || 20);
const onlineFirst = Number(process.argv[4] || 40); // seconds of searching before the cut: the AI game then starts while offline
const port = 9353;
const chrome = spawn(process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe', ['--headless=new', `--remote-debugging-port=${port}`, '--no-first-run', '--user-data-dir=' + mkdtempSync(join(tmpdir(), 'cdp')), 'about:blank']);
const sleep = ms => new Promise(r => setTimeout(r, ms)); await sleep(2500);
const t = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const ws = new WebSocket(t.find(x => x.type === 'page').webSocketDebuggerUrl); await new Promise(r => (ws.onopen = r));
let id = 0; const p = {}; ws.onmessage = e => { const m = JSON.parse(e.data); if (m.id && p[m.id]) { p[m.id](m.result); delete p[m.id]; } };
const send = (method, params = {}) => new Promise(r => { p[++id] = r; ws.send(JSON.stringify({ id, method, params })); });
const ev = async x => (await send('Runtime.evaluate', { expression: x, returnByValue: true, awaitPromise: true })).result?.value;
const now = () => new Date().toISOString().slice(11, 19);
await send('Network.enable');
await send('Emulation.setDeviceMetricsOverride', { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
await send('Page.navigate', { url: base + '/' }); await sleep(4000);
const tile = await ev(`(() => { const b = [...document.querySelectorAll('.cm-preset')].find(x => !x.disabled && /^\\d+\\+\\d+$/.test((x.querySelector('.cm-preset__clock') || {}).textContent || '')); if (!b) return null; b.click(); return b.querySelector('.cm-preset__clock').textContent; })()`);
console.log(`${now()} clicked tile ${tile}`);
await sleep(2000);
console.log(`${now()} searching: ${await ev(`(document.querySelector('[class*=wait]') || {}).className || 'no wait panel'`)}`);
await sleep(onlineFirst * 1000);
console.log(`${now()} still searching after ${onlineFirst} s: ${await ev(`(document.querySelector('[class*=wait]') || {}).className || 'no wait panel'`)}`);
await send('Network.emulateNetworkConditions', { offline: true, latency: 0, downloadThroughput: -1, uploadThroughput: -1 });
console.log(`${now()} OFFLINE for ${offlineSec} s`);
for (let i = 0; i < offlineSec; i += 5) { await sleep(5000); console.log(`${now()}   offline class: ${await ev(`document.body.classList.contains('offline')`)}, url ${await ev('location.pathname')}`); }
await send('Network.emulateNetworkConditions', { offline: false, latency: 0, downloadThroughput: -1, uploadThroughput: -1 });
const back = Date.now();
console.log(`${now()} ONLINE again`);
let opened = 0;
for (let i = 0; i < 30; i++) {
  await sleep(500);
  const path = await ev('location.pathname');
  if (path && path.startsWith('/game/')) { opened = (Date.now() - back) / 1000; console.log(`${now()} game opened ${opened.toFixed(1)} s after reconnect (${path.slice(0, 10)}...)`); break; }
}
if (!opened) console.log(`${now()} no game opened within 15 s; searching: ${await ev(`(document.querySelector('[class*=wait]') || {}).className || 'no wait panel'`)}`);
if (opened) {
  await sleep(2500);
  const ab = await ev(`(async () => { const b = [...document.querySelectorAll('button')].find(x => /abort/i.test(x.className + ' ' + (x.title || '') + ' ' + x.textContent)); if (!b) return false; b.click(); await new Promise(r => setTimeout(r, 1500)); return true; })()`);
  console.log(`aborted: ${ab}`);
}
ws.close(); chrome.kill();
console.log(opened && opened <= 5 ? 'PASS' : 'FAIL');
process.exit(opened && opened <= 5 ? 0 : 1);
