// Access to the relay (TURN) of Cloudflare. Phones with a key share one set of credentials. Phones without one get their own set for each
// internet connection, so that somebody who misuses it can be locked out alone, also after connecting again.
// Nobody can limit single phones there: whoever has credentials can use them until they expire, are revoked, or the month is used up.

const MINUTE = 60_000, HOUR = 60 * MINUTE, GB = 1e9;
const LIFETIME = 24 * HOUR;
const RENEW = LIFETIME / 2; // phones ask again after 6 hours
const CHECK = 5 * MINUTE; // how often the usage is asked for
const UNKNOWN = 6 * HOUR; // without an answer for so long nobody gets the relay
const RETRY = 2 * MINUTE;
const CALLS = 40; // in one step, because Cloudflare allows 50 on the free plan

const MONTH_USAGE = 'query($account:string!,$from:Date!,$to:Date!){viewer{accounts(filter:{accountTag:$account}){' +
  'callsTurnUsageAdaptiveGroups(limit:1000,filter:{date_geq:$from,date_leq:$to}){dimensions{keyId}sum{egressBytes}}}}}';
const DAY_USAGE = 'query($account:string!,$key:string!,$from:Date!,$to:Date!){viewer{accounts(filter:{accountTag:$account}){' +
  'callsTurnUsageAdaptiveGroups(limit:10000,filter:{date_geq:$from,date_leq:$to,keyId:$key},orderBy:[sum_egressBytes_DESC,sum_ingressBytes_DESC]){dimensions{keyId customIdentifier}sum{egressBytes ingressBytes}}}}}';

/** All phones with a key. Any other holder is an internet connection without one, see holder(). */
export const OWNERS = 'key';

export class Relay {
  #pending = new Set();
  #running = null;
  #waiting = null;
  #lastError = '';
  #credentials = new Map(); // holder -> what works, the newest last
  #retry = new Map(); // holder -> time
  #revokeRetry = new Map(); // username -> time
  #calls = 0;

  /** store has get, put, delete and list, and survives restarts. */
  constructor(config, store, now = Date.now) {
    this.config = config;
    this.store = store;
    this.now = now;
    // used: bytes of this month, as known at the time `known`. blocked: who had too much on `day`, as known at the time `dayKnown`.
    this.state = store.get('relay') ?? { salt: crypto.randomUUID(), used: 0, known: 0, checked: 0, blocked: [], day: '', dayUsed: 0, dayKnown: 0, dayChecked: 0 };
    if (!store.get('relay')) store.put('relay', this.state);
    for (const [, c] of store.list({ prefix: 'c:' })) this.#of(c.holder).push(c);
    for (const list of this.#credentials.values()) list.sort((a, b) => a.made - b.made);
    /** There is more to do than one step may. */
    this.backlog = false;
  }

  /** Name of an internet connection, which does not show its address. */
  async holder(ip) {
    const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(this.state.salt + ip)));
    return 'a' + [...hash.subarray(0, 12)].map(b => b.toString(16).padStart(2, '0')).join('');
  }

  #of(holder) {
    let list = this.#credentials.get(holder);
    if (!list) this.#credentials.set(holder, list = []);
    return list;
  }

  #limit(holder) { return (holder === OWNERS ? this.config.RELAY_MONTHLY_GB : this.config.RELAY_OPEN_MONTHLY_GB) * GB; }

  #dayUsedToday(now) { return this.state.day === day(now) ? (this.state.dayUsed ?? 0) : 0; }

  /** What is left for phones without a key, spread over the days that are left. So one bad day cannot use up the month. */
  #dayShare(now) {
    const limit = this.config.RELAY_OPEN_MONTHLY_GB * GB;
    if (!limit) return Infinity;
    const d = new Date(now);
    const daysInMonth = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() + 1, 0)).getUTCDate();
    const daysLeft = daysInMonth - d.getUTCDate() + 1;
    const morningLeft = Math.max(0, limit - Math.max(0, this.state.used - this.#dayUsedToday(now)));
    return morningLeft / daysLeft;
  }

  /** Whoever holds this must lose it now. */
  #over(holder) {
    const now = this.now();
    return this.#limit(holder) > 0 && this.state.used >= this.#limit(holder) ||
      holder !== OWNERS && (!this.config.RELAY_OPEN || this.#dayUsedToday(now) >= this.config.RELAY_DAY_OFF_PERCENT / 100 * this.#dayShare(now)) ||
      this.#blocked(holder);
  }

  #blocked(holder) { return this.config.RELAY_DAILY_GB_PER_IP > 0 && this.state.day === day(this.now()) && this.state.blocked.includes(holder); }

  allowed(holder) {
    if (!this.config.relay || this.#over(holder)) return false;
    const now = this.now(), { known, dayKnown } = this.state;
    return (this.#limit(holder) === 0 || now - known < UNKNOWN) &&
      (holder === OWNERS || this.config.RELAY_DAILY_GB_PER_IP === 0 && this.config.RELAY_OPEN_MONTHLY_GB === 0 || now - dayKnown < UNKNOWN);
  }

  /** What phones get, or undefined. */
  server(holder) {
    if (!this.allowed(holder)) return undefined;
    const c = this.#credentials.get(holder)?.at(-1);
    const left = c ? c.made + LIFETIME - this.now() : 0;
    return left > LIFETIME / 10 ? { urls: c.urls, username: c.username, credential: c.credential, ttl: Math.floor(left / 1000) } : undefined;
  }

  /** False if a step could give this holder something better. */
  fresh(holder) { return !!this.server(holder) && this.now() - this.#credentials.get(holder).at(-1).made < RENEW; }

  /** kbit/s for the picture of a phone without a key. */
  video(holder) {
    const { RELAY_OPEN_PICTURE_GB: picture, RELAY_VIDEO_KBIT: kbit } = this.config;
    const now = this.now();
    return this.server(holder) && !(picture && this.state.used >= picture * GB) && this.#dayUsedToday(now) < this.config.RELAY_DAY_SOUND_PERCENT / 100 * this.#dayShare(now) ? kbit : 0;
  }

  /** While credentials are out, the usage must be watched, even if no phone is connected. */
  get active() { return this.#credentials.size > 0; }

  /** Brings everything up to date for these holders. Concurrent calls share one step and subrequest budget. */
  step(holders = []) {
    for (const h of holders) this.#pending.add(h);
    if (this.#running) return this.#waiting ??= this.#running.then(() => this.#run());
    this.#calls = 0;
    return this.#run();
  }

  #run() {
    const holders = [...this.#pending];
    this.#pending.clear();
    this.#waiting = null;
    return this.#running = this.#step(holders).catch(e => this.#failed('step', e))
      .finally(() => { if (!this.#waiting) this.#running = null; }); // otherwise the next one starts now, and nobody gets in between
  }

  async #step(holders) {
    const s = this.state, now = this.now(), before = JSON.stringify(s);
    this.backlog = false;
    if (s.day !== day(now)) { s.blocked = []; s.dayUsed = 0; }
    for (const list of [...this.#credentials.values()]) for (const c of [...list]) {
      if (now >= c.made + LIFETIME || c.keyId && c.keyId !== this.config.TURN_KEY_ID) this.#forget(c);
    }
    for (const [holder, time] of this.#retry) if (now >= time) this.#retry.delete(holder);
    for (const [user, time] of this.#revokeRetry) if (now >= time) this.#revokeRetry.delete(user);

    const activeHolders = new Set(holders);
    const concerned = new Set([...holders, ...this.#credentials.keys()]);
    const due = (checked, known, period) => now - checked >= CHECK || known > 0 && period(known) !== period(now) && now - checked >= MINUTE;
    if ([...concerned].some(h => this.#limit(h) > 0) && due(s.checked, s.known, month)) {
      s.checked = now;
      try {
        s.used = sum(await this.#usage(MONTH_USAGE, month(now) + '-01', now), g => g.sum.egressBytes);
        s.known = now;
      } catch (e) { this.#failed('usage', e); }
    }
    if ((this.config.RELAY_DAILY_GB_PER_IP > 0 || this.config.RELAY_OPEN_MONTHLY_GB > 0) && [...concerned].some(h => h !== OWNERS) && due(s.dayChecked, s.dayKnown, day)) {
      s.dayChecked = now;
      try {
        // In both directions for per-IP misuse: only egress costs money, but either can be misuse.
        const groups = await this.#usage(DAY_USAGE, day(now), now), each = new Map();
        let dayUsed = 0;
        for (const g of groups) {
          const holder = g.dimensions.customIdentifier;
          if (/^a[0-9a-f]{24}$/.test(holder)) {
            each.set(holder, (each.get(holder) ?? 0) + sum([g], g => g.sum.egressBytes + g.sum.ingressBytes));
            dayUsed += sum([g], g => g.sum.egressBytes);
          }
        }
        const blocked = this.config.RELAY_DAILY_GB_PER_IP > 0
          ? [...each].filter(([, bytes]) => bytes >= this.config.RELAY_DAILY_GB_PER_IP * GB).map(([holder]) => holder)
          : [];
        const added = blocked.filter(h => s.day !== day(now) || !s.blocked.includes(h)).length;
        if (added) console.warn(`relay: ${added} internet connections have had too much today`);
        // What was seen once stays, because Cloudflare only estimates large amounts.
        s.blocked = s.day === day(now) ? [...new Set([...s.blocked, ...blocked])] : blocked;
        s.dayUsed = dayUsed;
        s.day = day(now);
        s.dayKnown = now;
      } catch (e) { this.#failed('usage of today', e); }
    }
    if (JSON.stringify(s) !== before) this.store.put('relay', s);

    // Those who had too much first. Failing revocations back off so they cannot starve new credentials or loop every second.
    for (const holder of [...this.#credentials.keys()].filter(h => this.#over(h)).sort((a, b) => this.#blocked(b) - this.#blocked(a))) {
      for (const c of [...this.#of(holder)]) {
        if (this.#revokeRetry.has(c.username)) continue;
        if (this.#calls >= CALLS) return void (this.backlog = true);
        try {
          await this.#turn(`${encodeURIComponent(c.username)}/revoke`);
          this.#forget(c);
        } catch (e) {
          if (e.status === 404) this.#forget(c);
          else {
            this.#revokeRetry.set(c.username, now + MINUTE);
            this.#failed('revoke', e);
          }
        }
      }
    }
    const openCount = () => [...this.#credentials.keys()].filter(h => h !== OWNERS).length;
    for (const holder of new Set(holders)) {
      if (!this.allowed(holder) || this.fresh(holder) || this.#retry.has(holder)) continue;
      if (holder !== OWNERS && !this.#credentials.has(holder) && openCount() >= this.config.RELAY_MAX_ADDRESSES) {
        const idle = [...this.#credentials.keys()].find(h => h !== OWNERS && !activeHolders.has(h));
        if (!idle) {
          this.#failed('credentials', new Error('RELAY_MAX_ADDRESSES is reached'));
          continue;
        }
        let evicted = true;
        for (const c of [...this.#of(idle)]) {
          if (this.#revokeRetry.has(c.username)) { evicted = false; continue; }
          if (this.#calls >= CALLS) return void (this.backlog = true);
          try {
            await this.#turn(`${encodeURIComponent(c.username)}/revoke`);
            this.#forget(c);
          } catch (e) {
            if (e.status === 404) this.#forget(c);
            else {
              this.#revokeRetry.set(c.username, now + MINUTE);
              this.#failed('revoke', e);
              evicted = false;
            }
          }
        }
        if (!evicted || openCount() >= this.config.RELAY_MAX_ADDRESSES) continue;
      }
      if (this.#calls >= CALLS) return void (this.backlog = true);
      try {
        const c = { holder, keyId: this.config.TURN_KEY_ID, made: now, ...await this.#issue(holder) };
        this.#of(holder).push(c);
        this.store.put(name(c), c);
      } catch (e) {
        this.#retry.set(holder, now + RETRY);
        this.#failed('credentials', e);
      }
    }
  }

  #forget(c) {
    const rest = this.#of(c.holder).filter(other => other !== c);
    if (rest.length) this.#credentials.set(c.holder, rest); else this.#credentials.delete(c.holder);
    this.store.delete(name(c));
  }

  /** The log gets an error once, not every minute. It contains no addresses and no secrets. */
  #failed(what, e) {
    const text = `relay, ${what}: ${e.message}`;
    if (text !== this.#lastError) console.error(this.#lastError = text);
  }

  async #issue(holder) {
    const answer = await this.#turn('generate-ice-servers', { ttl: LIFETIME / 1000, customIdentifier: holder });
    for (const { urls, username, credential } of answer?.iceServers ?? []) {
      // Browsers block port 53, and phones use at most eight addresses.
      const good = [urls].flat().filter(u => /^turns?:/.test(u) && !u.includes(':53?')).slice(0, 6);
      if (username && credential && good.length) return { urls: good, username, credential };
    }
    throw new Error('the answer has no TURN server');
  }

  #turn(what, body) {
    return this.#call(`${this.config.TURN_API}/${encodeURIComponent(this.config.TURN_KEY_ID)}/credentials/${what}`, this.config.TURN_TOKEN, body);
  }

  /** What went through the relay with this TURN key since the day `from`. */
  async #usage(query, from, now) {
    const answer = await this.#call(this.config.GRAPHQL_API, this.config.ANALYTICS_TOKEN,
      { query, variables: { account: this.config.ACCOUNT_ID, ...(query === DAY_USAGE ? { key: this.config.TURN_KEY_ID } : {}), from, to: day(now) } });
    if (answer?.errors?.length) throw new Error(String(answer.errors[0].message).slice(0, 200));
    const accounts = answer?.data?.viewer?.accounts;
    if (accounts?.length !== 1) throw new Error('ACCOUNT_ID is unknown or the token may not see it');
    return accounts[0].callsTurnUsageAdaptiveGroups.filter(g => g.dimensions.keyId === this.config.TURN_KEY_ID);
  }

  async #call(url, token, body) {
    this.#calls++;
    const res = await fetch(url, { method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: body && JSON.stringify(body), redirect: 'manual', signal: AbortSignal.timeout(10_000) });
    if (!res.ok) {
      await res.body?.cancel();
      throw Object.assign(new Error(`status ${res.status}`), { status: res.status });
    }
    return res.status === 204 ? null : JSON.parse(await res.text() || 'null');
  }
}

const day = time => new Date(time).toISOString().slice(0, 10);
const month = time => day(time).slice(0, 7);
const name = c => `c:${c.holder}:${c.made}`;

function sum(groups, value) {
  const total = groups.reduce((n, g) => n + value(g), 0);
  if (!Number.isFinite(total)) throw new Error('the usage is no number');
  return total;
}
