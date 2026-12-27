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
  const memory = new Map(), store = { get: k => structuredClone(memory.get(k)), put: (k, v) => memory.set(k, structuredClone(v)), delete: k => memory.delete(k),
    list: ({ prefix }) => [...memory].filter(([k]) => k.startsWith(prefix)).map(([k, v]) => [k, structuredClone(v)]) };
  t.mock.method(console, 'warn', () => {});
  const s = { fake, time: Date.UTC(2026, 11, 25, 12) };
  s.restart = () => { s.relay = new Relay(loadConfig({ ...RELAY, ...fake.settings, ...settings }), store, () => s.time); };
  s.after = async (ms, ...pools) => { s.time += ms; await s.relay.step(pools); };
  s.restart();
  s.home = await s.relay.holder('192.0.2.7');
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
  assert.equal(s.relay.server(s.home), undefined);
  await s.after(25 * HOUR);
  assert.equal(s.relay.active, false);
});

test('nobody gets credentials for the open relay unless it is open', async t => {
  const s = await setup(t);
  await s.after(0, s.home);
  assert.equal(s.fake.made, 0);
  assert.equal(s.relay.video(s.home), 0);
});

test('phones without a key lose the picture first, then the relay, and the owners last', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  const both = [s.home, 'key'], now = () => [s.relay.video(s.home), !!s.relay.server(s.home), !!s.relay.server('key')];
  await s.after(0, ...both);
  assert.deepEqual(now(), [1000, true, true]);
  assert.notEqual(s.relay.server(s.home).username, s.relay.server('key').username);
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

test('who takes far too much loses the relay for the rest of the day, and nobody else', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  const other = await s.relay.holder('192.0.2.8'), all = ['key', other, s.home];
  assert.match(s.home, /^a[0-9a-f]{24}$/);
  assert.notEqual(s.home, other);
  await s.after(0, ...all);
  assert.deepEqual(s.fake.tags, { user1: 'key', user2: other, user3: s.home });
  const now = () => all.map(h => !!s.relay.server(h));
  s.fake.today = { key: [90 * GB, 90 * GB], [other]: [14 * GB, 15 * GB], [s.home]: [1 * GB, 29 * GB], '': [99 * GB, 0] };
  await s.after(5 * MINUTE, ...all);
  assert.deepEqual(now(), [true, true, false]);
  assert.deepEqual(s.fake.revoked, ['user3']);
  assert.equal(s.relay.video(s.home), 0);
  assert.ok(console.warn.mock.calls.length === 1 && !console.warn.mock.calls[0].arguments.join().includes('192'));

  // Neither a restart, nor asking again, nor a lower estimate helps.
  s.restart();
  assert.equal(await s.relay.holder('192.0.2.7'), s.home);
  s.fake.today = {};
  await s.after(5 * MINUTE, ...all);
  assert.deepEqual(now(), [true, true, false]);
  assert.equal(s.fake.made, 3);
  s.time = Date.UTC(2026, 11, 26, 0, 1);
  await s.after(0, ...all);
  assert.deepEqual(now(), [true, true, true]);
});

test('many are locked out in several steps, and the number of addresses is limited', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true', RELAY_MAX_ADDRESSES: '90' });
  const all = await Promise.all(Array.from({ length: 100 }, (_, i) => s.relay.holder(`192.0.2.${i}`)));
  await s.after(0, ...all);
  assert.equal(s.relay.backlog, true);
  await s.after(1000, ...all);
  await s.after(1000, ...all);
  assert.equal(s.fake.made, 90);
  assert.equal(s.relay.backlog, false);
  s.fake.used = 700 * GB;
  await s.after(5 * MINUTE, ...all);
  while (s.relay.backlog) await s.after(1000, ...all);
  assert.equal(s.fake.revoked.length, 90);
  assert.equal(s.relay.active, false);
});

test('switching the open relay off takes it away from strangers', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  await s.after(0, 'key', s.home);
  s.relay.config.RELAY_OPEN = false;
  await s.after(MINUTE, 'key');
  assert.deepEqual(s.fake.revoked, ['user2']);
  assert.ok(s.relay.server('key'));
});

test('no limits at all need no usage', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true', RELAY_MONTHLY_GB: '0', RELAY_OPEN_MONTHLY_GB: '0', RELAY_OPEN_PICTURE_GB: '0', RELAY_DAILY_GB_PER_IP: '0', ACCOUNT_ID: '', ANALYTICS_TOKEN: '' });
  await s.after(0, s.home);
  assert.equal(s.relay.video(s.home), 1000);
});

test('failing revocations back off without looping or starving owners, and 404 or key rotation forgets credentials', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  const open = await Promise.all(Array.from({ length: 45 }, (_, i) => s.relay.holder(`192.0.2.${i}`)));
  await s.after(0, 'key', ...open);
  while (s.relay.backlog) await s.after(1000, 'key', ...open);
  assert.equal(s.fake.made, 46);

  s.fake.used = 700 * GB;
  s.fake.revokeStatus = 502;
  await s.after(5 * MINUTE, 'key', ...open);
  assert.equal(s.relay.backlog, true);
  await s.after(1000, 'key', ...open);
  assert.equal(s.relay.backlog, false, 'failing revocations must back off instead of looping at 1 Hz');
  assert.ok(s.relay.server('key'), 'owners keep working while open revocations fail');

  s.fake.revokeStatus = 404;
  await s.after(MINUTE, 'key');
  while (s.relay.backlog) await s.after(1000, 'key');
  assert.equal(s.relay.server(open[0]), undefined);
  assert.ok(s.relay.server('key'));
  assert.equal(s.relay.active, true);

  s.fake.used = 900 * GB;
  await s.after(5 * MINUTE);
  assert.equal(s.relay.active, false, '404 on revoke forgets the credential');

  const rotated = await setup(t);
  await rotated.after(0, 'key');
  assert.ok(rotated.relay.server('key'));
  rotated.relay.config.TURN_KEY_ID = 'new-key-id';
  await rotated.after(MINUTE);
  assert.equal(rotated.relay.active, false, 'old keyId credentials are discarded');
});

test('concurrent step calls share one subrequest budget', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  const all = await Promise.all(Array.from({ length: 60 }, (_, i) => s.relay.holder(`198.51.100.${i}`)));
  await Promise.all(all.map(h => s.relay.step([h])));
  assert.ok(s.fake.made <= 38, `issued ${s.fake.made} in one coalesced batch (+2 usage queries)`);
  assert.equal(s.relay.backlog, true);
  await s.after(1000, ...all);
  assert.equal(s.fake.made, 60);
  assert.equal(s.relay.backlog, false);
});

test('daily global open-relay cap spreads the monthly quota, and idle holders are evicted at the cap', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  const other = await s.relay.holder('192.0.2.8');
  await s.after(0, 'key', s.home, other);
  // 2026-12-25 has 7 days left -> daily share of 700 GB is 100 GB.
  const big = await Promise.all(Array.from({ length: 8 }, (_, i) => s.relay.holder(`198.51.100.${i}`)));
  s.fake.today = Object.fromEntries(big.map(h => [h, [25 * GB, 0]])); // 200 GB = 2x share
  await s.after(5 * MINUTE, 'key', s.home, other);
  assert.equal(s.relay.video(s.home), 0, 'sound only at 2x daily share');
  assert.ok(s.relay.server(s.home));
  s.fake.today = Object.fromEntries(Array.from({ length: 20 }, (_, i) => [`a${i.toString(16).padStart(24, '0')}`, [25 * GB, 0]])); // 500 GB = 5x share
  await s.after(5 * MINUTE, 'key', s.home, other);
  assert.equal(s.relay.server(s.home), undefined, 'paused at 5x daily share');
  assert.ok(s.relay.server('key'), 'owners unaffected by open daily cap');
  s.fake.today = {};
  s.time = Date.UTC(2026, 11, 26, 0, 1);
  await s.after(0, 'key', s.home);
  assert.equal(s.relay.video(s.home), 1000, 'recovers next UTC day');

  const cap = await setup(t, { RELAY_OPEN: 'true', RELAY_MAX_ADDRESSES: '2' });
  const h1 = await cap.relay.holder('192.0.2.1'), h2 = await cap.relay.holder('192.0.2.2'), h3 = await cap.relay.holder('192.0.2.3');
  await cap.after(0, h1, h2);
  await cap.after(MINUTE, h3); // h1 and h2 are disconnected, so h1 is evicted
  assert.deepEqual(cap.fake.revoked, ['user1']);
  assert.equal(cap.relay.server(h1), undefined);
  assert.ok(cap.relay.server(h2));
  assert.ok(cap.relay.server(h3));
});

test('the limits of a day can be changed', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true', RELAY_DAY_SOUND_PERCENT: '10', RELAY_DAY_OFF_PERCENT: '20' });
  const now = () => [s.relay.video(s.home), !!s.relay.server(s.home)];
  await s.after(0, s.home); // the share is 100 GB
  s.fake.today = { ['a' + '1'.repeat(24)]: [10 * GB, 0] };
  await s.after(5 * MINUTE, s.home);
  assert.deepEqual(now(), [0, true]);
  s.fake.today = { ['a' + '1'.repeat(24)]: [20 * GB, 0] };
  await s.after(5 * MINUTE, s.home);
  assert.deepEqual(now(), [0, false]);
});

test('steps never overlap, whoever asks and when', async t => {
  const s = await setup(t, { RELAY_OPEN: 'true' });
  const all = await Promise.all(Array.from({ length: 12 }, (_, i) => s.relay.holder(`198.51.100.${i}`)));
  let running = 0, most = 0;
  const real = globalThis.fetch;
  t.mock.method(globalThis, 'fetch', async (...args) => {
    most = Math.max(most, ++running);
    try { return await real(...args); } finally { running--; }
  });
  const chain = async (first, second) => { await s.relay.step([first]); await s.relay.step([second]); };
  await Promise.all(Array.from({ length: 6 }, (_, i) => chain(all[i], all[i + 6])));
  assert.equal(most, 1);
  assert.equal(s.fake.made, 12);
  assert.ok(all.every(h => s.relay.server(h)));
});
