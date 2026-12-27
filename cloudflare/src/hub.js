// Connects the two roles of a topic. It sees only encrypted messages and stores none of them.
// All phones share one Hub: at Cloudflare that is one small object which sleeps between messages. What it knows about a
// connection is attached to that connection and is gone with it. ../../protocol/PROTOCOL.md describes the messages.
import { DurableObject } from 'cloudflare:workers';
import { loadConfig } from './config.js';
import { OWNERS, Relay } from './relay.js';

const MAX_MESSAGE = 64 << 10;
const MAX_TOPICS = 16;
const ROLES = ['baby', 'parent'];
const QUIET_TICK = 5 * 60_000;
const ICE_PATIENCE = 3000; // phones get an answer after this time, and the relay later

export class Hub extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.config = loadConfig(env);
    this.relay = new Relay(this.config, ctx.storage.kv);
    this.clients = new Map(); // WebSocket -> what is attached to it
    this.tick = Math.min(60, this.config.IDLE_SECONDS) * 1000;
    this.topics = new Map(); // topic -> [WebSocket of the baby, of the parent]
    this.connectionBuckets = new WeakMap();
    this.addressBuckets = new Map();
    this.guessBuckets = new Map(); // by the scrambled name of the address, because they are stored
    for (const [holder, tokens, at] of ctx.storage.kv.get('guesses') ?? []) {
      const b = Object.assign(new Bucket(GUESS_BURST), { tokens, at });
      if (b.level(GUESSES_PER_SECOND) < b.burst) this.guessBuckets.set(holder, b);
    }
    for (const ws of ctx.getWebSockets()) { // after a sleep
      const c = ws.deserializeAttachment();
      if (!c || ws.readyState !== WebSocket.OPEN) continue;
      this.clients.set(ws, c);
      this.connectionBuckets.set(ws, Object.assign(new Bucket(this.config.MESSAGE_BURST), {
        tokens: c.tokens ?? this.config.MESSAGE_BURST, at: c.tokensAt ?? Date.now() }));
      for (const [topic, role] of Object.entries(c.topics)) this.#slots(topic)[role] = ws;
    }
  }

  async fetch(request) {
    const ip = addressPrefix(request.headers.get('CF-Connecting-IP') ?? '');
    let same = 0;
    for (const c of this.clients.values()) if (c.ip === ip) same++;
    const flooding = (this.addressBuckets.get(ip)?.level(this.config.MESSAGES_PER_SECOND_PER_IP) ?? Infinity) < 1;
    if (flooding || same >= this.config.MAX_CONNECTIONS_PER_IP || this.clients.size >= this.config.MAX_CONNECTIONS)
      return new Response('too many connections\n', { status: 429 });

    const { 0: phone, 1: ws } = new WebSocketPair();
    this.ctx.acceptWebSocket(ws);
    const now = Date.now();
    this.clients.set(ws, { ip, topics: {}, heard: now, tokens: this.config.MESSAGE_BURST, tokensAt: now, wrongKeys: 0, asked: false, keyed: false, relay: false, video: 0 });
    this.#save(ws);
    if (await this.ctx.storage.getAlarm() === null) await this.ctx.storage.setAlarm(Date.now() + this.tick);
    this.#send(ws, { t: 'welcome', v: 1, others: this.config.OTHER_SERVERS.length ? this.config.OTHER_SERVERS : undefined });
    return new Response(null, { status: 101, webSocket: phone });
  }

  async webSocketMessage(ws, data) {
    const c = this.clients.get(ws);
    if (!c) return;
    const { MESSAGE_BURST, MESSAGES_PER_SECOND, MESSAGE_BURST_PER_IP, MESSAGES_PER_SECOND_PER_IP } = this.config;
    const connBucket = bucket(this.connectionBuckets, ws, MESSAGE_BURST);
    if (!connBucket.take(MESSAGES_PER_SECOND) ||
      !bucket(this.addressBuckets, c.ip, MESSAGE_BURST_PER_IP).take(MESSAGES_PER_SECOND_PER_IP)) return this.#end(ws, 1008, 'rate-limited');
    if (data.length > MAX_MESSAGE || data.byteLength > MAX_MESSAGE) return this.#end(ws, 1009, 'too big');
    c.heard = Date.now();
    c.tokens = connBucket.tokens;
    c.tokensAt = connBucket.at;
    this.#save(ws);

    let m;
    try { m = JSON.parse(data); } catch { /* no object */ }
    if (typeof data !== 'string' || m === null || typeof m !== 'object') return this.#send(ws, { t: 'error', code: 'bad-message' });
    const topic = typeof m.topic === 'string' ? m.topic : '';
    let code;
    switch (m.t) {
      case 'ping': this.#send(ws, { t: 'pong' }); break;
      case 'join': code = this.#join(ws, c, topic, ROLES.indexOf(m.role)); break;
      case 'leave': this.#leave(ws, c, topic); break;
      case 'msg': code = this.#forward(c, topic, m.data); break;
      case 'ice': code = await this.#ice(ws, c, typeof m.relayKey === 'string' ? m.relayKey : ''); break;
      default: // A newer app may know more types than this server.
    }
    if (code) this.#send(ws, { t: 'error', code, topic: topic.slice(0, 32) || undefined });
    if (code === 'rate-limited' && ++c.wrongKeys > 3) this.#end(ws, 1008, 'rate-limited');
  }

  webSocketClose(ws) {
    try { ws.close(); } catch { /* closed already */ } // without an answer the phone would wait for it
    this.#drop(ws);
  }

  webSocketError(ws) { this.#drop(ws); }

  async alarm() {
    try {
      // Nobody tells the server when a phone has lost its network.
      const limit = Date.now() - this.config.IDLE_SECONDS * 1000;
      for (const [ws, c] of [...this.clients]) if (c.heard < limit) this.#end(ws, 1001, 'idle');
      for (const [ip, b] of this.addressBuckets) if (b.level(this.config.MESSAGES_PER_SECOND_PER_IP) >= b.burst) this.addressBuckets.delete(ip);
      this.#saveGuesses();
      if (this.config.relay) {
        await this.relay.step(this.#activeHolders());
        this.#announce();
      }
    } finally {
      const pause = this.relay.backlog ? 1000 : this.clients.size ? this.tick : this.relay.active || this.guessBuckets.size ? QUIET_TICK : 0;
      if (pause) await this.ctx.storage.setAlarm(Date.now() + pause);
    }
  }

  #slots(topic) {
    let slots = this.topics.get(topic);
    if (!slots) this.topics.set(topic, slots = [undefined, undefined]);
    return slots;
  }

  #join(ws, c, topic, role) {
    if (role < 0 || !/^[0-9a-f]{32}$/.test(topic) || (c.topics[topic] ?? role) !== role) return 'bad-message';
    if (!(topic in c.topics) && Object.keys(c.topics).length >= MAX_TOPICS) return 'too-many-topics';
    const slots = this.#slots(topic), old = slots[role];
    if (old && old !== ws) {
      // Usually a dead connection of the same phone after a network change.
      delete this.clients.get(old).topics[topic];
      this.#save(old);
      this.#send(old, { t: 'error', code: 'replaced', topic });
    }
    slots[role] = ws;
    c.topics[topic] = role;
    this.#save(ws);
    const other = slots[1 - role];
    this.#send(ws, { t: 'peer', topic, online: !!other });
    if (other) this.#send(other, { t: 'peer', topic, online: true });
  }

  #leave(ws, c, topic) {
    if (!Object.hasOwn(c.topics, topic)) return;
    const role = c.topics[topic], slots = this.#slots(topic);
    delete c.topics[topic];
    this.#save(ws);
    slots[role] = undefined;
    if (slots[1 - role]) this.#send(slots[1 - role], { t: 'peer', topic, online: false });
    else this.topics.delete(topic);
  }

  #forward(c, topic, data) {
    if (!Object.hasOwn(c.topics, topic) || typeof data !== 'string') return 'bad-message';
    const other = this.#slots(topic)[1 - c.topics[topic]];
    if (other) this.#send(other, { t: 'msg', topic, data });
  }

  #activeHolders(...extra) {
    return [...new Set([...extra, ...[...this.clients.values()].filter(c => c.asked && (c.keyed || this.config.RELAY_OPEN)).map(c => c.holder).filter(Boolean)])];
  }

  #saveGuesses() {
    for (const [holder, b] of this.guessBuckets) if (b.level(GUESSES_PER_SECOND) >= b.burst) this.guessBuckets.delete(holder);
    if (this.guessBuckets.size > MAX_GUESSERS) { // whoever has guessed least is forgotten
      const all = [...this.guessBuckets].sort(([, a], [, b]) => a.tokens - b.tokens);
      this.guessBuckets = new Map(all.slice(0, MAX_GUESSERS));
    }
    if (this.guessBuckets.size) this.ctx.storage.kv.put('guesses', [...this.guessBuckets].map(([holder, b]) => [holder, b.tokens, b.at]));
    else if (this.ctx.storage.kv.get('guesses')) this.ctx.storage.kv.delete('guesses');
  }

  /** Answers a phone that asks for the relay. */
  async #ice(ws, c, key) {
    const address = await this.relay.holder(c.ip);
    let code, keyed = false;
    if (key && this.config.relay) {
      keyed = await this.#keyFits(key);
      if (!keyed) {
        const allowed = bucket(this.guessBuckets, address, GUESS_BURST).take(GUESSES_PER_SECOND);
        code = allowed ? 'bad-relay-key' : 'rate-limited';
        if (allowed) this.#saveGuesses();
      }
    }
    const holder = keyed ? OWNERS : address;
    if ((keyed || this.config.RELAY_OPEN) && this.config.relay && !this.relay.fresh(holder)) {
      let timer;
      const scheduleBacklog = async () => { if (this.relay.backlog) await this.ctx.storage.setAlarm(Date.now() + 1000); };
      const ready = this.relay.step(this.#activeHolders(holder));
      const late = await Promise.race([ready, new Promise(r => { timer = setTimeout(r, ICE_PATIENCE, true); })]);
      clearTimeout(timer);
      if (late) this.ctx.waitUntil(ready.then(async () => { this.#announce(); await scheduleBacklog(); }));
      else await scheduleBacklog();
    }
    if (!this.clients.has(ws)) return;
    c.asked = true;
    c.keyed = keyed;
    c.holder = holder;
    this.#offer(ws, c);
    return code;
  }

  /** In constant time. Both sides are hashed, so also the length stays secret. */
  async #keyFits(key) {
    const hash = async text => new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text)));
    const given = await hash(key);
    let fits = false;
    for (const k of this.config.RELAY_KEYS) {
      const want = await hash(k);
      let different = 0;
      for (let i = 0; i < want.length; i++) different |= want[i] ^ given[i];
      fits = different === 0 || fits;
    }
    return fits;
  }

  /** Everything for the connection. Phones understand it at any time. */
  #offer(ws, c) {
    const servers = [{ urls: [this.config.STUN_URL] }];
    let ttl = 86400;
    const server = this.relay.server(c.holder);
    if (server) ({ ttl } = server), servers.push({ ...server, ttl: undefined });
    c.relay = !!server;
    c.video = this.#video(c);
    this.#save(ws);
    this.#send(ws, { t: 'ice', servers, relay: c.relay, ttl, video: c.video });
  }

  /** Undefined: no limit. */
  #video(c) { return c.keyed || !this.config.RELAY_OPEN ? undefined : this.relay.video(c.holder); }

  /** Tells phones what has changed. */
  #announce() {
    for (const [ws, c] of [...this.clients]) {
      if (!c.asked) continue;
      if (!!this.relay.server(c.holder) !== c.relay) this.#offer(ws, c);
      else if (this.#video(c) !== c.video) {
        c.video = this.#video(c);
        this.#save(ws);
        this.#send(ws, { t: 'relay', relay: c.relay, video: c.video });
      }
    }
  }

  #save(ws) {
    try { ws.serializeAttachment(this.clients.get(ws)); } catch { /* just closed */ }
  }

  #send(ws, message) {
    try { ws.send(JSON.stringify(message)); } catch { /* closed, webSocketClose follows */ }
  }

  #end(ws, code, reason) {
    try { ws.close(code, reason); } catch { /* closed already */ }
    this.#drop(ws);
  }

  #drop(ws) {
    const c = this.clients.get(ws);
    if (!c) return;
    for (const topic of Object.keys(c.topics)) this.#leave(ws, c, topic);
    this.clients.delete(ws);
  }
}

const GUESS_BURST = 10;
const MAX_GUESSERS = 10000;
const GUESSES_PER_SECOND = 1 / 30;

/** Token bucket. */
class Bucket {
  constructor(burst) { this.burst = this.tokens = burst; this.at = Date.now(); }

  level(perSecond) {
    const now = Date.now();
    this.tokens = Math.min(this.burst, this.tokens + (now - this.at) / 1000 * perSecond);
    this.at = now;
    return this.tokens;
  }

  take(perSecond) {
    if (this.level(perSecond) < 1) return false;
    this.tokens--;
    return true;
  }
}

function bucket(map, key, burst) {
  let b = map.get(key);
  if (!b) map.set(key, b = new Bucket(burst));
  return b;
}

/** The address used for limits: IPv4, or the first 64 bits of IPv6, because one connection has so many. It is never logged. */
export function addressPrefix(ip) {
  if (!ip.includes(':')) return ip;
  if (ip.includes('.')) return ip.slice(ip.lastIndexOf(':') + 1); // IPv4 in IPv6
  const [head, tail] = ip.toLowerCase().split('::');
  const groups = head ? head.split(':') : [];
  if (tail !== undefined) {
    const end = tail ? tail.split(':') : [];
    while (groups.length + end.length < 8) groups.push('0');
    groups.push(...end);
  }
  return groups.slice(0, 4).map(g => g.replace(/^0+(?=.)/, '')).join(':') + '::/64';
}
