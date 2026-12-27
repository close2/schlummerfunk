<p align="center">
  <img src="assets/icon.svg" width="84" height="84" alt="schlummerfunk icon">
</p>

<h1 align="center">schlummerfunk</h1>

<p align="center">
  <strong>Turn two phones into a private, reliable baby monitor.</strong><br>
  No account. No subscription. No cloud recordings. Works on your home Wi-Fi — even without internet.
</p>

<p align="center">
  <a href="docs/MANUAL.md"><strong>User Manual</strong></a> &nbsp;·&nbsp;
  <a href="docs/ALGORITHMS.md"><strong>How It Works (Algorithms)</strong></a> &nbsp;·&nbsp;
  <a href="docs/PRIVACY.md"><strong>Privacy</strong></a> &nbsp;·&nbsp;
  <a href="DEPLOY.md"><strong>Self-Hosting</strong></a> &nbsp;·&nbsp;
  <a href="https://github.com/close2/schlummerfunk/releases/latest"><strong>Download</strong></a>
</p>

<p align="center">
  <img src="docs/screenshots/hero.png" alt="schlummerfunk on the baby phone, parent phone, and soothing controls" width="100%">
</p>

> **Not a medical device.** schlummerfunk does not monitor breathing or health and does not replace adult supervision. Always keep phones and charging cables out of your child's reach.
>
> **Status:** Early development. Built for **Android 10 or newer** first. The [**iPhone app**](ios/README.md) is written and compiles, but has not been tested on a real iPhone yet. Until version 1.0, test it while an adult is nearby ([overnight test checklist](docs/TESTING.md)).

---

## Why schlummerfunk?

Most baby monitor apps require an account, push your baby's room through someone else's cloud, charge monthly fees, or silently stop working in the middle of the night when your phone goes to sleep.

**schlummerfunk** is free, open source, and built around one simple rule: **you should always know it is working — and immediately be told if anything breaks.**

---

## What It Can Do

### Works on Your Wi-Fi — and on the Go
- **Local first:** On your home Wi-Fi or a phone hotspot, the two phones talk directly to each other without needing any internet connection at all.
- **Works over mobile data too:** Stepping into the garden or popping out to the neighbours? schlummerfunk switches smoothly to mobile data and automatically picks the best path available.
- **Built-in emergency backup:** Even on strict hotel, guest, or company Wi-Fi networks that block normal direct connections, sound still gets through on a backup path so you keep hearing your baby.

### Tells You When Something Breaks
- **Never fails silently:** If the connection drops, the microphone stops working, or the baby phone overheats, the parent phone plays a **rising alarm** that starts gently and gets louder over 30 seconds — loud enough to wake you without startling the whole house.
- **Tells you *what* went wrong:** Instead of a vague error, it tells you whether *your* phone lost Wi-Fi/mobile data, the *baby phone* stopped answering, or only the sound isn't getting through.
- **Gentle chimes for smaller things:** Low battery, an unplugged charger, muted volume, or accidentally connected Bluetooth headphones only give a soft chime and a clear hint on screen.
- **Recovers from crashes:** If Android closes the parent app in the background, a built-in watchdog restarts it automatically or chimes to wake you.

### Private by Design
- **No accounts, no ads, no analytics, no cloud storage.** Sound and video go straight from phone to phone, encrypted end-to-end, and are never recorded or stored anywhere.
- **Simple, safe pairing:** Scan a QR code and confirm a **6-digit number** shown on both phones. You can pair up to **4 parent phones** (and monitor multiple babies from one parent phone).
- **Always visible:** The baby phone always clearly displays who is currently listening, watching, or speaking.

<p align="center">
  <img src="docs/screenshots/pairing.png" alt="QR code pairing with 6-digit confirmation and baby phone showing active listeners" width="84%">
</p>

### Calm Nights for Baby and Parents
- **Always dark interface:** Designed for dark bedrooms, with a glowing gauge you can read across the room at a glance (green = connected, yellow = weak/connecting, red = lost).
- **Quiet timer & sound log:** See at a glance how long your baby has been quiet (e.g. *Quiet for 1 h 14*) and what was heard (*Crying*, *Voice*, *Cough*, *Dog*, *Traffic*…).
- **Smart noise filter (optional):** Ignore barking dogs, passing traffic, or rain outside — while never ignoring crying, voices, coughing, or alarms. Runs 100% on the baby phone itself; no audio ever leaves your home for analysis.
- **Pause alerts until the baby sleeps:** Just put your baby down? One tap pauses noise alerts until the room has been quiet for 5 minutes (or 45 minutes at most), so you never forget to turn alerts back on.
- **Two-way talk:** Press and hold **Hold to talk** to soothe your child with your voice from another room.
- **Soothing sounds & music:** Play built-in **White noise**, **Rain**, or **Deep hum**, send your own **MP3 lullabies** from the parent phone, or remotely play/pause/skip Spotify, Audible, or YouTube Music on the baby phone. Even while soothing sounds play, schlummerfunk still hears your baby crying over them.
- **Live video & motion alerts:** Turn on the camera anytime (front or back), toggle the torch, switch on **Brighter in the dark** for dim rooms, or enable **Alert on movement**. If the video ever freezes for more than 5 seconds, the screen covers it with a warning so a frozen picture never looks like a sleeping baby.
- **Dim red night light & OLED night screen:** Turn the baby phone's screen into a soft red night light from your parent phone. The black **Night screen** keeps both phones awake reliably overnight and shifts slowly to prevent screen burn-in — and can gently brighten on the parent phone when your baby makes a sound.
- **Silences the baby phone automatically:** On Android, schlummerfunk activates its own strict "Do Not Disturb" profile while monitoring so incoming calls, messages, or even VIPs won't wake your child — and warns both phones if an alarm clock is still set.

<p align="center">
  <img src="docs/screenshots/night-mode.png" alt="Check before the night checklist and OLED night screen" width="84%">
</p>

### Watch on a Computer, Tablet, or TV
Open the watch page in any modern browser, scan its QR code with the baby phone, and keep an eye on your baby on a laptop, tablet, or smart TV while your parent phone keeps watch beside you. Browsers are strictly **view-only** — they cannot change settings or talk to the baby, and the real alarms always stay on your parent phone.

<p align="center">
  <img src="docs/screenshots/watch-browser.png" alt="Watching the baby monitor in a computer or TV browser" width="92%">
</p>

### Call or Message Backup Contacts (Grandma, Babysitter, or Yourself)
If nobody silences an alarm on the parent phone after a few minutes — or if the baby phone hears crying while no parent phone is connected — schlummerfunk can automatically reach out to someone you choose:
- **Phone call** (starts on loudspeaker so you hear the room right away, while keeping the baby phone's own speaker ultra-quiet so your child isn't woken)
- **SMS**, **Telegram**, **Matrix**, **ntfy**, **WhatsApp**, or **Signal** (self-hosted)
- Add up to 5 people: if the first person doesn't react, the next attempt moves on to the next person.

### Fits Into Your Smart Home
Connect **Home Assistant** (automatic MQTT discovery — zero manual YAML needed) or any **webhook** to trigger gentle bedroom lights or automations when your baby wakes up, moves, or needs attention. It is strictly **one-way** (read-only), so a smart-home glitch can never interfere with monitoring.

---

## Quick Start (3 Minutes)

1. **Install the app** on two phones (Android 10+): download the latest APK from [**Releases**](https://github.com/close2/schlummerfunk/releases/latest).
2. **Choose roles & pair:**
   - On the phone staying with your child, choose **Baby phone** → **Add a parent phone**.
   - On your own phone, choose **Parent phone** → **Add a baby phone** and scan the QR code.
   - Check that both phones display the **same 6-digit number** and tap **Allow**.
3. **Run *Check before the night* & Start:**
   - Open **Night check** on both phones and tap **Fix** next to any warning (especially battery optimisation and Do Not Disturb).
   - Tap **Test the alarm** on the parent phone, then press **Start monitoring** on both phones.

For full instructions, tips for Samsung phones, soothing sounds, browser viewing, backup calls, and troubleshooting, read the **[User Manual](docs/MANUAL.md)**.

---

## Documentation

| Guide | Audience | What's inside |
|---|---|---|
| [**User Manual**](docs/MANUAL.md) | Parents & everyday users | Complete step-by-step guide for setup, everyday controls, alarms, TV/browser viewing, backup calls, smart home, and troubleshooting |
| [**How It Works: Algorithms**](docs/ALGORITHMS.md) | Developers & technical readers | Deep dive into cryptography, multi-path signaling, emergency audio fallback & IMA ADPCM, noise gating, YAMNet filtering, motion detection, watchdog reliability, and relay traffic shaping |
| [**Privacy**](docs/PRIVACY.md) | Everyone | Plain-English breakdown of what stays on your phones and what a server or third party can (and cannot) see |
| [**Wire Protocol**](protocol/PROTOCOL.md) | Developers | Formal specification of keys, encrypted envelopes, signaling, emergency path, data channels, and QR pairing (+ [`vectors.json`](protocol/vectors.json)) |
| [**Self-Hosting (Own Server)**](DEPLOY.md) | Self-hosters | Deploying the single static Go binary (`server/`) with STUN, `/watch`, and optional open or keyed TURN relay |
| [**Self-Hosting (Cloudflare)**](cloudflare/README.md) | Self-hosters | Running signaling, `/watch`, and optional TURN relay on Cloudflare Workers & Durable Objects with zero server maintenance |
| [**iPhone App**](ios/README.md) | iOS users & testers | Build instructions, TestFlight setup, iOS platform differences, and hardware test checklist |
| [**Testing a Night**](docs/TESTING.md) | Early adopters & testers | Structured 20-minute functional tests and 10-hour overnight reliability checklist |
| [**Design & Plan**](docs/PLAN.md) | Contributors | Guiding principles, architecture overview, and roadmap |

---

## Repository & Building from Source

| Path | Contents |
|---|---|
| [`android/`](android) | Android app (Kotlin, Jetpack Compose, WebRTC, YAMNet TFLite, no Google Play Services) |
| [`ios/`](ios) | iPhone app (Swift, SwiftUI, WebRTC, shared wire protocol & strings) |
| [`server/`](server) | Signaling, STUN, browser `/watch` page, and optional internal TURN relay (Go) — runs the default server |
| [`cloudflare/`](cloudflare) | Optional Cloudflare Worker + Durable Object alternative to `server/` |
| [`protocol/`](protocol) | Wire protocol specification and cross-platform cryptographic test vectors |
| [`tools/testphone/`](tools/testphone) | Browser-based test phone for trying an app with only a single phone |

```sh
cd server      && go test ./... && go build -o schlummerfunk-server .
cd cloudflare  && npm ci --ignore-scripts && npm test      # needs Node.js 22.19+
cd android     && ./gradlew test assembleDebug              # needs JDK 21 and Android SDK
cd ios/Protocol && swift test                               # iPhone app itself needs a Mac (see ios/README.md)
```

## License

[Apache-2.0](LICENSE) · Third-party notices: [THIRD_PARTY.md](THIRD_PARTY.md)
