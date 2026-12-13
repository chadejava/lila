// chessmen: test client for the signed server API (/api/chessmen/...), signs like Chess Stream will.
// usage: node cs-signed-request.mjs <private-key.pem> <key-id> <METHOD> <url> [body-file|-]
//   env CM_TIME / CM_NONCE override the time and nonce (to test the refusals).
// The private key never leaves the machine that runs this script.
import { createSign, createHash, randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';

const [keyFile, kid, method, url, bodyArg] = process.argv.slice(2);
if (!url) {
  console.error('usage: node cs-signed-request.mjs <private-key.pem> <key-id> <METHOD> <url> [body-file|-]');
  process.exit(2);
}
const body = !bodyArg ? Buffer.alloc(0) : bodyArg === '-' ? readFileSync(0) : readFileSync(bodyArg);
const u = new URL(url);
const time = process.env.CM_TIME ?? String(Math.floor(Date.now() / 1000));
const nonce = process.env.CM_NONCE ?? randomBytes(18).toString('base64url');
const text = ['CM1', method.toUpperCase(), u.pathname + u.search, time, nonce, kid,
  createHash('sha256').update(body).digest('hex')].join('\n');
const sig = createSign('RSA-SHA256').update(text, 'utf8').sign(readFileSync(keyFile)).toString('base64url');
const res = await fetch(url, {
  method,
  headers: {
    'X-Chessmen-Key': kid, 'X-Chessmen-Time': time, 'X-Chessmen-Nonce': nonce, 'X-Chessmen-Signature': sig,
    ...(body.length ? { 'Content-Type': 'application/json' } : {}),
  },
  body: body.length ? body : undefined,
});
console.log(res.status, await res.text());
