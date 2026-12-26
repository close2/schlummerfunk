// Checks the running service from outside, like a phone and a browser: npm run check -- https://schlummerfunk.hexe.monster
// With RELAY_KEY=… in the environment also the relay.
import assert from 'node:assert/strict';

const base = new URL(process.argv[2] ?? 'https://schlummerfunk.hexe.monster').origin;
let failed = 0;
async function check(what, run) {
  try { console.log('ok:', what, await run() ?? ''); } catch (e) { failed = 1; console.log('FAILED:', what, '-', e.message); }
}

function connect(headers) {
  const ws = new WebSocket(base.replace('http', 'ws') + '/v1/ws', { headers });
  const got = [];
  let wake = () => {};
  ws.onmessage = e => { got.push(JSON.parse(e.data)); wake(); };
  const until = async done => {
    const end = Date.now() + 10_000;
    while (Date.now() < end) {
      const m = done();
      if (m) return m;
      await new Promise(r => { wake = r; setTimeout(r, 200); });
    }
    throw new Error('no answer in 10 seconds');
  };
  const refused = new Promise((_, bad) => { ws.onerror = () => bad(new Error('connection refused')); });
  refused.catch(() => {});
  return { ws, send: m => ws.send(JSON.stringify(m)), want: (t, more = () => true) => Promise.race([refused, until(() => got.find(m => m.t === t && more(m)))]) };
}

await check('configuration', async () => {
  const res = await fetch(base + '/healthz');
  assert.equal(res.status, 200, `status ${res.status}: ${(await res.text()).slice(0, 100)}`);
});
await check('page for browsers', async () => {
  const res = await fetch(base + '/watch'), text = await res.text();
  assert.equal(res.status, 200);
  assert.match(res.headers.get('content-security-policy') ?? '', /default-src 'none'/);
  assert.equal(text.match(/<script/g).length, 1, 'somebody has added a script to the page');
});
await check('other pages may not connect', async () => {
  const p = connect({ Origin: 'https://example.org' });
  await assert.rejects(p.want('welcome'), /refused/);
});
const topic = Buffer.from(crypto.getRandomValues(new Uint8Array(16))).toString('hex');
const baby = connect(), parent = connect();
await check('two phones find each other', async () => {
  await Promise.all([baby.want('welcome'), parent.want('welcome')]);
  baby.send({ t: 'join', topic, role: 'baby' });
  await baby.want('peer');
  parent.send({ t: 'join', topic, role: 'parent' });
  await baby.want('peer', m => m.online);
  const start = Date.now();
  parent.send({ t: 'msg', topic, data: 'hello' });
  assert.equal((await baby.want('msg')).data, 'hello');
  return `(${Date.now() - start} ms)`;
});
await check('addresses for the connection', async () => {
  baby.send({ t: 'ice' });
  const m = await baby.want('ice');
  return `relay without a key: ${m.relay ? 'yes' : 'no'}`;
});
if (process.env.RELAY_KEY) await check('relay with the key', async () => {
  parent.send({ t: 'ice', relayKey: process.env.RELAY_KEY });
  await parent.want('ice', m => m.relay);
});
process.exit(failed);
