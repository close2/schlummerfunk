// Lets the page play both phones against each other, through a real server on this computer.
// It checks the page, not the apps.
//
//   (cd server && go build -o /tmp/sfserver .)
//   npm install --no-save puppeteer-core
//   SF_SERVER=/tmp/sfserver CHROME=/usr/bin/chromium node tools/testphone/selftest.js
const puppeteer = require('puppeteer-core'), path = require('path'), { spawn } = require('child_process');
const sleep = ms => new Promise(r => setTimeout(r, ms));
(async () => {
  const srv = spawn(process.env.SF_SERVER || 'schlummerfunk-server', [], { env: { ...process.env, SF_LISTEN: '127.0.0.1:18080', SF_STUN_LISTEN: '127.0.0.1:13478',
    SF_PUBLIC_HOST: '127.0.0.1', SF_STUN_PUBLIC_PORT: '13478' }, stdio: 'ignore' });
  const helper = spawn('python3', [path.join(__dirname, 'testphone.py'), '--port', '18081', '--no-browser'], { stdio: 'ignore' });
  await sleep(700);
  const browser = await puppeteer.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium', headless: true, args: ['--no-sandbox', '--use-fake-ui-for-media-stream',
    '--use-fake-device-for-media-stream', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns',
    '--disable-background-timer-throttling', '--disable-renderer-backgrounding', '--disable-backgrounding-occluded-windows'] });
  let failed = 0;
  const check = (name, ok, detail = '') => { console.log(ok ? 'ok  ' : 'FAIL', name, detail); if (!ok) failed++; };
  try {
    const open = async hash => {
      const ctx = await browser.createBrowserContext(), p = await ctx.newPage();
      p.on('pageerror', e => { console.log('PAGE ERROR', hash, e.message); failed++; });
      await p.goto('http://localhost:18081/' + hash);
      await p.waitForFunction(() => document.getElementById('helper').dataset.on === 'true');
      await p.$eval('#server', e => { e.value = 'ws://127.0.0.1:18080'; e.onchange(); });
      return p;
    };
    const text = (p, sel) => p.$eval(sel, e => e.value ?? e.textContent);
    const until = async (name, f, ms = 20000) => {
      const end = Date.now() + ms;
      while (Date.now() < end) { try { const v = await f(); if (v) return check(name, true, typeof v === 'string' ? v : ''); } catch {} await sleep(200); }
      check(name, false);
    };
    const B = await open('#baby'), P = await open('#parent');
    await until('self check baby', () => B.$eval('#selfcheck', e => e.dataset.ok === 'true'));
    await until('self check parent', () => P.$eval('#selfcheck', e => e.dataset.ok === 'true'));

    // Pairing
    await B.click('#baby-start');
    await B.click('#invite-new');
    await until('invite shown', async () => (await text(B, '#invite-text')).startsWith('schlummerfunk://pair?d='));
    const code = await text(B, '#invite-text');
    console.log('     invite length', code.length, 'QR', await B.$eval('#qr', c => c.width));
    await P.$eval('#join-text', (e, v) => { e.value = v; }, code);
    await P.click('#join');
    await until('baby asks to confirm', () => B.$eval('#confirm', e => !e.hidden));
    const a = await text(B, '#confirm-code'), b = await text(P, '#join-code');
    check('same digits on both', /^\d{3} \d{3}$/.test(a) && a === b, a + ' / ' + b);
    check('name of the parent shown', (await text(B, '#confirm-name')) === 'Test parent');
    if (failed) throw new Error('pairing failed');
    await B.click('#confirm-yes');
    await until('parent has the pair', () => P.$('#parent-pairs button[data-action="Listen"]'));
    await until('baby has the pair', () => B.$('#baby-pairs button[data-action="Forget"]'));

    // Monitoring
    await P.click('#parent-pairs button[data-action="Listen"]');
    await until('connected', () => P.$eval('#l-state', e => e.dataset.state === 'connected'));
    await until('sound packets arrive', async () => +(await text(P, '#l-packets')) > 20 && text(P, '#l-packets'));
    console.log('     route:', await text(P, '#l-route'), '| heartbeat:', await text(P, '#l-hb'));
    console.log('     caps:', await text(P, '#l-caps'), '| quiet level:', await text(P, '#l-db'));
    await B.select('#source', 'cry');
    await until('crying is loud on the parent side', async () => parseInt(await text(P, '#l-db')) > -35 && text(P, '#l-db'));
    await B.select('#source', 'silence');
    await until('silence again', async () => parseInt(await text(P, '#l-db')) < -60 && text(P, '#l-db'));
    await B.select('#snd', 'dog'); await B.click('#oth');
    await until('kind of sound', async () => (await text(P, '#l-snd')).includes('dog (not the baby)'));
    await B.$eval('#bat', e => { e.value = 7; }); await B.click('#chg'); await B.select('#mic', 'dead');
    await until('battery and microphone reported', async () => { const h = await text(P, '#l-hb'); return h.includes('battery 7%') && !h.includes('charging') && h.includes('microphone dead') && h; });
    await P.click('#w-video');
    await until('picture arrives', () => P.$eval('#l-video', v => v.videoWidth > 0 && v.videoWidth + 'x' + v.videoHeight));
    await until('baby knows the wish', async () => (await text(B, '#baby-sessions')).includes('"video":true'));
    await B.click('#motion');
    await until('motion event', async () => (await text(P, '#l-event')).startsWith('motion'));
    await P.$eval('#talk', e => e.onpointerdown());
    await until('talk reaches the baby', async () => (await text(B, '#baby-sessions')).includes('TALKING'));
    await until('baby receives the voice', () => B.evaluate(async () => { let n = 0; (await baby.sessions()[0].pc.getStats()).forEach(s => { if (s.type === 'inbound-rtp' && s.kind === 'audio') n = s.packetsReceived; }); return n > 10; }));
    await P.$eval('#talk', e => e.onpointerup());
    await until('talk ends', async () => !(await text(B, '#baby-sessions')).includes('TALKING'));
    await P.click('#s-on');
    await until('sound wish', async () => (await text(B, '#baby-sessions')).includes('sound: white'));
    await P.click('#n-on'); await B.click('#vis');
    await until('night light', async () => (await text(P, '#l-hb')).includes('night light 30% (cannot be seen)'));
    await P.click('#n-off');
    await until('night light off', async () => !(await text(P, '#l-hb')).includes('night light'));
    await until('baby counts heartbeats', async () => /heartbeats received: [1-9]/.test(await text(B, '#baby-sessions')));

    // Repair
    await P.click('#l-repair');
    await until('repair asked', async () => (await text(B, '#log')).includes('asks for a repair'));
    await sleep(3000);
    check('still connected after the repair', await P.$eval('#l-state', e => e.dataset.state === 'connected'));

    // Freeze
    await B.click('#freeze');
    await until('parent notices the silence', () => P.$eval('#l-state', e => e.dataset.state === 'repairing'), 12000);
    await B.click('#freeze');
    await until('connected again', () => P.$eval('#l-state', e => e.dataset.state === 'connected'), 30000);

    // Stop on purpose, start again
    await B.click('#baby-stop');
    await until('parent hears the goodbye', async () => (await text(P, '#l-state')).includes('stopped on purpose'));
    await B.click('#baby-start');
    await until('connected after restart', () => P.$eval('#l-state', e => e.dataset.state === 'connected'), 40000);

    // Vanish
    await B.click('#baby-crash');
    await until('parent searches again', () => P.$eval('#l-state', e => e.dataset.state === 'searching'), 30000);
    await B.click('#baby-start');
    await until('connected after the crash', () => P.$eval('#l-state', e => e.dataset.state === 'connected'), 40000);

    // Parent vanishes: new parent session replaces the old one
    await P.click('#l-new');
    await until('new session connects', () => P.$eval('#l-state', e => e.dataset.state === 'connected'), 40000);
    if (failed) { console.log('--- baby log\n' + await text(B, '#log')); console.log('--- parent log\n' + await text(P, '#log')); }
  } finally { await browser.close(); helper.kill(); srv.kill(); }
  console.log(failed ? `${failed} FAILED` : 'ALL OK');
  process.exit(failed ? 1 : 0);
})();
