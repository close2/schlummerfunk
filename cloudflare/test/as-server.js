#!/usr/bin/env node
// Behaves like the program in ../../server, with the same variables, so that the tests of the apps and of the page can use it:
// SF_TEST_SERVER_BINARY=$PWD/test/as-server.js. It relays nothing.
import { readFileSync } from 'node:fs';
import { fakeCloudflare, RELAY, start } from './start.js';

const env = name => process.env['SF_' + name] ?? '';
const settings = { OTHER_SERVERS: env('OTHER_SERVERS'), JURISDICTION: 'none' };
let fake;
if (env('RELAY_KEYS') || env('RELAY_OPEN') === 'true') {
  fake = await fakeCloudflare();
  fake.made = process.pid * 1000; // no two servers have the same user names
  if (env('STATE_FILE')) fake.used = +/"monthBytes":(\d+)/.exec(readFileSync(env('STATE_FILE'), 'utf8'))[1];
  Object.assign(settings, RELAY, fake.settings, { RELAY_KEYS: env('RELAY_KEYS'), RELAY_OPEN: env('RELAY_OPEN') || 'false',
    RELAY_MONTHLY_GB: 2000, RELAY_OPEN_MONTHLY_GB: env('RELAY_MONTHLY_GB') || 1000, RELAY_OPEN_PICTURE_GB: 900 });
}
const service = await start(settings, { port: +(env('LISTEN') || '127.0.0.1:8080').split(':').pop() });
console.log('started', service.url);
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, async () => { fake?.stop(); await service.stop(); process.exit(0); });
