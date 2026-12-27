// All settings, with their limits. README.md explains them. A wrong value stops the service instead of being guessed.

const whole = (min, max) => v => /^\d+$/.test(v) && +v >= min && +v <= max ? +v : undefined;
const yes = v => ({ true: true, false: false })[v];
const list = v => v.split(/[\s,]+/).filter(Boolean);
const text = v => v;

const SETTINGS = {
  JURISDICTION: ['eu', v => /^[a-z]+$/.test(v) ? v : undefined],
  OTHER_SERVERS: ['', v => {
    const urls = list(v);
    return urls.length <= 2 && urls.every(u => /^(wss:\/\/[^/@\s]+|ws:\/\/127\.0\.0\.1(:\d+)?)(\/[^@\s]*)?$/.test(u)) ? urls : undefined;
  }],
  STUN_URL: ['stun:stun.cloudflare.com:3478', v => /^stuns?:[\w.:[\]-]+$/.test(v) ? v : undefined],

  MAX_CONNECTIONS: ['5000', whole(1, 30000)],
  MAX_CONNECTIONS_PER_IP: ['32', whole(1, 30000)],
  MESSAGE_BURST: ['200', whole(20, 100000)],
  MESSAGES_PER_SECOND: ['5', whole(1, 1000)],
  MESSAGE_BURST_PER_IP: ['600', whole(20, 100000)],
  MESSAGES_PER_SECOND_PER_IP: ['10', whole(1, 1000)],
  IDLE_SECONDS: ['90', whole(1, 3600)], // phones send a ping every 25 seconds

  TURN_KEY_ID: ['', text],
  TURN_TOKEN: ['', text],
  ACCOUNT_ID: ['', text],
  ANALYTICS_TOKEN: ['', text],
  RELAY_KEYS: ['', v => list(v).every(k => k.length >= 16) ? list(v) : undefined],
  RELAY_OPEN: ['false', yes],
  RELAY_MONTHLY_GB: ['900', whole(0, 1000000)],
  RELAY_OPEN_MONTHLY_GB: ['700', whole(0, 1000000)],
  RELAY_OPEN_PICTURE_GB: ['600', whole(0, 1000000)],
  RELAY_DAY_SOUND_PERCENT: ['200', whole(1, 10000)],
  RELAY_DAY_OFF_PERCENT: ['500', whole(1, 10000)],
  RELAY_DAILY_GB_PER_IP: ['30', whole(0, 1000000)],
  RELAY_MAX_ADDRESSES: ['10000', whole(1, 100000)],
  RELAY_VIDEO_KBIT: ['1000', whole(0, 100000)],

  // Other addresses are for tests.
  TURN_API: ['https://rtc.live.cloudflare.com/v1/turn/keys', text],
  GRAPHQL_API: ['https://api.cloudflare.com/client/v4/graphql', text],
};

export function loadConfig(env) {
  const c = {};
  for (const [name, [standard, read]] of Object.entries(SETTINGS)) {
    const given = String(env[name] ?? '').trim();
    c[name] = read(given === '' ? standard : given);
    if (c[name] === undefined) throw new Error(`${name} has a wrong value`); // which may be a secret
  }
  c.relay = c.TURN_KEY_ID !== '';
  if (c.relay) {
    if (!c.TURN_TOKEN) throw new Error('TURN_TOKEN is missing');
    if (!c.RELAY_OPEN && !c.RELAY_KEYS.length) throw new Error('nobody could use the relay: set RELAY_KEYS or RELAY_OPEN');
    if ((c.RELAY_MONTHLY_GB || c.RELAY_OPEN && (c.RELAY_OPEN_MONTHLY_GB || c.RELAY_DAILY_GB_PER_IP)) && !(c.ACCOUNT_ID && c.ANALYTICS_TOKEN))
      throw new Error('a limit for the relay needs ACCOUNT_ID and ANALYTICS_TOKEN');
    if (c.RELAY_MONTHLY_GB && c.RELAY_OPEN && (!c.RELAY_OPEN_MONTHLY_GB || c.RELAY_OPEN_MONTHLY_GB > c.RELAY_MONTHLY_GB))
      throw new Error('RELAY_OPEN_MONTHLY_GB must not be above RELAY_MONTHLY_GB');
    if (c.RELAY_DAY_SOUND_PERCENT > c.RELAY_DAY_OFF_PERCENT) throw new Error('RELAY_DAY_SOUND_PERCENT must not be above RELAY_DAY_OFF_PERCENT');
  } else if (c.TURN_TOKEN || c.RELAY_KEYS.length || c.RELAY_OPEN) {
    throw new Error('TURN_KEY_ID is missing');
  }
  return c;
}
