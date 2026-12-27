import assert from 'node:assert/strict';
import test from 'node:test';
import { readFileSync } from 'node:fs';
import { loadConfig } from '../src/config.js';

const relay = { TURN_KEY_ID: 'id', TURN_TOKEN: 't', ACCOUNT_ID: 'a', ANALYTICS_TOKEN: 'b', RELAY_KEYS: 'a-relay-key-for-tests' };

test('without any settings there is no relay', () => {
  assert.equal(loadConfig({}).relay, false);
  assert.equal(loadConfig({}).RELAY_OPEN, false);
});

test('the relay is for owners of a key and has a limit, unless somebody says otherwise', () => {
  const c = loadConfig(relay);
  assert.deepEqual([c.relay, c.RELAY_OPEN, c.RELAY_MONTHLY_GB], [true, false, 900]);
  assert.deepEqual(loadConfig({ ...relay, RELAY_KEYS: 'first-key-of-some-length\nsecond-key-of-some-length, ' }).RELAY_KEYS.length, 2);
});

test('the settings in wrangler.jsonc are the standard ones', () => {
  const { vars } = JSON.parse(readFileSync(new URL('../wrangler.jsonc', import.meta.url), 'utf8').replace(/^\s*\/\/.*$/gm, ''));
  assert.deepEqual(loadConfig(vars), loadConfig({}));
});

test('mistakes are refused, and the message contains no secret', () => {
  for (const wrong of [
    { RELAY_OPEN: 'yes' }, { RELAY_OPEN: 'constructor' }, { RELAY_OPEN: 'true' }, { RELAY_KEYS: 'a-relay-key-for-tests' }, { TURN_TOKEN: 'secret' },
    { ...relay, TURN_TOKEN: '' }, { ...relay, RELAY_KEYS: 'secret' }, { ...relay, RELAY_KEYS: '' }, { ...relay, ANALYTICS_TOKEN: '' }, { ...relay, ACCOUNT_ID: '' },
    { ...relay, RELAY_MONTHLY_GB: '-1' }, { ...relay, RELAY_MONTHLY_GB: '1e3' }, { ...relay, RELAY_OPEN: 'true', RELAY_OPEN_MONTHLY_GB: '901' },
    { ...relay, RELAY_OPEN: 'true', RELAY_OPEN_MONTHLY_GB: '0' }, { ...relay, RELAY_DAY_SOUND_PERCENT: '501' }, { MAX_CONNECTIONS: '0' }, { STUN_URL: 'http://x' },
    ...['b.example.org', 'https://b.example.org', 'ws://b.example.org', 'wss://u:p@b.example.org', 'wss://', 'wss://a,wss://b,wss://c'].map(OTHER_SERVERS => ({ OTHER_SERVERS })),
  ]) assert.throws(() => loadConfig(wrong), e => !e.message.includes('secret'), JSON.stringify(wrong));
});
