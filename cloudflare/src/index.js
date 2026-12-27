// The entrance. The page for browsers (public/watch) is served by Cloudflare without running any of this.
import { loadConfig } from './config.js';
import { addressPrefix } from './hub.js';

export { Hub } from './hub.js';

const answer = (text, status = 200, headers = {}) => new Response(text + '\n', { status, headers: {
  'Content-Type': 'text/plain; charset=utf-8', 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store', ...headers } });

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method !== 'GET') return answer('only GET', 405, { Allow: 'GET' });
    if (url.pathname === '/') return answer('schlummerfunk server\nhttps://github.com/close2/schlummerfunk');
    if (url.pathname !== '/healthz' && url.pathname !== '/v1/ws') return answer('not found', 404);

    let config;
    try {
      config = loadConfig(env);
    } catch (e) {
      console.error(`configuration: ${e.message}`);
      return answer('wrong configuration, see the log', 500);
    }
    if (url.pathname === '/healthz') return answer('ok');

    if (request.headers.get('Upgrade')?.toLowerCase() !== 'websocket') return answer('for WebSocket only', 426, { Upgrade: 'websocket' });
    if (url.protocol !== 'https:' && !['127.0.0.1', 'localhost'].includes(url.hostname)) return answer('https only', 403);
    // Pages of other sites must not use the connection of their visitors.
    const origin = request.headers.get('Origin');
    if (origin !== null && URL.parse(origin)?.host !== url.host) return answer('wrong origin', 403);
    // Keeps most of a flood away from the hub.
    const { success } = await env.CONNECTS.limit({ key: addressPrefix(request.headers.get('CF-Connecting-IP') ?? '') });
    if (!success) return answer('too many connections', 429);

    const hubs = config.JURISDICTION === 'none' ? env.HUB : env.HUB.jurisdiction(config.JURISDICTION);
    return hubs.get(hubs.idFromName('hub')).fetch(request);
  },
};
