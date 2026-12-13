// Header check: the playground (lila) and the chess.men C# site must show the same header
// (docs/NAVIGATION.md in the lila-fork notes). Measures logo, badge, menu titles, dropdowns, buttons
// and the page width at several window widths and prints the differences ("≠"). Exit code 1 if any.
// usage: node chessmen/tests/header_compare.mjs [playgroundUrl siteUrl]
//        default: https://dev.chess.men/ https://web.chess.men/ ; CHROME=<path> to use another Chrome

import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs'; import { join } from 'node:path'; import { tmpdir } from 'node:os';
const port = 9350;
const urlsArg = process.argv.slice(2);
const urls = urlsArg.length ? urlsArg : ['https://dev.chess.men/', 'https://web.chess.men/'];
const widths = [1920, 1440, 1280, 1024, 800, 721, 719, 390];
const chrome = spawn(process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe', ['--headless=new', `--remote-debugging-port=${port}`, '--no-first-run', '--user-data-dir=' + mkdtempSync(join(tmpdir(), 'cdp')), 'about:blank']);
const sleep = ms => new Promise(r => setTimeout(r, ms)); await sleep(2500);
const t = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const ws = new WebSocket(t.find(x => x.type === 'page').webSocketDebuggerUrl); await new Promise(r => (ws.onopen = r));
let id = 0; const p = {}; ws.onmessage = e => { const m = JSON.parse(e.data); if (m.id && p[m.id]) { p[m.id](m.result); delete p[m.id]; } };
const send = (method, params = {}) => new Promise(r => { p[++id] = r; ws.send(JSON.stringify({ id, method, params })); });
const ev = async x => (await send('Runtime.evaluate', { expression: x, returnByValue: true })).result?.value;
const probe = `(() => {
  const q = s => document.querySelector(s); const f = n => Math.round(n * 10) / 10;
  const box = el => el ? f(el.getBoundingClientRect().x) + '/' + f(el.getBoundingClientRect().width) + 'x' + f(el.getBoundingClientRect().height) : '-';
  const vis = el => el && getComputedStyle(el).display !== 'none' && el.getBoundingClientRect().width > 0;
  const nav = q('#topnav, .cm-nav'); const res = {};
  res.vw = document.documentElement.clientWidth;
  res.header = f(q('header').getBoundingClientRect().height);
  res.logo = box(q('header .cm-logo')); res.name = box(q('.site-name, .cm-brand__name'));
  res.badge = vis(q('.cm-env-badge')) ? box(q('.cm-env-badge')) : 'hidden';
  res.burger = vis(q('.topnav-toggle .hbg, label.hbg, .cm-hamburger')) ? box(q('.topnav-toggle .hbg, label.hbg, .cm-hamburger')) : 'hidden';
  const titles = [...nav.querySelectorAll(':scope > section > a, :scope > section > span')].filter(vis);
  res.titles = titles.map(box).join(' ');
  const menus = [...nav.querySelectorAll(':scope > section > div')];
  res.menus = menus.map(g => { const o = [g.style.display, g.style.visibility]; g.style.display = 'block'; g.style.visibility = 'visible';
    const w = f(g.getBoundingClientRect().width), it = g.querySelector('a'); const h = it ? f(it.getBoundingClientRect().height) : 0;
    g.style.display = o[0]; g.style.visibility = o[1]; return w + 'w/' + h + 'h'; }).join(' ');
  res.signin = box(q('.signin, a.cm-button'));
  res.gear = box(q('#top .dasher .toggle, .cm-icon-button'));
  return res; })()`;
const results = {};
for (const url of urls) for (const w of widths) {
  await send('Emulation.setDeviceMetricsOverride', { width: w, height: 900, deviceScaleFactor: 1, mobile: w < 500 });
  await send('Page.enable'); await send('Page.navigate', { url }); await sleep(3000);
  (results[w] ||= {})[url] = await ev(probe);
}
let diffs = 0;
for (const w of widths) {
  const [a, b] = urls.map(u => results[w][u]);
  console.log(`== ${w}px`);
  for (const k of Object.keys(a)) { const same = JSON.stringify(a[k]) === JSON.stringify(b[k]); if (!same && !/^-/.test(String(a[k]).split(' ')[0])) diffs++; console.log(`${same ? '  ' : '≠ '}${k.padEnd(7)} ${a[k]}${same ? '' : '   |   ' + b[k]}`); }
}
ws.close(); chrome.kill();
console.log(diffs ? `${diffs} difference(s)` : 'Headers identical');
process.exit(diffs ? 1 : 0);
