// The rules for the relay, with a clock of their own.
import assert from 'node:assert/strict';
import test from 'node:test';
import { loadConfig } from '../src/config.js';
import { Relay } from '../src/relay.js';
import { fakeCloudflare, RELAY } from './start.js';

const MINUTE = 60_000, HOUR = 60 * MINUTE, GB = 1e9;

async function setup(t, settings = {}) {
  const fake = await fakeCloudflare();
  t.after(fake.stop);
  t.mock.method(console, 'error', () => {});
  const memory = new Map(), store = { get: k => structuredClone(memory.get(k)), put: (k, v) => memory.set(k, structuredClone(v)) };
  const s = { fake, time: Date.UTC(2026, 11, 25, 12) };
  s.restart = () => { s.relay = new Relay(loadConfig({ ...RELAY, ...fake.settings, ...settings }), store, () => s.time); };
  s.after = async (ms, ...pools) => { s.time += ms; await s.relay.step(pools); };
  s.restart();
  return s;
}

test('credentials are shared, renewed in time and survive a restart', async t => {
  const s = await setup(t);
  assert.equal(s.relay.server('key'), undefined);
  await s.after(0, 'key');
  assert.deepEqual(s.relay.server('key'), { username: 'user1', credential: 'pass', ttl: 86400,
    urls: ['turn:turn.cloudflare.com:3478?transport=udp', 'turn:turn.cloudflare.com:3478?transport=tcp', 'turns:turn.cloudflare.com:443?transport=tcp'] });
  assert.deepEqual(s.fake.queries[0], { account: 'account-id', from: '2026-12-01', to: '2026-12-25' });
  await Promise.all([s.after(HOUR, 'key'), s.after(0, 'key')]);
  s.restart();
  assert.equal(s.relay.server('key').username, 'user1');
  assert.equal(s.relay.server('key').ttl, 23 * 3600);
  await s.after(11 * HOUR, 'key');
  assert.equal(s.relay.server('key').username, 'user2');
  assert.equal(s.fake.made, 2);
  assert.equal(s.relay.server('open'), undefined);
  await s.after(25 * HOUR);
  assert.equal(s.relay.active, false);
});

test('nobody gets credentials for the open relay unless it is open', async t => {
  const s = await setup(t);
  await s.after(0, 'open');
  assert.equal(s.fake.made, 0);
  assert.equal(s.relay.video(), 0);
});

test('phones without a key lose the picture first, then the relay, and the owners last', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  const both = ['open', 'key'], now = () => [s.relay.video(), !!s.relay.server('open'), !!s.relay.server('key')];
  await s.after(0, ...both);
  assert.deepEqual(now(), [1000, true, true]);
  assert.notEqual(s.relay.server('open').username, s.relay.server('key').username);
  s.fake.used = 600 * GB;
  await s.after(MINUTE, ...both);
  assert.deepEqual(now(), [1000, true, true], 'asked for only every 5 minutes');
  await s.after(5 * MINUTE, ...both);
  assert.deepEqual(now(), [0, true, true]);
  s.fake.used = 700 * GB;
  await s.after(5 * MINUTE, ...both);
  assert.deepEqual(now(), [0, false, true]);
  assert.deepEqual(s.fake.revoked, ['user1']);
  s.fake.used = 900 * GB;
  await s.after(5 * MINUTE, ...both);
  assert.deepEqual(now(), [0, false, false]);
  assert.deepEqual(s.fake.revoked, ['user1', 'user2']);
  // A new month.
  s.fake.used = 0;
  s.time = Date.UTC(2027, 0, 1, 0, 0, 1);
  await s.after(0, ...both);
  assert.deepEqual(now(), [1000, true, true]);
  assert.equal(s.fake.queries.at(-1).from, '2027-01-01');
});

test('the limit also holds when no phone is connected, and a failed revocation is tried again', async t => {
  const s = await setup(t);
  await s.after(0, 'key');
  s.fake.used = 900 * GB;
  await s.after(5 * MINUTE);
  assert.deepEqual(s.fake.revoked, ['user1']);

  const other = await setup(t);
  await other.after(0, 'key');
  other.relay.state.used = 900 * GB;
  other.fake.fail = true;
  await other.after(MINUTE);
  assert.equal(other.relay.active, true);
  other.fake.fail = false;
  await other.after(MINUTE);
  assert.deepEqual(other.fake.revoked, ['user1']);
});

test('without knowing the usage there is no relay', async t => {
  const s = await setup(t);
  s.fake.fail = true;
  await s.after(0, 'key');
  assert.equal(s.relay.server('key'), undefined);
  s.fake.fail = false;
  await s.after(6 * MINUTE, 'key');
  assert.ok(s.relay.server('key'));
  s.fake.fail = true;
  await s.after(5 * HOUR, 'key');
  assert.ok(s.relay.server('key'), 'a short failure does no harm');
  await s.after(HOUR, 'key');
  assert.equal(s.relay.server('key'), undefined);
  assert.ok(console.error.mock.calls.every(c => !/token|127\.0\.0\.1/.test(c.arguments.join())));
});

test('no limit needs no usage', async t => {
  const s = await setup(t, { RELAY_MONTHLY_GB: '0', ACCOUNT_ID: '', ANALYTICS_TOKEN: '' });
  await s.after(0, 'key');
  assert.ok(s.relay.server('key'));
  assert.equal(s.fake.queries.length, 0);
});
