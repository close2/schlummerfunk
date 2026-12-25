// Tests the page for browsers in Chromium against the real server. A second page plays the baby phone.
// go build -o /tmp/sf . && node --experimental-websocket testdata/watch.mjs /tmp/sf [screenshot directory]
// With a baby phone elsewhere: watch.mjs http://127.0.0.1:8080 <screenshot directory>, which writes the code to code.txt there.
import { spawn } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import assert from 'node:assert/strict';
import { open, pairKeys } from '../watch/crypto.js';

const [server, pictures] = process.argv.slice(2);
const elsewhere = server.startsWith('http');
const port = 18080, origin = elsewhere ? server : `http://127.0.0.1:${port}`;
const profile = mkdtempSync(join(tmpdir(), 'sf-watch-'));
const wait = ms => new Promise(r => setTimeout(r, ms));

// The derivations are the ones of the app.
const vectors = JSON.parse(readFileSync(new URL('../../protocol/vectors.json', import.meta.url)));
const keys = await pairKeys(Buffer.from(vectors.pairKey, 'base64'));
assert.equal(keys.topic, vectors.serverTopic);
assert.deepEqual(await open(keys, vectors.envelope.sealed), JSON.parse(vectors.envelope.plaintext));
assert.equal(await open(keys, vectors.envelope.sealed.replace('V7', 'V8')), null);

const env = { ...process.env, SF_LISTEN: `127.0.0.1:${port}`, SF_METRICS_LISTEN: '' };
const children = elsewhere ? [] : [spawn(server, { env, stdio: 'inherit' })];
children.push(spawn(process.env.CHROMIUM || 'chromium', ['--headless=new', '--no-sandbox', '--disable-gpu', `--user-data-dir=${profile}`, '--remote-debugging-port=18081', '--lang=en',
  '--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream', '--disable-features=WebRtcHideLocalIpsWithMdns', '--window-size=1100,1000', 'about:blank'], { stdio: 'ignore' }));

/** One page of the browser. */
async function page(url) {
  const target = await (await fetch(`http://127.0.0.1:18081/json/new?${encodeURIComponent(url)}`, { method: 'PUT' })).json();
  const ws = new WebSocket(target.webSocketDebuggerUrl), waiting = new Map();
  await new Promise(r => { ws.onopen = r; });
  let id = 0;
  const p = { errors: [] };
  ws.onmessage = e => {
    const m = JSON.parse(e.data);
    if (m.id) { waiting.get(m.id)(m); waiting.delete(m.id); }
    if (m.method === 'Runtime.exceptionThrown') p.errors.push(m.params.exceptionDetails.exception?.description ?? m.params.exceptionDetails.text);
    if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error') p.errors.push(m.params.entry.text);
    if (m.method === 'Page.javascriptDialogOpening') p.call('Page.handleJavaScriptDialog', { accept: true });
  };
  p.call = (method, params = {}) => new Promise(r => { waiting.set(++id, r); ws.send(JSON.stringify({ id, method, params })); });
  p.run = async expression => {
    const { result } = await p.call('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true, userGesture: true });
    if (result.exceptionDetails) throw new Error(result.exceptionDetails.exception?.description ?? result.exceptionDetails.text);
    return result.result.value;
  };
  p.until = async (what, expression, seconds = 15) => {
    for (let i = 0; i < seconds * 5; i++) { if (await p.run(expression).catch(() => false)) return console.log('ok:', what); await wait(200); }
    throw new Error(`${what}\npage: ${await p.run('document.body.innerText')}\nerrors: ${p.errors.join('\n')}`);
  };
  p.picture = async name => {
    if (pictures) writeFileSync(join(pictures, name + '.png'), Buffer.from((await p.call('Page.captureScreenshot')).result.data, 'base64'));
  };
  await p.call('Page.enable');
  await p.call('Runtime.enable');
  await p.call('Log.enable');
  return p;
}

/** Runs in the second page: what the baby phone does. */
async function baby(code) {
  const c = await import('/watch/crypto.js');
  const s = crypto.subtle, utf8 = new TextEncoder();
  const invite = JSON.parse(atob(code.split('d=')[1].replaceAll('-', '+').replaceAll('_', '/')));
  const bytes = x => c.fromBase64(x.replaceAll('-', '+').replaceAll('_', '/'));
  // The other direction than in the page.
  const derive = async key => {
    const base = await s.importKey('raw', key, 'HKDF', false, ['deriveKey']);
    const aes = (info, use) => s.deriveKey({ name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(0), info: utf8.encode(info) }, base, { name: 'AES-GCM', length: 256 }, false, [use]);
    return { topic: (await c.pairKeys(key)).topic, toBaby: await aes('sf1 baby-to-parent', 'encrypt'), fromBaby: await aes('sf1 parent-to-baby', 'decrypt') };
  };
  const line = (keys, on) => {
    const ws = new WebSocket(location.origin.replace('http', 'ws') + '/v1/ws');
    const send = async signal => ws.send(JSON.stringify({ t: 'msg', topic: keys.topic, data: await c.seal(keys, { v: 1, min: 1, ...signal }) }));
    ws.onmessage = async e => {
      const m = JSON.parse(e.data);
      if (m.t === 'welcome') ws.send(JSON.stringify({ t: 'join', topic: keys.topic, role: 'baby' }));
      if (m.t === 'msg') { const signal = await c.open(keys, m.data); if (signal) on(signal, send); }
    };
    return ws;
  };
  const b = globalThis.baby = { hidden: 0, sessions: 0, wants: null };
  const own = await c.exchange();
  const media = b.media = await navigator.mediaDevices.getUserMedia({ audio: true, video: { width: 640, height: 480 } });
  const run = keys => b.ws = line(keys, async (m, send) => {
    if (m.k === 'hello' && m.sid !== b.peer) {
      b.peer = m.sid;
      b.sessions++;
      b.pc?.close();
      const sid = c.hex(c.random(8)), pc = b.pc = new RTCPeerConnection();
      let n = 0;
      const reply = x => send({ ...x, sid, n: ++n, to: m.sid });
      for (const t of media.getTracks()) { const sender = pc.addTrack(t, media); if (t.kind === 'video') b.video = sender; }
      const live = b.live = pc.createDataChannel('live', { negotiated: true, id: 0, ordered: false, maxRetransmits: 0 });
      const ctl = pc.createDataChannel('ctl', { negotiated: true, id: 1 });
      live.onmessage = e => { b.heard = JSON.parse(e.data); };
      ctl.onmessage = e => { b.wants = JSON.parse(e.data); };
      ctl.onopen = () => ctl.send(JSON.stringify({ k: 'caps', videoAllowed: true, name: 'Mia' }));
      clearInterval(b.timer);
      b.timer = setInterval(() => {
        if (live.readyState !== 'open' || b.silent) return;
        live.send(JSON.stringify({ k: 'hb', n: 1, bat: 81, chg: true, mic: 'ok' }));
        live.send(JSON.stringify({ k: 'lvl', db: -30 }));
      }, 500);
      pc.onicecandidate = e => {
        if (!e.candidate?.candidate) return;
        if (e.candidate.candidate.includes('.local ')) b.hidden++;
        reply({ k: 'cand', cand: e.candidate.candidate, mid: e.candidate.sdpMid, mline: e.candidate.sdpMLineIndex });
      };
      await pc.setLocalDescription(await pc.createOffer());
      reply({ k: 'offer', sdp: pc.localDescription.sdp, re: 1 });
    }
    if (m.k === 'answer' && b.pc.signalingState === 'have-local-offer') await b.pc.setRemoteDescription({ type: 'answer', sdp: m.sdp });
    if (m.k === 'cand') b.pc.addIceCandidate({ candidate: m.cand, sdpMid: m.mid, sdpMLineIndex: m.mline }).catch(() => {});
    if (m.k === 'bye') b.bye = true;
  });
  b.run = () => run(b.keys);
  line(await derive(bytes(invite.s)), async (m, send) => {
    if (m.k !== 'pair-req' || b.keys) return;
    if (c.base64url(await s.digest('SHA-256', utf8.encode(m.pub))) !== invite.pk) throw new Error('not the browser of the code');
    b.keys = await derive(await own.pairKey(m.pub, bytes(invite.s)));
    b.run();
    send({ k: 'pair-ok', sid: '00', n: 1, to: m.sid, name: 'Baby', pub: own.pub });
  });
}

let failed = 1;
try {
  for (let i = 0; ; i++) {
    try { await fetch('http://127.0.0.1:18081/json/version'); await fetch(origin + '/healthz'); break; } catch (e) { if (i > 50) throw e; await wait(200); }
  }
  const viewer = await page(origin + '/watch');
  await viewer.until('shows a code', `!!document.querySelector('canvas')?.dataset.code`);
  await viewer.picture('watch-code');
  const state = s => `document.querySelector('.card').dataset.state === '${s}'`;
  if (elsewhere) {
    writeFileSync(join(pictures, 'code.txt'), await viewer.run(`document.querySelector('canvas').dataset.code`));
    await viewer.until('the baby phone is there, with a picture', state('watching'), 300);
    await viewer.until('its name', `/Mia/.test(document.body.innerText)`);
    await viewer.until('sound level', `document.querySelector('.level i').style.width !== '0%'`);
    await wait(3000);
    await viewer.picture('watch-picture');
    assert.equal(await viewer.run(state('watching')), true);
    assert.deepEqual(viewer.errors, []);
  } else {
  const phone = await page(origin + '/watch/style.css');
  await wait(500);
  await phone.run(`(${baby})(${JSON.stringify(await viewer.run(`document.querySelector('canvas').dataset.code`))})`);
  await viewer.until('paired, with a picture', state('watching'), 25);
  await viewer.until('name and battery', `/Mia/.test(document.body.innerText) && /81 %/.test(document.body.innerText)`);
  await viewer.until('sound level', `document.querySelector('.level i').style.width !== '0%'`);
  await phone.until('asks for the picture only', `baby.wants?.k === 'want' && baby.wants.want.video && Object.keys(baby.wants.want).length === 1 && baby.heard.k === 'hb'`);
  await viewer.run(`document.querySelector('.card .main').click()`);
  await viewer.until('sound after a click', `!document.querySelector('video').muted && !document.querySelector('video').paused`);
  await viewer.picture('watch-picture');
  await phone.run(`baby.video.replaceTrack(null)`);
  await viewer.until('a picture that stands still is covered', `/stands still/.test(document.querySelector('.screen p').innerText)`);
  await phone.run(`baby.video.replaceTrack(baby.media.getVideoTracks()[0])`);
  await viewer.until('and comes back', state('watching'));
  await phone.run(`baby.silent = true`);
  await viewer.until('no heartbeat is noticed', state('off'));
  await viewer.picture('watch-off');
  await phone.until('and answered with a new session', `baby.sessions >= 2`, 25);
  await phone.run(`baby.silent = false`);
  await viewer.until('that works', state('watching'));
  await viewer.call('Page.reload');
  await wait(1000);
  await viewer.until('remembered after loading the page again', state('watching'), 25);
  await viewer.run(`[...document.querySelectorAll('.card button')].at(-1).click()`);
  await viewer.until('removed', `!!document.querySelector('canvas')?.dataset.code`);
  assert.deepEqual(viewer.errors, []);
  }
  failed = 0;
} catch (e) {
  console.error('FAILED:', e.message);
} finally {
  children.forEach(c => c.kill());
  await wait(500);
  rmSync(profile, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
}
process.exit(failed);
