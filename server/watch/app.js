import { base64url, exchange, hex, open, pairKeys, random, seal } from './crypto.js';
import { qr } from './qr.js';

const german = navigator.language.toLowerCase().startsWith('de');
const t = (en, de) => german ? de : en;
const socketUrl = location.origin.replace(/^http/, 'ws') + '/v1/ws';
const main = document.getElementById('main');

function element(tag, props = {}, ...children) {
  const e = Object.assign(document.createElement(tag), props);
  e.append(...children);
  return e;
}

// What is remembered: name, topic, and keys that cannot be read out.

const database = new Promise((done, failed) => {
  const r = indexedDB.open('schlummerfunk', 1);
  r.onupgradeneeded = () => r.result.createObjectStore('pairs', { keyPath: 'topic' });
  r.onsuccess = () => done(r.result);
  r.onerror = () => failed(r.error);
});

async function store(mode, action) {
  const db = await database;
  return new Promise((done, failed) => {
    const r = action(db.transaction('pairs', mode).objectStore('pairs'));
    r.onsuccess = () => done(r.result);
    r.onerror = () => failed(r.error);
  });
}

function parseObject(text) {
  try {
    const v = JSON.parse(text);
    return v && typeof v === 'object' && !Array.isArray(v) ? v : null;
  } catch { return null; }
}

const relayKey = () => { try { return localStorage.getItem('relayKey') || ''; } catch { return ''; } };
const setRelayKey = value => { try { if (value) localStorage.setItem('relayKey', value); else localStorage.removeItem('relayKey'); } catch {} };
const iceFrame = () => relayKey() ? { t: 'ice', relayKey: relayKey() } : { t: 'ice' };
let relayKeyRejected = false;

/** One connection to the server for one topic. Comes back by itself. */
class Line {
  constructor(keys, on) {
    this.keys = keys;
    this.on = on;
    this.pause = 1000;
    this.iceAt = 0;
    this.hasRelay = null;
    this.connect();
  }

  connect() {
    const ws = this.ws = new WebSocket(socketUrl);
    this.heard = Date.now();
    ws.onmessage = async e => {
      const m = parseObject(e.data);
      if (!m) return;
      this.heard = Date.now();
      if (m.t === 'welcome') {
        this.pause = 1000;
        this.iceAt = Date.now();
        this.hasRelay = null;
        this.send({ t: 'join', topic: this.keys.topic, role: 'parent' });
        this.send(iceFrame());
      } else if (m.t === 'msg') {
        const signal = await open(this.keys, m.data);
        if (signal) this.on(signal, null);
      } else if (m.t === 'error' && m.code === 'replaced') {
        this.close();
        this.on(null, m);
      } else if (m.t === 'error' && m.code === 'bad-relay-key') {
        relayKeyRejected = true;
        this.on(null, m);
      } else {
        if (m.t === 'ice') {
          this.hasRelay = m.relay === true;
          this.iceAt = Date.now();
          if (this.hasRelay) relayKeyRejected = false;
        }
        if (m.t === 'relay') {
          this.iceAt = Date.now();
          this.send(iceFrame());
        }
        this.on(null, m);
      }
    };
    ws.onclose = () => {
      clearInterval(this.ping);
      if (this.closed || this.ws !== ws) return;
      this.on(null, { t: 'gone' });
      this.timer = setTimeout(() => this.connect(), this.pause * (0.5 + Math.random() / 2)); // not all in the same moment
      this.pause = Math.min(this.pause * 2, 15000);
    };
    this.ping = setInterval(() => {
      if (Date.now() - this.heard > 40000) return ws.close();
      this.send({ t: 'ping' });
      const refresh = relayKey() && this.hasRelay === false && !relayKeyRejected ? 10 * 60_000 : 6 * 3600_000;
      if (this.iceAt && Date.now() - this.iceAt >= refresh) {
        this.iceAt = Date.now();
        this.send(iceFrame());
      }
    }, 15000);
  }

  send(frame) { if (this.ws.readyState === WebSocket.OPEN) this.ws.send(JSON.stringify(frame)); }
  async signal(signal) { this.send({ t: 'msg', topic: this.keys.topic, data: await seal(this.keys, signal) }); }

  close() {
    this.closed = true;
    clearTimeout(this.timer);
    clearInterval(this.ping);
    this.ws.close();
  }
}

const deviceName = () => {
  const a = navigator.userAgent;
  const kind = /TV|Tizen|Web0S|BRAVIA|AFT/i.test(a) ? 'TV' : /Mobile/.test(a) ? t('Phone browser', 'Handy-Browser') : t('Browser', 'Browser');
  const system = /Windows|Android|iPhone|iPad|Macintosh|CrOS|Linux/.exec(a)?.[0].replace('Macintosh', 'Mac').replace('CrOS', 'Chromebook');
  return kind + (system && kind !== 'TV' ? ` (${system})` : '');
};

// Pairing: the phone scans a code from this screen. The code holds a one-time secret and never leaves this browser.

let pairing = null;

async function pair() {
  stopPairing();
  const mine = pairing = {};
  const secret = random(32), own = await exchange(), keys = await pairKeys(secret);
  const lifetime = 10 * 60;
  const invite = { v: 1, s: base64url(secret), exp: Math.floor(Date.now() / 1000) + lifetime, name: deviceName(), server: socketUrl.replace('/v1/ws', ''), pk: own.fingerprint };
  const code = 'schlummerfunk://watch?d=' + base64url(new TextEncoder().encode(JSON.stringify(invite)));
  if (pairing !== mine) return;
  const canvas = draw(code);
  canvas.dataset.code = code; // for "copy" and for tests
  const sid = hex(random(8));
  let n = 0;
  const ask = () => mine.line.signal({ k: 'pair-req', v: 1, min: 1, sid, n: ++n, name: invite.name, pub: own.pub });
  // The keys are derived before anything is stored, because a database transaction does not wait.
  mine.line = new Line(keys, async (signal, frame) => {
    if (frame?.t === 'peer' && frame.online) ask();
    if (signal?.k !== 'pair-ok' || pairing !== mine || mine.done || signal.to !== sid) return;
    mine.done = true;
    const permanent = await pairKeys(await own.pairKey(signal.pub, secret));
    await store('readwrite', s => s.put({ ...permanent, name: String(signal.name || '?').slice(0, 40) }));
    stopPairing();
    show();
  });
  mine.repeat = setInterval(ask, 2000);
  mine.end = setTimeout(() => { if (pairing === mine) pair(); }, (lifetime - 5) * 1000);
  const copy = element('button', { textContent: t('Copy the code', 'Code kopieren'), onclick: () => navigator.clipboard?.writeText(code) });
  main.replaceChildren(element('section', { className: 'card pair' },
    element('h2', { textContent: t('Watch on this screen', 'Auf diesem Bildschirm zusehen') }),
    canvas,
    element('ol', {},
      element('li', { textContent: t('Open schlummerfunk on the baby phone.', 'Öffne schlummerfunk auf dem Babyhandy.') }),
      element('li', { textContent: t('Tap “Add a browser or TV” and scan this code.', 'Tippe auf „Browser oder Fernseher hinzufügen“ und scanne diesen Code.') })),
    copy));
}

function stopPairing() {
  if (!pairing) return;
  clearInterval(pairing.repeat);
  clearTimeout(pairing.end);
  pairing.line?.close();
  pairing = null;
}

function draw(code) {
  const rows = qr(code), border = 4;
  const canvas = element('canvas', { width: rows.length + 2 * border, height: rows.length + 2 * border });
  const c = canvas.getContext('2d');
  c.fillStyle = '#fff';
  c.fillRect(0, 0, canvas.width, canvas.height);
  c.fillStyle = '#000';
  rows.forEach((row, y) => row.forEach((dark, x) => { if (dark) c.fillRect(x + border, y + border, 1, 1); }));
  return canvas;
}

/** One baby phone: connection, picture, sound and what is written about it. */
class Watch {
  constructor(pair) {
    this.pair = pair;
    this.servers = [];
    this.video = element('video', { autoplay: true, playsInline: true, muted: true });
    this.message = element('p');
    this.bar = element('i');
    this.info = element('span', { className: 'small' });
    this.screen = element('div', { className: 'screen' }, this.video, this.message);
    this.sound = element('button', { className: 'main', onclick: () => this.mute(!this.video.muted) });
    this.card = element('section', { className: 'card' },
      element('div', { className: 'row' }, element('h2', { textContent: pair.name }), this.info), this.screen,
      element('div', { className: 'level' }, this.bar),
      element('div', { className: 'row' }, this.sound,
        element('button', { textContent: t('Full screen', 'Vollbild'), onclick: () => document.fullscreenElement ? document.exitFullscreen() : this.screen.requestFullscreen?.() }),
        element('button', { textContent: t('Remove', 'Entfernen'), onclick: () => this.remove() })));
    this.mute(true);
    this.restart();
    this.line = new Line(pair, (signal, frame) => signal ? this.onSignal(signal) : this.onFrame(frame));
    this.timer = setInterval(() => this.tick(), 1000);
  }

  mute(off) {
    this.video.muted = off;
    if (!off) this.video.play().catch(() => this.mute(true)); // browsers want a click first
    this.sound.textContent = off ? t('Turn on the sound', 'Ton einschalten') : t('Mute', 'Stumm');
    this.sound.className = off ? 'main' : '';
  }

  async remove() {
    if (!confirm(t('Remove this baby phone from this browser?', 'Dieses Babyhandy aus diesem Browser entfernen?'))) return;
    this.close();
    await store('readwrite', s => s.delete(this.pair.topic));
    show();
  }

  close() {
    clearInterval(this.timer);
    clearTimeout(this.iceTimer);
    this.pc?.close();
    this.line.close();
  }

  /** A new session is simpler than a repair, and here nobody minds the second. */
  restart() {
    clearTimeout(this.iceTimer);
    this.pc?.close();
    this.pc = null;
    this.sid = hex(random(8));
    this.peer = null;
    this.n = 0;
    this.offer = 0;
    this.waiting = [];
    this.startedAt = Date.now();
    this.askedAt = 0;
    this.beat = 0;
    this.connected = false;
    this.frames = this.framesAt = 0;
    this.state = {};
    this.level = -96;
  }

  send(k, more = {}) { return this.line.signal({ k, v: 1, min: 1, sid: this.sid, n: ++this.n, ...(this.peer ? { to: this.peer } : {}), ...more }); }

  hello() {
    this.askedAt = Date.now();
    this.send('hello', { name: deviceName() });
  }

  onFrame(m) {
    if (m.t === 'peer') {
      this.online = m.online;
      if (m.online && !this.peer) this.hello();
    }
    if (m.t === 'ice') {
      const next = (m.servers || []).map(s => ({ ...s }));
      const changed = JSON.stringify(next) !== JSON.stringify(this.servers);
      this.servers = next;
      if (changed && this.pc) {
        try { this.pc.setConfiguration({ iceServers: this.servers, bundlePolicy: 'max-bundle' }); } catch {}
        if (!this.connected) {
          clearTimeout(this.iceTimer);
          const pc = this.pc;
          this.iceTimer = setTimeout(() => {
            if (this.pc === pc && !this.connected) {
              this.restart();
              if (this.online) this.hello();
            }
          }, 2000);
        }
      }
    }
    if (m.t === 'error' && m.code === 'replaced') this.replaced = true; // the same page in another window
    if (m.t === 'error' && m.code === 'bad-relay-key') this.write(Date.now());
  }

  async onSignal(s) {
    if (s.to !== this.sid) return;
    if (s.k === 'bye') {
      this.stopped = s.why === 'user';
      return this.restart();
    }
    if (s.k === 'offer') return this.onOffer(s);
    if (s.k === 'cand' && s.sid === this.peer) {
      const c = { candidate: s.cand, sdpMid: s.mid ?? '', sdpMLineIndex: s.mline ?? 0 };
      if (this.pc?.remoteDescription) this.pc.addIceCandidate(c).catch(() => {}); else if (this.waiting.length < 200) this.waiting.push(c);
    }
  }

  async onOffer(s) {
    if (!s.sdp || s.v < 1 || s.min > 1) { this.outdated = true; return; }
    this.outdated = this.stopped = false;
    if (s.re === this.offer && this.answer) return this.send('answer', { sdp: this.answer, re: s.re });
    if (!(s.re > this.offer)) return;
    this.offer = s.re;
    this.answer = null;
    this.peer = s.sid;
    const pc = this.pc ??= this.connection();
    const current = () => this.pc === pc && this.offer === s.re;
    await pc.setRemoteDescription({ type: 'offer', sdp: s.sdp });
    if (!current()) return;
    this.waiting.splice(0).forEach(c => pc.addIceCandidate(c).catch(() => {}));
    await pc.setLocalDescription(await pc.createAnswer());
    if (!current()) return;
    this.answer = pc.localDescription.sdp;
    this.send('answer', { sdp: this.answer, re: s.re });
  }

  connection() {
    const pc = new RTCPeerConnection({ iceServers: this.servers, bundlePolicy: 'max-bundle' });
    const stream = new MediaStream();
    this.video.srcObject = stream;
    pc.ontrack = e => { stream.addTrack(e.track); this.video.play().catch(() => {}); };
    pc.onicecandidate = e => {
      // Browsers hide the own address behind a name that phones cannot look up. The phone finds it out by itself.
      if (e.candidate?.candidate && !/ [^ ]+\.local /.test(e.candidate.candidate) && this.pc === pc)
        this.send('cand', { cand: e.candidate.candidate, mid: e.candidate.sdpMid, mline: e.candidate.sdpMLineIndex });
    };
    pc.onconnectionstatechange = () => {
      if (this.pc !== pc) return;
      this.connected = pc.connectionState === 'connected';
      if (this.connected) this.framesAt = Date.now();
      if (pc.connectionState === 'failed') this.restart();
    };
    const live = this.live = pc.createDataChannel('live', { negotiated: true, id: 0, ordered: false, maxRetransmits: 0 });
    const ctl = this.ctl = pc.createDataChannel('ctl', { negotiated: true, id: 1 });
    pc.createDataChannel('file', { negotiated: true, id: 2 });
    live.onclose = () => { if (this.pc === pc) this.restart(); }; // the baby phone has started its audio again
    live.onmessage = e => {
      const m = parseObject(e.data);
      if (!m) return;
      this.heardAt = Date.now();
      if (m.k === 'hb') this.state = m;
      if (m.k === 'lvl' && typeof m.db === 'number') this.level = m.db;
    };
    ctl.onopen = () => ctl.send(JSON.stringify({ k: 'want', want: { video: true } }));
    ctl.onmessage = e => {
      const m = parseObject(e.data);
      if (!m || m.k !== 'caps') return;
      this.allowed = m.videoAllowed === true;
      if (m.name && m.name !== this.pair.name) {
        this.pair.name = String(m.name).slice(0, 40);
        this.card.querySelector('h2').textContent = this.pair.name;
        store('readwrite', s => s.put(this.pair));
      }
    };
    this.heardAt = Date.now();
    return pc;
  }

  async tick() {
    const now = Date.now();
    if (this.pc) {
      if (this.live.readyState === 'open' && now - this.beat >= 2000) {
        this.beat = now;
        this.live.send(JSON.stringify({ k: 'hb', n: Math.floor(now / 1000) % 1000000 }));
      }
      if (now - this.heardAt > (this.connected ? 10000 : 25000)) this.restart();
    }
    if (!this.pc && this.online && now - this.askedAt > 3000) this.hello();
    const pc = this.pc;
    if (pc) for (const r of (await pc.getStats()).values()) if (r.type === 'inbound-rtp' && r.kind === 'video' && r.framesDecoded > this.frames) {
      this.frames = r.framesDecoded;
      this.framesAt = now;
    }
    this.write(now);
  }

  write(now) {
    const s = this.state, silent = this.connected ? now - this.heardAt : Infinity;
    const [text, bad] = this.replaced ? [t('This baby phone is open in another window.', 'Dieses Babyhandy ist in einem anderen Fenster geöffnet.')]
      : this.outdated ? [t('The app on the baby phone needs an update.', 'Die App auf dem Babyhandy braucht ein Update.'), true]
      : this.stopped && !this.connected ? [t('The baby phone has been stopped.', 'Das Babyhandy wurde angehalten.')]
      : relayKeyRejected && silent > 5000 ? [t('The server does not accept the relay key.', 'Der Server akzeptiert den Relay-Schlüssel nicht.'), true]
      : silent > 5000 ? [t('No connection to the baby phone', 'Keine Verbindung zum Babyhandy'), true]
      : s.mic && s.mic !== 'ok' ? [t('The baby phone hears nothing: its microphone does not work.', 'Das Babyhandy hört nichts: Sein Mikrofon funktioniert nicht.'), true]
      : this.allowed === false ? [t('The baby phone allows no picture. The sound works.', 'Das Babyhandy erlaubt kein Bild. Der Ton geht.')]
      : s.lim === 0 ? [t('The relay carries only sound at the moment.', 'Das Relay überträgt gerade nur Ton.')]
      : !this.frames ? [t('The picture is coming …', 'Das Bild kommt gleich …')]
      : now - this.framesAt > 5000 ? [t('The picture stands still. The sound goes on.', 'Das Bild steht still. Der Ton läuft weiter.')] : [''];
    if (this.message.textContent !== text) this.message.textContent = text;
    this.message.className = bad ? 'bad' : '';
    this.card.dataset.state = silent > 5000 ? 'off' : this.frames && !text ? 'watching' : 'connected';
    this.bar.style.width = (silent > 5000 ? 0 : Math.max(0, Math.min(100, (this.level + 70) / 60 * 100))) + '%';
    this.info.textContent = silent > 5000 || s.bat == null ? '' : `🔋 ${s.bat} %${s.chg ? ' ⚡' : ''}`;
  }
}

let watches = [];

async function show() {
  watches.forEach(w => w.close());
  watches = [];
  const pairs = await store('readonly', s => s.getAll());
  const add = element('button', { textContent: pairs.length && pairing === null ? t('Add another', 'Weiteres hinzufügen') : t('Back', 'Zurück'), onclick: async () => {
    if (pairing) { stopPairing(); return show(); }
    watches.forEach(w => w.close());
    watches = [];
    await pair();
    add.textContent = t('Back', 'Zurück');
  } });
  const keyButton = element('button', {
    textContent: t('Relay key', 'Relay-Schlüssel') + (relayKey() ? ' ✓' : ''),
    onclick: () => {
      const next = prompt(t('Relay key from the owner of the server (leave empty for none):',
        'Relay-Schlüssel vom Betreiber des Servers (leer lassen für keinen):'), relayKey());
      if (next === null) return;
      const clean = next.trim();
      if (clean && clean.length < 16) {
        alert(t('The relay key needs at least 16 characters.', 'Der Relay-Schlüssel braucht mindestens 16 Zeichen.'));
        return;
      }
      setRelayKey(clean);
      relayKeyRejected = false;
      if (pairing) pair(); else show();
    },
  });
  document.getElementById('actions').replaceChildren(keyButton, ...(pairs.length ? [add] : []));
  document.getElementById('hint').textContent = t('This page is only for watching. It never rings, and it does not notice if this device goes to sleep. The alarm is on the parent phone.',
    'Diese Seite ist nur zum Zusehen. Sie klingelt nie und merkt nicht, wenn dieses Gerät einschläft. Den Alarm gibt es auf dem Elternhandy.');
  if (!pairs.length) return pair();
  watches = pairs.map(p => new Watch(p));
  main.replaceChildren(...watches.map(w => w.card));
  awake();
}

/** Keeps the screen on while the page is visible. */
let lock = null;
async function awake() {
  if (document.visibilityState !== 'visible' || !watches.length || lock && !lock.released) return;
  try { lock = await navigator.wakeLock?.request('screen'); } catch { /* not allowed, for example with a low battery */ }
}
document.addEventListener('visibilitychange', awake);

document.documentElement.lang = german ? 'de' : 'en';
if (!globalThis.crypto?.subtle || !globalThis.RTCPeerConnection || !globalThis.indexedDB)
  main.replaceChildren(element('section', { className: 'card' }, t('This browser is too old, or the page was not opened with https.', 'Dieser Browser ist zu alt, oder die Seite wurde nicht mit https geöffnet.')));
else show().catch(e => main.replaceChildren(element('section', { className: 'card' }, String(e))));
