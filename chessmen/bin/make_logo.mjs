// chessmen: generates every logo file of the site from the chess.men icon (chessmen/logo/chessmen-icon.svg,
// Chacha 2026-12-12). Same file names as the upstream logo files, so no code that uses them changes.
// Palette: deep emerald #277A62 (brand, light mode), soft emerald #65C6A4 (dark mode),
// midnight navy #101820 (dark background), off-white #F5F7F8 (light background).
//
// Run from the lila folder:  node chessmen/bin/make_logo.mjs
// Needs Google Chrome (headless) for the PNG files: set CHROME if it is not in the default place.
// Replaces chessmen/bin/make_logo.py (the temporary "c.m" text logo).

import { spawn } from 'node:child_process';
import { mkdtempSync, writeFileSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const DEEP = '#277A62';
const SOFT = '#65C6A4';
const NAVY = '#101820';
const LIGHT_TEXT = '#F1F5F9';
const OUT = resolve('public/logo');
const PUB = resolve('public');
const CHROME = process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe';

// the icon on a 100 x 100 grid: two filled squares, a dot, two outlined squares
const icon = (fill, stroke = fill) =>
  `<g fill="${fill}"><rect x="14" y="14" width="32" height="32" rx="4"/><rect x="54" y="54" width="32" height="32" rx="4"/>` +
  `<circle cx="70" cy="30" r="8"/></g><g fill="none" stroke="${stroke}" stroke-width="3">` +
  `<rect x="54" y="14" width="32" height="32" rx="4"/><rect x="14" y="54" width="32" height="32" rx="4"/></g>`;

const svg = (body, viewBox = '0 0 100 100') =>
  `<svg xmlns="http://www.w3.org/2000/svg" viewBox="${viewBox}">${body}</svg>\n`;

// app icon: the icon on a rounded navy tile (radius 0 = square, for apple-touch-icon)
const tile = (bg, fg, radius = 22) =>
  svg(`<rect width="100" height="100" rx="${radius}" fill="${bg}"/><g transform="translate(12 12) scale(0.76)">${icon(fg)}</g>`);

// favicon: follows the browser's own light / dark mode
const adaptive = svg(
  `<style>.f{fill:${DEEP}}.s{stroke:${DEEP}}@media (prefers-color-scheme:dark){.f{fill:${SOFT}}.s{stroke:${SOFT}}}</style>` +
    `<g class="f"><rect x="14" y="14" width="32" height="32" rx="4"/><rect x="54" y="54" width="32" height="32" rx="4"/>` +
    `<circle cx="70" cy="30" r="8"/></g><g class="s" fill="none" stroke-width="3">` +
    `<rect x="54" y="14" width="32" height="32" rx="4"/><rect x="14" y="54" width="32" height="32" rx="4"/></g>`,
);

const write = (path, text) => {
  writeFileSync(path, text);
  console.log('wrote', path);
};

write(join(OUT, 'lichess-favicon.svg'), adaptive);
write(join(OUT, 'lichess-favicon-invert.svg'), tile(NAVY, SOFT)); // the "your turn" blink in the browser tab
write(join(OUT, 'lichess.svg'), svg(icon('#000'))); // mono: mask-icon, zen toggle, structured data
write(join(OUT, 'lichess-white.svg'), svg(icon('#fff')));
write(resolve('chessmen/logo/chessmen-icon-dark.svg'), svg(icon(SOFT)));

// ---------- PNG files, drawn by headless Chrome ----------
const fontUrl = pathToFileURL(resolve('public/font/inter-latin.woff2')).href;
const wordmark = (w, h) => `<!doctype html><html><head><style>
@font-face{font-family:Inter;font-weight:100 900;src:url('${fontUrl}') format('woff2')}
html,body{margin:0;width:${w}px;height:${h}px;background:${NAVY};overflow:hidden}
.c{display:flex;flex-direction:column;align-items:center;justify-content:center;height:100%;gap:${Math.round(h * 0.06)}px}
svg{width:${Math.round(h * 0.42)}px;height:${Math.round(h * 0.42)}px}
.w{font:600 ${Math.round(h * 0.13)}px Inter,sans-serif;color:${LIGHT_TEXT};letter-spacing:-0.01em}.w span{color:${SOFT}}
</style></head><body><div class="c">${svg(icon(SOFT))}<div class="w">chess<span>.men</span></div></div></body></html>`;
const page = (svgText, w, h) =>
  `<!doctype html><html style="overflow:hidden"><body style="margin:0;background:transparent;overflow:hidden"><div style="width:${w}px;height:${h}px">` +
  svgText.replace('<svg ', `<svg width="${w}" height="${h}" `) +
  `</div></body></html>`;

// Chacha's favicon set (chessmen/logo/favicon, 2026-12-12): deep emerald icon on transparent. Its files are
// copied as they are; the other sizes lila uses are rendered in the same style.
const FAV = resolve('chessmen/logo/favicon');
const copy = (from, to) => {
  writeFileSync(to, readFileSync(join(FAV, from)));
  console.log('copied', from, '->', to);
};
copy('favicon-32x32.png', join(OUT, 'lichess-favicon-32.png'));
copy('android-chrome-192x192.png', join(OUT, 'lichess-favicon-192.png'));
copy('android-chrome-512x512.png', join(OUT, 'lichess-favicon-512.png'));
copy('apple-touch-icon.png', join(PUB, 'apple-touch-icon.png'));
copy('favicon.ico', join(PUB, 'favicon.ico'));
const plain = (fg, px) => page(svg(`<g transform="translate(-8 -8) scale(1.16)">${icon(fg)}</g>`), px, px);

const jobs = [];
for (const px of [64, 128, 256, 1024])
  jobs.push({ out: join(OUT, `lichess-favicon-${px}.png`), html: plain(DEEP, px), w: px, h: px });
jobs.push({ out: join(OUT, 'lichess-favicon-32-invert.png'), html: page(tile('#ffffff', DEEP), 32, 32), w: 32, h: 32 });
jobs.push({ out: join(OUT, 'lichess-mono-128.png'), html: page(svg(icon('#000')), 128, 128), w: 128, h: 128 });
jobs.push({ out: join(OUT, 'lichess-tile-wide.png'), html: wordmark(460, 340), w: 460, h: 340 });
const ico = []; // favicon.ico comes from Chacha's set

const tmp = mkdtempSync(join(tmpdir(), 'cmlogo-'));
const port = 9500 + Math.floor(Math.random() * 300);
const chrome = spawn(CHROME, [
  '--headless=new',
  '--disable-gpu',
  '--allow-file-access-from-files',
  `--remote-debugging-port=${port}`,
  `--user-data-dir=${join(tmp, 'profile')}`,
  'about:blank',
]);
const sleep = ms => new Promise(r => setTimeout(r, ms));
let target;
for (let i = 0; i < 50 && !target; i++) {
  await sleep(200);
  try {
    target = (await (await fetch(`http://127.0.0.1:${port}/json`)).json()).find(t => t.type === 'page');
  } catch {}
}
const ws = new WebSocket(target.webSocketDebuggerUrl);
await new Promise(r => (ws.onopen = r));
let seq = 0;
const pending = new Map();
ws.onmessage = e => {
  const m = JSON.parse(e.data);
  if (m.id && pending.has(m.id)) pending.get(m.id)(m.result), pending.delete(m.id);
};
const send = (method, params = {}) => new Promise(r => (pending.set(++seq, r), ws.send(JSON.stringify({ id: seq, method, params }))));
await send('Page.enable');
await send('Emulation.setDefaultBackgroundColorOverride', { color: { r: 0, g: 0, b: 0, a: 0 } });

async function render(html, w, h) {
  const file = join(tmp, `p${seq}.html`);
  writeFileSync(file, html);
  await send('Emulation.setDeviceMetricsOverride', { width: w, height: h, deviceScaleFactor: 1, mobile: false });
  await send('Page.navigate', { url: pathToFileURL(file).href });
  await sleep(600);
  const shot = await send('Page.captureScreenshot', { format: 'png', clip: { x: 0, y: 0, width: w, height: h, scale: 1 } });
  return Buffer.from(shot.data, 'base64');
}

for (const j of jobs) {
  writeFileSync(j.out, await render(j.html, j.w, j.h));
  console.log('wrote', j.out);
}

// favicon.ico: PNG images inside an ICO container (only when a size list is given above)
const pngs = [];
for (const i of ico) pngs.push({ px: i.px, data: await render(i.html, i.px, i.px) });
const header = Buffer.alloc(6 + 16 * pngs.length);
header.writeUInt16LE(0, 0);
header.writeUInt16LE(1, 2);
header.writeUInt16LE(pngs.length, 4);
let offset = header.length;
pngs.forEach((p, i) => {
  const e = 6 + 16 * i;
  header.writeUInt8(p.px, e);
  header.writeUInt8(p.px, e + 1);
  header.writeUInt16LE(1, e + 4);
  header.writeUInt16LE(32, e + 6);
  header.writeUInt32LE(p.data.length, e + 8);
  header.writeUInt32LE(offset, e + 12);
  offset += p.data.length;
});
if (pngs.length) {
  writeFileSync(join(PUB, 'favicon.ico'), Buffer.concat([header, ...pngs.map(p => p.data)]));
  console.log('wrote', join(PUB, 'favicon.ico'));
}

ws.close();
chrome.kill();
process.exit(0);
