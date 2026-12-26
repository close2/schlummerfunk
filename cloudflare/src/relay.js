// Access to the relay (TURN) of Cloudflare. Phones with a key and phones without one get different credentials,
// so that strangers can be locked out while the owners still have something left.
// Nobody can limit single phones there: whoever has credentials can use them until they expire, are revoked, or the month is used up.

const MINUTE = 60_000, HOUR = 60 * MINUTE, GB = 1e9;
const LIFETIME = 24 * HOUR;
const RENEW = LIFETIME / 2; // phones ask again after 6 hours
const CHECK = 5 * MINUTE; // how often the usage is asked for
const UNKNOWN = 6 * HOUR; // without an answer for so long nobody gets the relay
const RETRY = 2 * MINUTE;

const USAGE = 'query($account:string!,$from:Date!,$to:Date!){viewer{accounts(filter:{accountTag:$account}){' +
  'callsTurnUsageAdaptiveGroups(limit:1000,filter:{date_geq:$from,date_leq:$to}){dimensions{keyId}sum{egressBytes}}}}}';

export class Relay {
  #queue = Promise.resolve();
  #lastError = '';

  /** store has get and put and survives restarts. */
  constructor(config, store, now = Date.now) {
    this.config = config;
    this.store = store;
    this.now = now;
    // issued: credentials that still work. used: bytes of this month, as known at the time `known`.
    this.state = store.get('relay') ?? { issued: [], used: 0, known: 0, checked: 0, retry: {} };
  }

  limit(pool) { return (pool === 'key' ? this.config.RELAY_MONTHLY_GB : this.config.RELAY_OPEN_MONTHLY_GB) * GB; }

  #over(pool) { return this.limit(pool) > 0 && this.state.used >= this.limit(pool); }

  allowed(pool) {
    if (!this.config.relay || pool === 'open' && !this.config.RELAY_OPEN) return false;
    return this.limit(pool) === 0 || !this.#over(pool) && this.now() - this.state.known < UNKNOWN;
  }

  /** What phones get, or undefined. */
  server(pool) {
    if (!this.allowed(pool)) return undefined;
    const c = this.state.issued.findLast(c => c.pool === pool);
    const left = c ? c.made + LIFETIME - this.now() : 0;
    return left > LIFETIME / 10 ? { urls: c.urls, username: c.username, credential: c.credential, ttl: Math.floor(left / 1000) } : undefined;
  }

  /** kbit/s for the picture of a phone without a key. */
  video() {
    const { RELAY_OPEN_PICTURE_GB: picture, RELAY_VIDEO_KBIT: kbit } = this.config;
    return this.server('open') && !(picture && this.state.used >= picture * GB) ? kbit : 0;
  }

  /** While credentials are out, the usage must be watched, even if no phone is connected. */
  get active() { return this.state.issued.length > 0; }

  /** Brings everything up to date for these pools. One at a time. */
  step(pools) {
    return this.#queue = this.#queue.then(() => this.#step(pools)).catch(e => this.#failed('step', e));
  }

  async #step(pools) {
    const s = this.state, now = this.now(), before = JSON.stringify(s);
    s.issued = s.issued.filter(c => now < c.made + LIFETIME);
    const limited = pools.concat(s.issued.map(c => c.pool)).some(p => this.limit(p) > 0);
    const newMonth = s.known > 0 && month(s.known) !== month(now);
    if (limited && (now - s.checked >= CHECK || newMonth && now - s.checked >= MINUTE)) {
      s.checked = now;
      try {
        s.used = await this.#usage(now);
        s.known = now;
      } catch (e) { this.#failed('usage', e); }
    }
    for (const c of s.issued.filter(c => this.#over(c.pool))) {
      try {
        await this.#call(`${this.config.TURN_API}/${encodeURIComponent(this.config.TURN_KEY_ID)}/credentials/${encodeURIComponent(c.username)}/revoke`, this.config.TURN_TOKEN);
        s.issued = s.issued.filter(other => other !== c);
      } catch (e) { this.#failed('revoke', e); } // again with the next step
    }
    for (const pool of new Set(pools)) {
      const newest = s.issued.findLast(c => c.pool === pool);
      if (!this.allowed(pool) || newest && now - newest.made < RENEW || now < (s.retry[pool] ?? 0)) continue;
      try {
        s.issued.push({ pool, made: now, ...await this.#credentials() });
        delete s.retry[pool];
      } catch (e) {
        s.retry[pool] = now + RETRY;
        this.#failed('credentials', e);
      }
    }
    if (JSON.stringify(s) !== before) this.store.put('relay', s);
  }

  /** The log gets an error once, not every minute. It contains no addresses and no secrets. */
  #failed(what, e) {
    const text = `relay, ${what}: ${e.message}`;
    if (text !== this.#lastError) console.error(this.#lastError = text);
  }

  async #credentials() {
    const answer = await this.#call(`${this.config.TURN_API}/${encodeURIComponent(this.config.TURN_KEY_ID)}/credentials/generate-ice-servers`,
      this.config.TURN_TOKEN, { ttl: LIFETIME / 1000 });
    for (const { urls, username, credential } of answer?.iceServers ?? []) {
      // Browsers block port 53, and phones use at most eight addresses.
      const good = [urls].flat().filter(u => /^turns?:/.test(u) && !u.includes(':53?')).slice(0, 6);
      if (username && credential && good.length) return { urls: good, username, credential };
    }
    throw new Error('the answer has no TURN server');
  }

  /** What Cloudflare has sent for this key since the month began. It is what they charge for. */
  async #usage(now) {
    const answer = await this.#call(this.config.GRAPHQL_API, this.config.ANALYTICS_TOKEN,
      { query: USAGE, variables: { account: this.config.ACCOUNT_ID, from: month(now) + '-01', to: new Date(now).toISOString().slice(0, 10) } });
    if (answer?.errors?.length) throw new Error(String(answer.errors[0].message).slice(0, 200));
    const accounts = answer?.data?.viewer?.accounts;
    if (accounts?.length !== 1) throw new Error('ACCOUNT_ID is unknown or the token may not see it');
    let sum = 0;
    for (const g of accounts[0].callsTurnUsageAdaptiveGroups) if (g.dimensions.keyId === this.config.TURN_KEY_ID) sum += g.sum.egressBytes;
    if (!Number.isFinite(sum)) throw new Error('the usage is no number');
    return sum;
  }

  async #call(url, token, body) {
    const res = await fetch(url, { method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: body && JSON.stringify(body), redirect: 'manual', signal: AbortSignal.timeout(10_000) });
    if (!res.ok) {
      await res.body?.cancel();
      throw new Error(`status ${res.status}`);
    }
    return res.status === 204 ? null : JSON.parse(await res.text() || 'null');
  }
}

const month = time => new Date(time).toISOString().slice(0, 7);
