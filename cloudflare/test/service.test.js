// The whole service in the runtime of Cloudflare. The cases are those of ../../server/server_test.go.
import assert from 'node:assert/strict';
import test from 'node:test';
import { fakeCloudflare, KEY, RELAY, start } from './start.js';

const TOPIC = '0123456789abcdef0123456789abcdef';
const wait = ms => new Promise(r => setTimeout(r, ms));

async function service(t, settings, options) {
  const s = await start({ JURISDICTION: 'none', ...settings }, options);
  t.after(s.stop);
  s.phone = async headers => {
    const ws = new WebSocket(s.url.replace('http', 'ws') + '/v1/ws', { headers });
    const got = [], waiting = [];
    ws.onmessage = e => { const m = JSON.parse(e.data); waiting.length ? waiting.shift()(m) : got.push(m); };
    const p = { ws, got, closed: new Promise(r => { ws.onclose = r; }) };
    t.after(() => ws.close());
    p.send = m => ws.send(typeof m === 'string' ? m : JSON.stringify(m));
    p.want = async kind => {
      const m = got.shift() ?? await Promise.race([new Promise(r => waiting.push(r)), wait(9000).then(() => { throw new Error(`no ${kind}`); })]);
      assert.equal(m.t, kind, JSON.stringify(m));
      return m;
    };
    p.join = async role => { p.send({ t: 'join', topic: TOPIC, role }); return (await p.want('peer')).online; };
    await new Promise((good, bad) => { ws.onopen = good; ws.onerror = () => bad(new Error('refused')); });
    p.welcome = await p.want('welcome');
    return p;
  };
  return s;
}

test('messages and presence', async t => {
  const s = await service(t, { OTHER_SERVERS: 'wss://b.example.org, wss://c.example.org' });
  const baby = await s.phone(), parent = await s.phone();
  assert.deepEqual(baby.welcome, { t: 'welcome', v: 1, others: ['wss://b.example.org', 'wss://c.example.org'] });
  assert.equal(await baby.join('baby'), false);
  assert.equal(await parent.join('parent'), true);
  assert.equal((await baby.want('peer')).online, true);
  parent.send({ t: 'msg', topic: TOPIC, data: 'secret' });
  assert.deepEqual(await baby.want('msg'), { t: 'msg', topic: TOPIC, data: 'secret' });

  // The newest connection owns the role, and the old one cannot throw it out.
  const fresh = await s.phone();
  assert.equal(await fresh.join('parent'), true);
  assert.equal((await parent.want('error')).code, 'replaced');
  assert.equal((await baby.want('peer')).online, true);
  parent.ws.close(1000);
  const closed = await Promise.race([parent.closed, wait(3000)]);
  assert.ok(closed?.wasClean, 'the service must answer when a phone says goodbye');
  baby.send({ t: 'msg', topic: TOPIC, data: 'x' });
  assert.equal((await fresh.want('msg')).data, 'x');

  // The service sleeps after 10 quiet seconds, and must know everything when it wakes up.
  await wait(15_000);
  fresh.send({ t: 'msg', topic: TOPIC, data: 'after the sleep' });
  assert.equal((await baby.want('msg')).data, 'after the sleep');
  fresh.ws.close();
  assert.equal((await baby.want('peer')).online, false);
  baby.send({ t: 'leave', topic: TOPIC });
  baby.send({ t: 'ping' });
  await baby.want('pong');
});

test('bad input', async t => {
  const s = await service(t), p = await s.phone();
  for (const m of ['nonsense', 'null', '[]', '7', { t: 'join', topic: 'short', role: 'baby' }, { t: 'join', topic: TOPIC, role: 'admin' }, { t: 'join', topic: [TOPIC], role: 'baby' },
    { t: 'msg', topic: TOPIC, data: 'not joined' }, { t: 'msg', topic: '__proto__', data: 'x' }]) {
    p.send(m);
    if (m === '[]') continue; // an object without a type is ignored like any unknown type
    assert.equal((await p.want('error')).code, 'bad-message', JSON.stringify(m));
  }
  p.ws.send(new Uint8Array([1, 2]));
  assert.equal((await p.want('error')).code, 'bad-message');
  for (let i = 0; i <= 16; i++) {
    p.send({ t: 'join', topic: i.toString(16).padStart(32, '0'), role: 'baby' });
    if (i < 16) await p.want('peer'); else assert.equal((await p.want('error')).code, 'too-many-topics');
  }
  p.send({ t: 'join', topic: '0'.repeat(32), role: 'parent' });
  assert.equal((await p.want('error')).code, 'bad-message');
  p.send({ t: 'later' });
  p.send({ t: 'ping' });
  await p.want('pong');
  p.send({ t: 'msg', data: 'x'.repeat(70_000) });
  assert.equal((await p.closed).code, 1009);
});

test('limits: floods, connections, silence', async t => {
  const s = await service(t, { MAX_CONNECTIONS_PER_IP: 2, IDLE_SECONDS: 3 });
  const flood = await s.phone(), quiet = await s.phone();
  await assert.rejects(s.phone(), /refused/);
  for (let i = 0; i < 300; i++) flood.send({ t: 'leave' });
  assert.equal((await flood.closed).code, 1008);
  const [closed] = await Promise.all([quiet.closed, wait(3000)]);
  assert.equal(closed.code, 1001);
  await s.phone();

  const few = await service(t, {}, { connects: 2 });
  await few.phone();
  await few.phone();
  await assert.rejects(few.phone(), /refused/);
});

test('one address cannot keep the service busy with many connections', async t => {
  const s = await service(t, { MESSAGE_BURST_PER_IP: 100, MESSAGES_PER_SECOND_PER_IP: 1 });
  const phones = await Promise.all([s.phone(), s.phone()]);
  for (let i = 0; i < 80; i++) for (const p of phones) p.send({ t: 'leave' });
  await Promise.race(phones.map(p => p.closed));
  await assert.rejects(s.phone(), /refused/);
});

test('the relay needs a key', async t => {
  const fake = await fakeCloudflare();
  t.after(fake.stop);
  const s = await service(t, { ...RELAY, ...fake.settings }), p = await s.phone();
  p.send({ t: 'ice' });
  assert.deepEqual(await p.want('ice'), { t: 'ice', servers: [{ urls: ['stun:stun.cloudflare.com:3478'] }], relay: false, ttl: 86400 });
  p.send({ t: 'ice', relayKey: KEY });
  const m = await p.want('ice');
  assert.equal(m.relay, true);
  assert.equal(m.video, undefined);
  assert.equal(m.servers[1].username, 'user1');
  for (let i = 0; i < 11; i++) {
    p.send({ t: 'ice', relayKey: 'wrong' });
    assert.equal((await p.want('ice')).relay, false);
    assert.equal((await p.want('error')).code, i < 10 ? 'bad-relay-key' : 'rate-limited');
  }
  p.send({ t: 'ice', relayKey: KEY });
  assert.equal((await p.want('ice')).relay, true, 'guesses of others must not take the relay away from the owner');
  for (let i = 0; i < 3; i++) p.send({ t: 'ice', relayKey: 'wrong' });
  assert.equal((await p.closed).code, 1008);
  assert.equal(fake.made, 1);
});

test('a slow relay does not delay the rest, and phones hear about changes', async t => {
  const fake = await fakeCloudflare();
  t.after(fake.stop);
  fake.slow = 1500; // three times: usage of the month, of the day, and credentials
  const s = await service(t, { ...RELAY, ...fake.settings, RELAY_OPEN: 'true' }), p = await s.phone();
  p.send({ t: 'ice' });
  p.send({ t: 'ping' });
  await p.want('pong');
  assert.equal((await p.want('ice')).relay, false);
  const m = await p.want('ice');
  assert.deepEqual([m.relay, m.video, m.servers.length], [true, 1000, 2]);

  // Another phone at the same place gets the same access, and one with the key another.
  const q = await s.phone();
  q.send({ t: 'ice' });
  assert.equal((await q.want('ice')).servers[1].username, m.servers[1].username);
  q.send({ t: 'ice', relayKey: KEY });
  const owner = await q.want('ice');
  assert.ok(owner.relay && owner.video === undefined && owner.servers[1].username !== m.servers[1].username);
  assert.equal(fake.made, 2);
});

test('web', async t => {
  const s = await service(t);
  for (const [path, kind] of [['/watch', 'text/html'], ['/watch/app.js', 'text/javascript'], ['/watch/style.css', 'text/css']]) {
    const res = await fetch(s.url + path);
    assert.equal(res.status, 200, path);
    assert.ok(res.headers.get('Content-Type').startsWith(kind), path);
    assert.match(res.headers.get('Content-Security-Policy'), /default-src 'none'/);
    assert.match(res.headers.get('Cache-Control'), /no-transform/);
  }
  const status = async (path, options) => (await fetch(s.url + path, options)).status;
  assert.equal(await (await fetch(s.url + '/healthz')).text(), 'ok\n');
  assert.equal(await status('/v1/ws'), 426);
  assert.equal(await status('/_headers'), 404);
  assert.equal(await status('/src/index.js'), 404);
  assert.equal(await status('/healthz', { method: 'POST' }), 405);
  await assert.rejects(s.phone({ Origin: 'https://evil.example' }), /refused/);
  await s.phone({ Origin: s.url });

  const wrong = await service(t, { RELAY_OPEN: 'yes' });
  assert.equal((await fetch(wrong.url + '/healthz')).status, 500);
});

test('wrong-key rate limit survives hibernation', async t => {
  const fake = await fakeCloudflare();
  t.after(fake.stop);
  const s = await service(t, { ...RELAY, ...fake.settings }), p = await s.phone();
  for (let i = 0; i < 10; i++) {
    p.send({ t: 'ice', relayKey: 'wrong' });
    assert.equal((await p.want('ice')).relay, false);
    assert.equal((await p.want('error')).code, 'bad-relay-key');
  }
  await wait(12_000); // Durable Object hibernates after ~10 quiet seconds
  p.send({ t: 'ice', relayKey: 'wrong' });
  assert.equal((await p.want('ice')).relay, false);
  assert.equal((await p.want('error')).code, 'rate-limited');
});
