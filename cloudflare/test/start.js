// Runs the service on this computer, in the same runtime as at Cloudflare, and a stand-in for their relay.
import { createServer } from 'node:http';
import { fileURLToPath } from 'node:url';

process.env.WRANGLER_SEND_METRICS = 'false';
process.env.WRANGLER_HIDE_BANNER = 'true';
process.env.WRANGLER_LOG ??= 'error';
const { unstable_startWorker } = await import('wrangler');

export const KEY = 'a-relay-key-for-tests';
export const RELAY = { TURN_KEY_ID: 'key-id', TURN_TOKEN: 'turn-token', ACCOUNT_ID: 'account-id', ANALYTICS_TOKEN: 'analytics-token', RELAY_KEYS: KEY };

async function freePort() {
  const s = createServer();
  await new Promise(r => s.listen(0, '127.0.0.1', r));
  const { port } = s.address();
  await new Promise(r => s.close(r));
  return port;
}

export async function start(settings = {}, { port, connects = 10000 } = {}) {
  port ??= await freePort();
  const text = Object.fromEntries(Object.entries(settings).map(([name, value]) => [name, { type: 'plain_text', value: String(value) }]));
  const worker = await unstable_startWorker({
    config: fileURLToPath(new URL('../wrangler.jsonc', import.meta.url)),
    envFiles: [],
    bindings: { ...text, CONNECTS: { type: 'ratelimit', namespace_id: '1', simple: { limit: connects, period: 60 } } },
    dev: { server: { hostname: '127.0.0.1', port }, origin: { hostname: `127.0.0.1:${port}`, secure: false }, inspector: false, watch: false, persist: false, logLevel: 'error' },
  });
  await worker.ready;
  const url = new URL(await worker.url).origin;
  return { url, stop: () => worker.dispose() };
}

/** Answers like the documentation of Cloudflare says. */
export async function fakeCloudflare() {
  const fake = { made: 0, tags: {}, used: 0, today: {}, fail: false, slow: 0, revoked: [], queries: [] };
  const server = createServer(async (req, res) => {
    let body = '';
    for await (const part of req) body += part;
    if (fake.slow) await new Promise(r => setTimeout(r, fake.slow));
    const input = body ? JSON.parse(body) : {};
    const auth = req.headers.authorization, revoke = /^\/keys\/key-id\/credentials\/(.+)\/revoke$/.exec(req.url);
    const reply = (status, value) => res.writeHead(status, { 'Content-Type': 'application/json' }).end(value && JSON.stringify(value));
    if (fake.fail) reply(502);
    else if (req.url === '/keys/key-id/credentials/generate-ice-servers' && auth === 'Bearer turn-token' && input.ttl === 86400) {
      fake.tags[`user${++fake.made}`] = input.customIdentifier;
      reply(201, { iceServers: [{ urls: ['stun:stun.cloudflare.com:3478', 'stun:stun.cloudflare.com:53'] }, {
        urls: ['turn:turn.cloudflare.com:3478?transport=udp', 'turn:turn.cloudflare.com:53?transport=udp', 'turn:turn.cloudflare.com:3478?transport=tcp',
          'turns:turn.cloudflare.com:443?transport=tcp'], username: `user${fake.made}`, credential: 'pass' }] });
    } else if (revoke && auth === 'Bearer turn-token') {
      if (fake.revokeStatus && fake.revokeStatus !== 204) return reply(fake.revokeStatus);
      fake.revoked.push(revoke[1]);
      reply(204);
    }
    else if (req.url === '/graphql' && auth === 'Bearer analytics-token') {
      const accounts = groups => reply(200, { errors: null, data: { viewer: { accounts: [{ callsTurnUsageAdaptiveGroups: groups }] } } });
      if (input.query.includes('customIdentifier')) return accounts(Object.entries(fake.today).map(([customIdentifier, [egressBytes, ingressBytes]]) =>
        ({ dimensions: { keyId: 'key-id', customIdentifier }, sum: { egressBytes, ingressBytes } })));
      fake.queries.push(input.variables);
      accounts([{ dimensions: { keyId: 'key-id' }, sum: { egressBytes: fake.used } }, { dimensions: { keyId: 'other' }, sum: { egressBytes: 99e12 } }]);
    } else reply(403);
  });
  await new Promise(r => server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${server.address().port}`;
  fake.settings = { TURN_API: `${base}/keys`, GRAPHQL_API: `${base}/graphql` };
  fake.stop = () => { server.closeAllConnections(); server.close(); };
  return fake;
}
