# schlummerfunk User Manual

Welcome to **schlummerfunk** — a private, open source baby monitor that runs on two (or more) phones you already own.

> **Important safety note:** schlummerfunk is **not a medical device**. It does not monitor breathing or health and does not replace adult supervision. Always keep phones and charging cables safely out of your child's reach.
>
> **Current status:** Built for **Android 10 or newer**. The [iPhone app](../ios/README.md) is written and compiles, but has not yet been tested on real hardware. Until version 1.0, always test the app while an adult is near the child (see [Testing a night](TESTING.md)).

---

## Table of Contents

1. [Getting Started & Installation](#1-getting-started--installation)
2. [Choosing Roles & Pairing Phones](#2-choosing-roles--pairing-phones)
3. [Check Before the Night](#3-check-before-the-night)
4. [Everyday Use: Parent Phone](#4-everyday-use-parent-phone)
5. [Everyday Use: Baby Phone](#5-everyday-use-baby-phone)
6. [Alarms & Warnings Explained](#6-alarms--warnings-explained)
7. [Watching on a Computer, Tablet, or TV](#7-watching-on-a-computer-tablet-or-tv)
8. [Calling or Messaging Somebody Else (Backup Contacts)](#8-calling-or-messaging-somebody-else-backup-contacts)
9. [Smart Home Integration (Home Assistant & Webhooks)](#9-smart-home-integration-home-assistant--webhooks)
10. [Network, Offline Wi-Fi & Relay Keys](#10-network-offline-wi-fi--relay-keys)
11. [Troubleshooting & FAQ](#11-troubleshooting--faq)

---

## 1. Getting Started & Installation

### What You Need
- **Two phones** (for example, an older spare Android phone for the baby's room and your regular phone as the parent phone).
- **Android 10 or newer** (no Google account or Google Play Services required).
- A **home Wi-Fi network** or mobile hotspot. Internet is optional at home and only needed if you want to monitor over mobile data or watch from another network.

### Installing on Android
1. On both phones, open the [**Releases page**](https://github.com/close2/schlummerfunk/releases/latest) and download the latest `.apk` file.
2. Open the downloaded file to install it (Android may ask you to allow installing apps from your browser).
3. You can also turn on **Settings → Look for updates at start** (on by default) so the app reminds you during the day whenever a newer version is available.

### What About iPhone?
An iPhone and an Android phone work together in either role because they speak the exact same protocol. Because Apple restricts background apps more strictly than Android, a few features behave differently on iPhone (for example, iOS does not allow apps to place phone calls/SMS automatically, control third-party music apps, or run the camera with the screen locked). See [What an iPhone does not allow](../ios/README.md#what-an-iphone-does-not-allow) for the full list.

---

## 2. Choosing Roles & Pairing Phones

Pairing connects two phones with a private encryption key. You only need to do this **once**.

<p align="center">
  <img src="screenshots/pairing.png" alt="QR code pairing and baby phone view" width="84%">
</p>

### Step-by-Step Pairing
1. **Baby phone** (stays with your child):
   - Open **schlummerfunk** and choose **Baby phone**.
   - Tap **Add a parent phone**. A QR code appears on screen (valid for 5 minutes).
   - *(Tip: Both parents can scan the exact same QR code one after the other without generating a new one.)*
2. **Parent phone** (stays with you):
   - Open **schlummerfunk** and choose **Parent phone**.
   - Tap **Add a baby phone** → **Scan code** and point the camera at the baby phone's screen.
   - *(No working camera? Tap **Copy as text** on the baby phone and **Paste text** on the parent phone.)*
3. **Confirm the 6-digit security number:**
   - Both phones display a **6-digit number** (such as `482 917`).
   - Make sure **both phones show the exact same digits**, check the phone's name, and tap **Allow** on the baby phone.
   - If the numbers ever differ, tap **Refuse** and try again.

### Multiple Parents & Multiple Babies
- A baby phone can be paired with up to **4 parent phones** (plus up to **2 browsers/TVs**).
- A parent phone can monitor **several baby phones** at the same time — each baby gets its own card on the screen.
- You can switch a phone's role at any time using the **Baby phone / Parent phone** toggle at the top of the home screen.

### Setting the Baby's Name, Emoji, or Photo
- Tap the baby profile card on the baby phone (or tap the baby's avatar on a parent phone) to set a **name**, pick an **emoji** (such as 🧸, 🐻, 🌙), or take/choose a **photo**.
- Photos are resized down to a small square without location or camera metadata, and travel end-to-end encrypted directly between your paired phones.

---

## 3. Check Before the Night

Before relying on schlummerfunk overnight, open **Night check** (bottom-left tile on the home screen) on **both phones**.

<p align="center">
  <img src="screenshots/night-mode.png" alt="Check before the night checklist and OLED night screen" width="84%">
</p>

Every item shows either a green check mark or a warning with a **Fix** button that takes you straight to the right Android setting:

### On the Baby Phone
- **Microphone allowed** *(required)* — needed to listen to the room.
- **Camera allowed** — needed only if *Allow video* is turned on.
- **Other apps are silenced while watching** — grant schlummerfunk *Do Not Disturb* access so it can activate its own strict quiet profile while monitoring (even favourites/VIPs won't ring and wake your child).
- **No alarm clock is set on this phone** — Android alarm clocks still ring even during Do Not Disturb, so schlummerfunk checks for upcoming alarms and warns both phones.
- **Notifications allowed** *(required)* & **No battery optimisation** *(important)* — keeps Android from stopping monitoring overnight.
- **Battery saver is off**, **There is enough storage**, and **This phone is charging**.

### On the Parent Phone
- **“Do not disturb” lets this app through** — make sure alarms and media are allowed in your Do Not Disturb mode.
- **Notifications allowed** *(required)* and **May show alarms on the lock screen**.
- **No battery optimisation** *(important)* and **Exact alarms allowed** — lets the watchdog restart the app if Android ever kills it in the background.
- **Volume for the baby's sound** and **Sound comes out of this phone** — warns you if media volume is too low or if Bluetooth headphones/speakers are still connected.
- **Microphone allowed** — needed only when you press **Hold to talk**.
- **Test the alarm (5 s)** — tap this button at least once so you know how loud the alarm is and what it sounds like.

### Important Manual Checks (Especially on Samsung Phones)
Android does not let apps check a few system settings automatically, so **Night check** lists them as checkboxes at the bottom:
- **Samsung: Never put this app to sleep:** Android *Settings → Battery → Background usage limits → Never auto sleeping apps* → add **schlummerfunk**.
- **Samsung: Automatic restart is off:** Android *Settings → Device care → Auto optimisation*.
- **No system update is waiting for a restart:** After an overnight reboot, Android keeps phones locked and silent until unlocked.
- **Automatic updates of this app are off:** Updating an app while it runs stops monitoring.

---

## 4. Everyday Use: Parent Phone

Tap **Start monitoring** on both phones. On the parent phone you will see a card for each paired baby phone.

<p align="center">
  <img src="screenshots/hero.png" alt="Baby phone, parent phone, and expanded controls" width="100%">
</p>

### Reading the Glowing Gauge (Orb)
Designed to be readable from across a dark bedroom:
- **Colour:**
  - **Green** — Connected and working normally.
  - **Yellow** — Connecting, weak connection, or sound right now.
  - **Red** — Connection lost or urgent problem.
- **Outer arc:** Live sound loudness in the baby's room.
- **White tick mark:** Your sensitivity threshold — anything crossing this mark counts as noise.
- **Center text:** Shows how long the room has been quiet (e.g., *Quiet for 1 h 14*), or *Noise right now*.
- **Pill badge below the orb:** Shows how the phones are connected:
  - `local network` — directly over your Wi-Fi / hotspot (fastest, no internet used)
  - `direct` — peer-to-peer over the internet / mobile data
  - `relayed` — encrypted through a relay server because direct paths were blocked
  - `emergency path` — backup audio path when normal connections are blocked (~1 second delay; audio and alerts work, video/talk are unavailable until normal connection returns)

### Sound Modes & Smart Filtering
Open **Settings → Sound** (or tap **More** on a baby's card):
- **Always:** Continuous live room audio (like a classic radio baby monitor).
- **Only when noisy:** Keeps your bedroom silent until your baby makes a sound, then opens the audio and keeps it open for 8 seconds after the last sound.
- **Alerts only:** Silent until noise persists, then chimes (and switches to the alarm tone if noise continues for over a minute).
- **Microphone sensitivity (0–100):** Controls where the white tick mark sits on the gauge. Higher = more sensitive to quiet sounds.
- **Amplification (50%–800%):** Boosts quiet room audio on the parent phone.
- **Ring when it gets loud:** Plays an alert chime when sustained noise is detected (even in *Always* or *Only when noisy* mode).
- **Louder noise rings sooner:** Loud crying triggers an alert right away (~1 second), whereas quiet grizzling or fussing waits up to ~20 seconds before alerting.
- **Ignore noise that is not the baby (optional):** Uses on-device sound recognition on the baby phone to ignore barking **dogs**, **traffic**, and **weather** (rain/thunder) — *only* when the app is very certain and hears no trace of a human voice, cry, cough, or alarm. Everything heard still appears in the **Heard** list with *(ignored)* beside it. Never blocks continuous noise for more than 5 seconds.

### Pausing Noise Alerts Until the Baby Sleeps
Just tucked your child into bed and know they'll babble or fuss for a few minutes?
- Tap **No noise alerts until the baby sleeps** on the baby's card.
- Noise alerts pause automatically and **turn back on by themselves** as soon as the room has been quiet for **5 minutes** (or after **45 minutes** at the latest).
- Safety alarms (lost connection, dead microphone, low battery) **stay active** the entire time.

### Talking to Your Baby
- Press and hold the large **Hold to talk** button.
- While you hold it, your voice plays gently on the baby phone (even if the baby phone's media volume was turned down to zero — schlummerfunk temporarily raises it and restores it afterward). If a soothing sound is playing, it automatically ducks quieter while you speak.

### Live Video, Torch & Motion Alerts
- Tap **Video** to view the live camera feed. Leaving the app or locking the parent phone automatically stops video to save battery and data.
- Tap **More → Video** for extra controls:
  - **Front camera:** Switch between rear and front camera.
  - **Light:** Turn on the baby phone's flashlight/torch.
  - **Brighter in the dark:** Uses longer camera exposure and boosted brightness for dim rooms.
  - **Alert on movement (levels 1–3):** Sends a chime if movement occurs in the crib. *(Keeps the camera active all night — keep the baby phone plugged into a charger.)*
- **Frozen picture safety:** If no new video frame arrives for more than 5 seconds, the video is covered with a warning message (*"No new picture for … s. The sound goes on."*) so a stuck image never looks like a sleeping baby.

### Soothing Sounds & Music Apps
Tap **More → Soothing sound** to play calming audio on the baby phone:
- **Built-in sounds:** **White noise**, **Rain** (pink noise), and **Deep hum** (brown noise) — generated smoothly with seamless loops.
- **Your own audio files:** Tap **Send a sound file (mp3 …)** on the parent phone to transfer lullabies or audiobooks directly (end-to-end encrypted) to the baby phone, or choose a file already on the baby phone in its settings.
- **Other music apps (Android):** Choose **Music app** to resume/pause/skip whatever played last on the baby phone (Spotify, Audible, YouTube Music…), or choose **Link** and paste a shared link from Spotify/YouTube/Audible to open it on the baby phone *(requires the baby phone to be unlocked and **Allow “Open links from the parents”** enabled in the baby phone's settings)*.
- **Timer:** Set **15 min**, **30 min**, **60 min**, or **endless**.
- **Smart self-sound listening:** While a soothing sound plays, the baby phone automatically measures how loud its own sound is at its microphone so it doesn't trigger false alerts — while still alerting you as soon as your baby cries over it.

### Red Night Light & Dark Night Screen
- **Red night light:** Under **More → Night light**, turn on **Red light** and choose brightness (5–100%) and a timer. The baby phone's screen fades in smoothly with a dim red glow so it won't disturb sleep. *(Requires schlummerfunk to stay open on the baby phone's screen.)*
- **Night screen:** Tap **Night screen** (or turn on **Settings → Night screen while charging**, which activates automatically after 30 seconds of inactivity while plugged in). The screen turns pure black with dim status text that gently drifts every minute to prevent OLED burn-in. Tap anywhere to wake.
  - Keeping the night screen on while charging also stops Android from putting Wi-Fi or the app into deep sleep and prevents most overnight OS updates.
  - **Gentle brightening (Parent phone):** Turn on **Settings → Night screen becomes brighter when the baby is heard** so the black screen softly glows warm amber over 20 seconds when your baby makes a sound.

### Activity Log
Tap **Activity** on the home screen to see a 14-day timeline of connections, noises, recognised sounds, motion, talk-back, night light, and any warnings. Everything stays strictly on your phone.

---

## 5. Everyday Use: Baby Phone

The baby phone screen is intentionally calm and transparent:
- **Glowing orb:** Green when the microphone is working and at least one parent phone is listening (or when standalone *Call or message somebody* mode is active). Yellow when no parent phone is connected yet. Red if the microphone fails.
- **Who is connected:** Lists every connected parent phone and browser/TV by name, along with their connection route and whether they are currently **watching** video or **speaking**.
- **Camera & temperature notices:** Clearly displays *"The camera is on"* whenever anyone watches video, and automatically turns off video if the phone gets too hot (≥ 45 °C / severe thermal warning).
- **Strict Do Not Disturb (Android):** When **Settings → Silence other apps while watching** is enabled, schlummerfunk switches on its own Do Not Disturb profile while monitoring. Even contacts marked as favourites/VIPs cannot ring. If any exception or alarm clock can still ring, **both phones** show a warning.
- **Stopping monitoring:** Tap **Stop**. Paired parent phones will give a gentle 20-second chime and display *"Monitoring was stopped on the baby phone"* instead of a loud emergency alarm.

---

## 6. Alarms & Warnings Explained

schlummerfunk uses two distinct tones so you always know how serious an issue is:

| Sound | When it plays | Behaviour |
|---|---|---|
| **Rising alarm** (3 ascending bell notes every 2 s + strong vibration) | **Urgent:** Connection lost (default 30 s), baby microphone failed, baby phone overheating, or parent phone cannot play audio | Starts quietly and rises to your configured alarm volume over 30 seconds. Plays through the phone speaker even if headphones are plugged in (when *Alarm always on the phone speaker* is enabled). Repeats every 5 minutes if silenced while the problem still exists. |
| **Gentle chime** (2 soft falling notes every 6 s + light vibration) | **Non-urgent:** Noise alert, movement alert, low battery (20%, 10%, 5%), baby phone unplugged, watchdog restart | Calmly gets your attention without panic. |
| **Brief chime** (stops automatically after 20 s) | Baby phone stopped on purpose, baby phone never connected since start, parent volume at zero, sound routed to Bluetooth headphones, or Do Not Disturb blocking the app | Reminds you again after 10 minutes if unresolved and unconfirmed. |

### Fault Diagnosis Messages
When a connection drops, schlummerfunk checks what it can still reach and tells you what likely failed:
- **“This phone has no network”** — Check Wi-Fi or mobile data on the *parent* phone.
- **“The baby phone does not answer. This phone is online.”** — The parent phone reaches the server, so the baby phone lost Wi-Fi, ran out of battery, or was turned off.
- **“The baby phone answers, but no sound arrives”** — Both phones can exchange messages, but audio is blocked between them.

### Adjusting Alarm Timing & Volume
Under **Settings → Alarms** on the parent phone:
- **Warning after … s** (default 10 s, range 5–60 s) — shows a yellow warning before ringing.
- **Alarm after … s** (default 30 s, range 15–300 s) — rings the urgent rising alarm.
- **Alarm volume (10%–100%)** — independent of your morning alarm clock volume.
- **Alarm always on the phone speaker** — forces urgent alarms through the built-in speaker even if headphones are plugged in or the system alarm volume is low.

---

## 7. Watching on a Computer, Tablet, or TV

You can watch live video and listen on a laptop, tablet, or smart TV browser without installing anything.

<p align="center">
  <img src="screenshots/watch-browser.png" alt="Watch page in a desktop or TV browser" width="90%">
</p>

### How to Add a Browser or TV
1. On your computer, tablet, or TV, open your server's watch page — by default:
   **`https://schlummerfunk.hexe.monster/watch`**
2. A QR code appears on the browser screen.
3. On the **baby phone**, tap **Add a browser or TV** and scan the QR code on the computer/TV screen.
4. Click **Turn on the sound** in the browser (browsers require a click before playing audio).

### Good to Know
- **View-only:** A browser can only watch video and listen. It cannot talk, turn on lights, play sounds, or change settings.
- **Not a replacement for a parent phone:** Browsers can go to sleep without warning and **never ring an alarm**. Always keep a parent phone running for real alarms.
- Up to **2 browsers or TVs** can be paired per baby phone. Click **Remove** in the browser (or remove it under *Paired phones* on the baby phone) to revoke access anytime.
- If your server uses a private relay key, click **Relay key** in the top-right corner of the browser page to enter it.

---

## 8. Calling or Messaging Somebody Else (Backup Contacts)

Under **Call or message somebody** on the home screen (or in **Settings**), you can set up automatic backup alerts:
- **On a parent phone:** If an alarm rings unanswered for *N* minutes (configurable: 1–15 min), schlummerfunk calls or messages your backup contacts.
- **On a baby phone:** If it gets loud (or the microphone fails / battery gets low) while **no parent phone is connected**, the baby phone itself can call or message you. This even works **with a single phone** (no parent phone paired at all).

### Supported Channels
| Channel | Platforms | Notes |
|---|---|---|
| **Phone call** | Android (with SIM) | Starts on loudspeaker so you hear the room immediately. On the baby phone, call speaker volume is turned down to minimum so your voice won't wake your child. Auto-hangs up after 5 minutes. Low battery is never called about (messages only). |
| **SMS** | Android (with SIM) | Uses your normal mobile plan. If Android blocks SMS permission on a sideloaded APK: open Android *App info → menu ⋮ → Allow restricted settings*. |
| **Telegram** | Android & iPhone | Free, works for personal chats and family groups. The app walks you through creating a bot with `@BotFather` step by step. |
| **ntfy** | Android & iPhone | Free, loud push notifications with **no account needed**. Tap **Create an address** and subscribe to it in the ntfy app on the receiving phone. |
| **Matrix** | Android & iPhone | Free, works with `matrix.org` or your own homeserver (use a separate bot account so your own account gets notified). |
| **WhatsApp** | Android & iPhone | Via **CallMeBot** (free third-party helper) or **Meta Cloud API** (official business template). Because WhatsApp has no consumer app API, consider also configuring Telegram, ntfy, or a phone call for critical alerts. |
| **Signal** | Android & iPhone | Requires your own self-hosted `signal-cli-rest-api` server. |

### How Escalation Works
- Add up to **5 people** (phone numbers are picked one at a time — schlummerfunk never reads your address book).
- If the problem continues, it repeats every *N* minutes (2–30 min), rotating through your people one by one. After 6 attempts it slows down to every 30 minutes so it won't spam endlessly.
- **Privacy note:** Backup messages contain only the baby's/phone's name and what happened (never audio or video), and are not end-to-end encrypted by schlummerfunk (your phone carrier or messaging provider can read the text).

---

## 9. Smart Home Integration (Home Assistant & Webhooks)

Open **Settings → Smart home** on either phone (parent phone or baby phone):

### Home Assistant (MQTT Auto-Discovery)
1. Enable **Home Assistant and others**.
2. Enter your **MQTT server** (for example `homeassistant.local` or `mqtts://broker.example.org`), plus username and password if required.
3. Start monitoring. Home Assistant automatically discovers a device for each baby with these read-only entities:
   - `Noise` (binary sensor: sound)
   - `Motion` (binary sensor: motion)
   - `Listening` (binary sensor: running — `ON` only when connected and microphone works)
   - `Charging` (binary sensor: battery charging)
   - `Battery` (sensor: %)
   - `Problem` (sensor: `none` or active alarm name)

### Webhooks
Enter any `https://…` URL (or `http://…` on your local network) under **Webhook address** to receive a small JSON `POST` whenever state changes (`noise`, `quiet`, `motion`, `listening`, `not_listening`, `problem`, `no_problem`, `charging`, `not_charging`). Tap **Send a test message** to verify.

> **One-way by design:** schlummerfunk only *reports* status and never accepts remote commands from your smart home, so a misconfigured automation can never silence an alarm or stop monitoring.

---

## 10. Network, Offline Wi-Fi & Relay Keys

- **Home Wi-Fi with no internet / Travel hotspot:** Everything works locally! Turn on **Settings → Network → Stay on Wi-Fi even without internet** so Android doesn't automatically abandon an offline Wi-Fi network for mobile data.
- **Local-only mode (no server at all):** Clear the **Server** field on the baby phone before pairing. Phones paired with an empty server will only ever communicate on your local Wi-Fi.
- **Avoiding a relay on remote connections:** Turn on **Settings → Network → Open a port on the router** on the baby phone to let it request a temporary UDP port mapping via NAT-PMP/UPnP (automatically closed when monitoring stops).
- **Relay key:** If you or someone you know runs a server with a private relay key, enter it under **Settings → Network → Relay key** on the **baby phone**. The baby phone automatically shares it (end-to-end encrypted) with all paired parent phones the next time they connect — no re-pairing needed.
- **Running your own server:** See [DEPLOY.md](../DEPLOY.md) (own Linux server) or [cloudflare/README.md](../cloudflare/README.md) (Cloudflare Workers).

---

## 11. Troubleshooting & FAQ

**Why did monitoring stop overnight on my Samsung / Xiaomi / Huawei phone?**
Many phone makers aggressively kill background apps. Open **Night check**, ensure **No battery optimisation** is green, and on Samsung add schlummerfunk to *Never auto sleeping apps* and disable *Auto restart*. Keeping the phone plugged in with **Night screen while charging** enabled is the most reliable overnight setup.

**The parent phone says “emergency path” — is my baby still monitored?**
Yes! Your network is blocking normal direct/UDP connections and no relay is available, so schlummerfunk is automatically sending encrypted audio over the backup signaling path. Sound arrives about 1 second late and all alarms work normally; video and talk-back are paused until a direct or relayed path becomes available again.

**Why did my soothing rain sound trigger a noise alert?**
The baby phone measures its own sound during the first 30 seconds and ignores anything below that level + 8 dB (up to a safety cap of `-20 dBFS`). If the soothing sound is very loud right next to the microphone, lower the soothing sound volume slightly or reduce microphone sensitivity.

**Can the server operator hear or see my baby?**
No. All audio, video, photos, sound files, and controls are end-to-end encrypted directly between your paired devices. The only exception to understand is the optional browser `/watch` page, where the HTML/JavaScript code is served by the server (see [Privacy](PRIVACY.md)).

**How do I report a bug safely?**
Go to **Settings → Share technical report**. The report contains connection timings, route diagnostics, and error logs — automatically stripped of baby names, device names, encryption keys, and IP addresses.
