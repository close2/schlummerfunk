# How schlummerfunk Works: Algorithms & Architecture

This document is for developers, security reviewers, and curious engineers who want to understand the algorithms, state machines, signal processing, cryptography, and reliability mechanisms powering **schlummerfunk**.

For the exact wire-level message formats and test vectors, see [`protocol/PROTOCOL.md`](../protocol/PROTOCOL.md) and [`protocol/vectors.json`](../protocol/vectors.json).

---

## System Overview

schlummerfunk is designed around four invariants:
1. **Zero-trust signaling:** Every signal, media track, control message, and file is end-to-end authenticated and encrypted between paired devices.
2. **Local-first, multi-path connectivity:** LAN TCP (DNS-SD) and up to 3 independent WebSocket signaling servers race simultaneously; WebRTC ICE negotiates the lowest-latency media route, with an automatic encrypted **emergency audio path** if WebRTC cannot get through.
3. **Fail-loud reliability:** Every failure mode (lost network, dead or OS-muted microphone, frozen video, stalled playback, process death, overheating) has an explicit detector, hysteresis window, and alarm path.
4. **Pure-logic testability:** Nearly all core algorithms live in platform-independent, deterministic libraries (`android/protocol` in Kotlin and `ios/Protocol` in Swift) that accept monotonic timestamps as arguments and are verified against shared test vectors and simulated failure scenarios.

```mermaid
flowchart LR
    subgraph Baby["Baby Phone (Android / iOS)"]
        Mic["MicMeter (20 ms RMS)"]
        YAM["SoundWindow + YAMNet"]
        Cam["Camera2 + MotionDetector"]
        Floor["SoundFloor + NoiseSynth"]
        BLink["Session + BackupSender"]
    end

    subgraph Paths["Simultaneous Signaling & Media Paths"]
        LAN["LAN TCP (_sfk1._tcp DNS-SD)"]
        WS["1–3 WebSocket Servers (/v1/ws)"]
        ICE["WebRTC DTLS-SRTP (Local / Direct / UPnP / TURN)"]
        Emerg["Emergency Path (Opus / IMA ADPCM in E2E envelopes)"]
    end

    subgraph Parent["Parent Phone (Android / iOS) & /watch Browser"]
        PLink["ParentLink FSM + BackupSwitch"]
        Gate["NoiseGate + NoiseFilter + AlertPause"]
        Watch["LinkWatch + Fault + AlarmBook + PlayWatch"]
        Esc["Escalation (Call/SMS/Messengers) & MQTT/Webhook"]
    end

    Mic --> BLink
    YAM --> BLink
    Cam --> BLink
    Floor --> BLink

    BLink <--> LAN
    BLink <--> WS
    BLink <--> ICE
    BLink -. "if WebRTC silent >= 6 s" .-> Emerg

    LAN <--> PLink
    WS <--> PLink
    ICE <--> PLink
    Emerg -.-> PLink

    PLink --> Gate --> Watch --> Esc
```

---

## 1. Cryptography & Trust Model

Implementation: [`Crypto.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Crypto.kt), [`Pairing.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Pairing.kt), [`FileTransfer.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/FileTransfer.kt), [`server/watch/crypto.js`](../server/watch/crypto.js).

### 1.1 Key Derivation & Domain Separation
Every paired relationship is anchored by a single 32-byte random **pair key** $K$. All operational keys and routing topics are derived via **HKDF-SHA256** (empty 32-byte salt, single 32-byte output block):

| Purpose | Derivation |
|---|---|
| Server routing topic | $\operatorname{hex}(\operatorname{HKDF}(K, \text{"sf1 server-topic"})[0..15])$ |
| LAN routing topic | $\operatorname{hex}(\operatorname{HKDF}(K, \text{"sf1 lan-topic"})[0..15])$ |
| Baby → Parent encryption key | $\operatorname{HKDF}(K, \text{"sf1 baby-to-parent"})$ |
| Parent → Baby encryption key | $\operatorname{HKDF}(K, \text{"sf1 parent-to-baby"})$ |

**Why separate LAN and server topics?** A passive observer on a shared Wi-Fi network who sees the plaintext `lanTopic` in the local TCP `join` frame cannot correlate it to, or subscribe to, the pair's `serverTopic` on the internet signaling server. Similarly, directional keys (`baby-to-parent` vs. `parent-to-baby`) prevent reflection attacks where a network adversary echoes a device's own encrypted envelope back to it.

### 1.2 Authenticated Signal Envelopes & Media Binding
Every signaling message (including SDP offers/answers and emergency audio packets) is sealed as:

$$\text{envelope} = \operatorname{base64}\big(\text{nonce}_{12} \;\|\; \operatorname{AES-256-GCM}(K_{\text{dir}},\; \text{nonce}_{12},\; \text{JSON},\; \text{AAD} = \text{topic}_{\text{ASCII}})\big)$$

Binding the routing `topic` as AAD prevents cross-topic splicing. Because WebRTC SDP offers and answers travel inside these authenticated envelopes, the **DTLS certificate fingerprints** are cryptographically bound to the pair key — preventing an active signaling server from performing a man-in-the-middle attack on DTLS-SRTP media or data channels.

### 1.3 Ephemeral ECDH Pairing & Slow SAS Verification
A QR code (`schlummerfunk://pair?d=…`, valid 5 minutes, max 4 devices) contains a 32-byte one-time `secret` $S$ and the SHA-256 fingerprint `pk` of the baby phone's ephemeral P-256 public key.

1. Both sides generate fresh **NIST P-256 (`secp256r1`)** ephemeral key pairs.
2. Before running ECDH, `Crypto.agree` explicitly verifies that the peer's public key is a valid point on the P-256 curve:
   $$0 \le x, y < p \quad \land \quad y^2 \equiv x^3 + ax + b \pmod p$$
   This defends against invalid-curve attacks on JCA providers that omit point validation.
3. Both sides compute a **6-digit Short Authentication String (SAS)** shown to the user:
   $$\text{code} = \operatorname{PBKDF2-HMAC-SHA256}\big(\text{password} = \text{pk} \,\|\, \text{pub}_{\text{parent}},\; \text{salt} = S,\; \text{iterations} = 20{,}000,\; \text{dkLen} = 32\text{ bits}\big) \bmod 10^6$$
   **Why 20,000 PBKDF2 rounds?** Even if an attacker photographed the QR code (learning $S$ and `pk`), mounting an active MITM requires generating a rogue P-256 key pair whose 6-digit SAS collides with the legitimate one within the few seconds the parents wait. Stretching each candidate key with 20,000 PBKDF2 iterations makes brute-forcing a 1-in-1,000,000 collision infeasible in real time.
4. Once confirmed, both sides derive the permanent pair key and immediately discard $S$:
   $$K_{\text{pair}} = \operatorname{HKDF}(\text{ECDH}_{\text{shared}} \,\|\, S,\; \text{"sf1 pair-key"})$$
   Consequently, a later photograph of the QR code reveals nothing about subsequent monitoring sessions.

### 1.4 Reverse Pairing for Browsers (`/watch`)
For view-only browsers, the QR flow is reversed: the **browser** generates the ephemeral key pair and displays `schlummerfunk://watch?d=…` containing its own `pk`. Because the baby phone optically scans `pk` directly from the browser's screen and rejects any `pair-req` whose public key doesn't hash to `pk`, no 6-digit visual comparison is needed. The browser stores its derived `CryptoKey` objects in **IndexedDB as non-extractable WebCrypto keys**, preventing scripts from exporting raw key bytes.

### 1.5 Content-Addressed File Transfer (`Blobs` & `FileReceiver`)
Photos and soothing MP3 files transferred over the reliable ordered `file` data channel (in ≤ 16,000-byte binary chunks) are addressed by the **SHA-256 hex digest** of their content. `FileReceiver` streams into a temporary `.part` file, enforces a 200 MB free-space reserve, rejects overflows, verifies the running SHA-256 against the declared ID before atomic rename, and deduplicates already-present files instantaneously.

---

## 2. Multi-Path Connectivity, Signaling & Self-Healing

Implementation: [`Signaling.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Signaling.kt), [`ParentLink.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/ParentLink.kt), [`PortMapper.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/PortMapper.kt).

### 2.1 Simultaneous LAN + Multi-Server Racing
Every signal is transmitted in parallel over **every active transport**:
- **Local TCP LAN:** The baby phone binds a TCP listener and advertises `_sfk1._tcp` via DNS-SD with a random instance name. Parent phones connect to all discovered LAN endpoints *plus* previously successful remembered IP:port addresses (up to 8 sockets per pair). Unauthenticated sockets that fail to present a valid encrypted envelope within 5 seconds are dropped immediately.
- **Multi-server WebSocket:** A primary server can advertise up to 2 independent backup servers (`others` in `welcome`, persisted locally). Both phones maintain simultaneous WebSocket connections to all 1–3 servers and aggregate all ICE/TURN servers returned by them. If one server dies, signaling continues with zero interruption and relayed media migrates to a surviving relay.
- **Deduplication & Anti-Thundering-Herd Backoff:** Because the same signal often arrives over LAN and multiple servers simultaneously, every signal carries `(sid, n)` and `SignalFilter` processes each `(sid, n)` at most once. Reconnect pauses use **half-jittered exponential backoff**: uniform random in $[0.5 P,\; P]$ with $P$ doubling from $2\text{ s}$ up to $15\text{ s}$, preventing synchronized reconnect storms after a server restart.

### 2.2 `ParentLink` Connection State Machine
The parent phone drives session setup and self-healing via a deterministic 5-state machine:

```mermaid
stateDiagram-v2
    [*] --> STOPPED
    STOPPED --> SEARCHING: start()
    SEARCHING --> SEARCHING: sendHello() (1s -> 15s backoff)
    SEARCHING --> CONNECTING: matching offer received
    CONNECTING --> CONNECTED: heartbeat & audio alive
    CONNECTING --> SEARCHING: timeout (20s; 60s when calm) or ICE failed
    CONNECTED --> REPAIRING: silent >= 6s / network change / ICE failed
    REPAIRING --> CONNECTED: alive again (>= 1s after repair start)
    REPAIRING --> REPAIRING: sendRestart() every 4s
    REPAIRING --> SEARCHING: repair timeout (12s) or bye
```

Key design details:
- **Anti-replay session replacement:** On the baby phone, a bare `hello` never tears down an active session (a replayed `hello` could DoS a live monitor). Only an authenticated `answer` citing the baby phone's fresh `sid` replaces the previous session.
- **No SDP renegotiation:** The initial offer always establishes three pre-negotiated m-lines/channels in fixed order: `audio` (sendrecv), `video` (sendonly), and pre-negotiated data channels `live` (id 0, unordered, 0 retransmits), `ctl` (id 1, reliable), and `file` (id 2, reliable). Video and talk-back attach/detach tracks without renegotiation.
- **Calm throttling:** When audio is already flowing over the emergency path (`calm = true`) and 3 rapid WebRTC attempts (`QUICK_ATTEMPTS = 3`) have failed, `CONNECT_LIMIT` stretches from 20 s to 60 s (`SLOW_LIMIT`) to conserve battery and signaling quota, immediately resetting if network state or available servers change (`onChance`).

### 2.3 Opt-In Router NAT Traversal (`PortMapper`)
When *Open a port on the router* is enabled on the baby phone, `PortMapper` tries **NAT-PMP (RFC 6886)** over UDP 5351 first, then falls back to **UPnP IGD** (SSDP multicast `239.255.255.250:1900` → SOAP `WANIPConnection` / `WANPPPConnection`), requesting a 3600-second UDP lease renewed every 30 minutes and explicitly deleted on stop.

Security & correctness guards:
- **Gateway pinning:** SSDP responses and HTTP description/control URLs are accepted **only** if their source IP and URL host match the device's default IPv4 gateway — preventing malicious LAN hosts from redirecting UPnP requests (SSRF).
- **CGNAT rejection:** `isPublic()` rejects private, link-local, loopback, and **RFC 6598 Carrier-Grade NAT (`100.64.0.0/10`)** addresses, immediately closing useless mappings behind double NAT.

---

## 3. Emergency Audio Path & Adaptive Congestion Shedding

Implementation: [`Backup.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Backup.kt), [`Adpcm.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Adpcm.kt).

When both direct WebRTC and TURN relays are blocked (e.g. restrictive guest/corporate Wi-Fi that drops all UDP and non-443 TCP), schlummerfunk automatically falls back to tunneling encrypted 1-second audio bundles + `live` telemetry inside signaling envelopes (`ask` / `snd`) over LAN and `/v1/ws`.

### 3.1 Hysteretic Failover (`BackupSwitch`)
- **Activation:** Triggers as soon as WebRTC delivers no heartbeat+audio for **`ALIVE_MS = 6 s`**.
- **Deactivation:** Turns off only after WebRTC has remained continuously alive for **`STEADY_MS = 8 s`** with no gap exceeding `LONGEST_GAP = 4.5 s`. Occasional stray UDP packets on a flapping network cannot prematurely kill the working backup stream.

### 3.2 Replay-Resistant Challenge-Response (`BackupAsker` & `BackupSender`)
A malicious or malfunctioning server must never be able to replay an earlier quiet night to parents:
1. For each outage, the parent generates a fresh random `sid` and sends `ask` every **2 s**, echoing the baby phone's current `sid` (`to`) and highest received sequence number (`re`).
2. If `to` does not match the baby phone's current `sid`, the baby phone replies with an empty greeting (`GREETING`, rate-limited to 2/s) announcing its current `sid` — so a replayed `ask` can never switch audio on. Once a new parent `sid` is authenticated, the previous `sid` is permanently retired (`over` set).
3. The parent accepts a `snd` envelope **only if** `n` strictly increases **and** its `re` acknowledges an `ask` sent within the last **`FRESH_MS = 8 s`**.
4. The baby phone stops transmitting automatically **`PATIENCE = 8 s`** after the last valid `ask`, rotating its `sid` for the next outage.

### 3.3 Lag & Congestion Shedding
On very slow links, queueing audio behind stale TCP/WebSocket buffers would push latency past the 8-second freshness window and cause total blackout. `BackupSender` tracks unacknowledged `snd` envelopes:
- If the oldest unacknowledged envelope is older than **`LAG = 2 s`** (recovering once below **`LAG_OVER = 1 s`**), **or** **`MOST_WAITING = 5`** envelopes carrying audio are simultaneously in flight, the baby phone **omits the audio payload** while still sending the tiny `live` heartbeats and dBFS level reports. Parents get brief audio gaps instead of stale audio or false disconnects.
- Because 4 level reports (250 ms apart) arrive bundled inside each 1-second `snd` packet, `BackupAsker.levelTimes()` reconstructs smooth monotonic 250 ms timestamps so downstream `NoiseGate` timing behaves identically to WebRTC.

### 3.4 Audio Framing & Pure-Software IMA ADPCM Fallback (`Adpcm`)
`FrameCutter` linearly resamples incoming microphone PCM of arbitrary sample rate into 48 kHz mono 20 ms frames (960 samples).
- **Primary codec:** **Opus** at 24 kbit/s (2-byte big-endian length prefix per packet, capped at 100 packets / 36 KB per envelope, ~50 kbit/s wire overhead).
- **Fallback codec (Android 10 devices without an Opus encoder):** A zero-dependency **16 kHz IMA ADPCM** codec in pure Kotlin/Swift (`Adpcm.kt`):
  - **Encode:** 3:1 boxcar decimation ($48\text{ kHz} \to 16\text{ kHz}$, 320 samples/20 ms) → 3-byte self-contained header (16-bit big-endian initial predictor + 8-bit step-table index in $0..88$) + 160 bytes of 4-bit ADPCM nibbles = **163 bytes per 20 ms frame** (~65 kbit/s raw, ~120 kbit/s with base64/envelope overhead). Every 20 ms packet is independently decodable.
  - **Decode:** Unpacks 320 samples using the standard 89-step IMA quantizer table and linearly interpolates 3× back up to 48 kHz using the previous packet's trailing sample for continuity across frame boundaries.

---

## 4. Audio Signal Processing & Acoustic Intelligence

Implementation: [`Sensors.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Sensors.kt), [`Sounds.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Sounds.kt), [`SoundPlayer.kt`](../android/app/src/main/kotlin/monster/hexe/schlummerfunk/monitor/SoundPlayer.kt), [`monitor/Sounds.kt`](../android/app/src/main/kotlin/monster/hexe/schlummerfunk/monitor/Sounds.kt).

### 4.1 Microphone Metering & Dead/Silent Detection (`MicMeter`)
`MicMeter` divides raw 16-bit PCM into non-overlapping **20 ms windows** and computes RMS loudness in dBFS:

$$L_{\text{dBFS}} = \begin{cases} -96 & \text{if } \text{RMS} < 0.5 \\ 20 \log_{10}\!\left(\dfrac{\text{RMS}}{32768}\right) & \text{otherwise} \end{cases}$$

Every 250 ms (`lvl` at 4 Hz), the peak 20 ms window since the last report is transmitted. Simultaneously, `MicMeter` detects two distinct hardware/OS failure modes:
- **`DEAD`:** No PCM callbacks arrive for **`DEAD_MS = 5 s`** (audio pipeline crash or revoked mic).
- **`SILENT`:** Callbacks arrive, but every single sample is exact digital zero (`s == 0`) for **`SILENT_MS = 10 s`**. Because every real physical microphone has an analog noise floor, exact zeros prove that Android/iOS has silenced the mic (e.g., an incoming phone call or privacy switch).

### 4.2 Click-Rejecting, Loudness-Weighted `NoiseGate`
Simple threshold gates suffer from two classic baby-monitor flaws: clicking heaters/mic pops cause false alerts, and quiet grizzling wakes parents as fast as frantic crying.

1. **Sensitivity mapping:** User sensitivity $s \in [0, 100]$ maps linearly to threshold:
   $$T(s) = -15 - 0.5\,s \quad (\text{from } -15\text{ dBFS at } s=0 \text{ to } -65\text{ dBFS at } s=100)$$
2. **Release hold:** Once triggered, the gate stays open for **`HOLD_MS = 8 s`** after the last above-threshold report so audio doesn't chop between breaths.
3. **Click rejection via neighbor pairing:** An isolated loud report (not classified as a human sound) is held in `alone` and does **not** accumulate alert weight unless a second loud report arrives within **`NEIGHBOUR_MS = 400 ms`** (adjacent 250 ms frames). However, rapid clicking that becomes effectively continuous noise still triggers via a dense-burst fallback (**`DENSE_HITS = 17`** reports within **`DENSE_MS = 10 s`**).
4. **Loudness-dependent patience (*"Louder noise rings sooner"*):** When `patient = true`, each loud report contributes weight according to how many dB ($\Delta = L - T$) it exceeds the threshold:
   $$w(\Delta) = 14^{\;\operatorname{clamp}(\Delta / 12,\; 0,\; 1) - 1}$$
   An alert fires once accumulated weight reaches `ALERT_WEIGHT = 2.99` (and at least `ALERT_MS = 1 s` has elapsed):
   - **Loud cry ($\Delta \ge 12\text{ dB}$):** $w = 1.0 \implies$ triggers after **3 reports (~1 s)**.
   - **Moderate sound ($\Delta = 6\text{ dB}$):** $w \approx 0.27 \implies$ triggers after ~11 reports (~3 s).
   - **Quiet grizzling ($\Delta = 0\text{ dB}$):** $w = 1/14 \approx 0.071 \implies$ requires ~42 reports (~10–20 s of persistent grizzling with pauses).

### 4.3 Self-Sound Floor Estimation (`SoundFloor`)
When the baby phone plays white noise, rain, or a lullaby out of its own speaker, its microphone hears it loudly. `SoundFloor` dynamically estimates the speaker's acoustic floor at the microphone without ever drowning out a crying baby:

1. **Settling & rolling window:** After a 2 s settle delay (`SETTLE_MS`), `SoundFloor` collects a rolling window of the last **`WINDOW = 120`** level reports (~30 s at 4 Hz). During the first 5 s (`FIRST_MS`), it conservatively falls back to `LIMIT_DB = -20 dBFS`.
2. **5th-percentile estimation:** Instead of a mean or median (which a crying baby would pull upward), it takes the **5th percentile** (`sorted[size / 20]`) — capturing the quiet gaps between cries where only the soothing sound is present — and adds **`MARGIN_DB = 8 dB`**.
3. **Ratchet-down-only lock:** At **`LEARN_MS = 30 s`**, the baseline `learned` is latched. Thereafter, the effective floor is:
   $$F(t) = \min\!\big(\min(q_{5\%}(t),\; \text{learned}) + 8\text{ dB},\; -20\text{ dBFS}\big)$$
   **Why ratchet-down-only?** If a baby starts crying continuously for minutes, $q_{5\%}(t)$ rises, but $\min(q_{5\%}, \text{learned})$ **never rises**, so sustained crying can never become part of the ignored floor. And the `-20 dBFS` hard ceiling guarantees anything loud always alerts regardless of playback.

### 4.4 Conservative On-Device Sound Classification (`SoundWindow`, `SoundJudge`, `NoiseFilter`)
Sound recognition runs **100% locally on the baby phone** using **YAMNet** (TensorFlow Lite, 521 audio classes; on iOS, Apple's `SoundAnalysis` framework labels sounds without suppressing them).

1. **Input conditioning (`SoundWindow`):** Maintains a thread-safe 15,600-sample ring buffer (0.975 s at 16 kHz). Higher sample rates are anti-alias downsampled by boxcar averaging over `round(sampleRate / 16000)` samples. Before inference (every 0.5 s), quiet audio is normalized by peak auto-gain clamped to **$[1\times, 10\times]$** (`0.5 / peak`) so faint cries still classify cleanly.
2. **Asymmetric safety-first thresholds (`SoundJudge`):**
   - Only **3 classes** are ever eligible for suppression:
     - **`DOG`**: class score $\ge 0.60$ **and** max score across all protected classes $\le 0.05$.
     - **`TRAFFIC`** / **`WEATHER`**: class score $\ge 0.70$ **and** max score across all protected classes $\le 0.02$.
   - The **`PROTECTED`** set contains **~65 human, infant, animal-cry-like, and alarm classes** (crying, speech, babbling, whisper, laughter, cough, breathing, snore, gasp, hiccup, cat meow, smoke alarm, siren, bang, buzzer, lullaby…). Even a tiny trace (> 2–5%) of any protected class vetoes suppression.
   - **Temporal confirmation:** Suppression requires **2 consecutive half-second frames** (`agreed >= 2`) to agree.
   - **Priority naming:** Even if another sound is louder, `SMOKE_ALARM` or `CRY` is reported whenever its score is $\ge 0.30$.
3. **Fail-open temporal caps (`NoiseFilter`):**
   - **Max continuous suppression:** `LONGEST_MS = 5 s` — a long passing truck could mask a baby, so sound breaks through after 5 seconds.
   - **Rolling suppression budget:** At most **`BUDGET_MS = 10 s`** of loud audio may be suppressed in any **`BUDGET_WINDOW_MS = 120 s`** sliding window (guards against misclassifying an unusual baby cry repeatedly).
   - **Fail-open timeout:** If no classification verdict arrives within **`WAIT_MS = 2 s`** (slow CPU, broken model, or older baby phone), the filter marks recognition non-working and immediately lets all noise through.
   - *(Pre-release benchmark on 40 crying-baby and 120 talking-child recordings, including at 2–5% volume: **0% ever ignored**; when mixed with louder traffic or barking, ≤ 8% of half-second frames were suppressed.)*

### 4.5 Procedural Audio Synthesis (Soothing Noise & Alarms)
Zero audio files are required for built-in sounds or alarms:
- **White / Pink / Brown noise (`SoundPlayer.kt`):** Pre-synthesizes 10 seconds + 0.5 s tail at 44.1 kHz (`Random(1)`):
  - *White:* uniform $w \in [-1, 1]$.
  - *Pink (Rain):* 3-pole Paul Kellet IIR filter approximating $-3\text{ dB/octave}$:
    $$b_0 = 0.99765 b_0 + 0.099046 w,\quad b_1 = 0.96300 b_1 + 0.2965164 w,\quad b_2 = 0.57000 b_2 + 1.0526913 w,\quad y = b_0 + b_1 + b_2 + 0.1848 w$$
  - *Brown (Deep hum):* leaky integrator ($-6\text{ dB/octave}$): $y_n = (y_{n-1} + 0.02 w_n) / 1.02$.
  - **Seamless loop:** The 0.5 s tail is blended into the first 0.5 s using an **equal-power crossfade** ($\sqrt{a}$ and $\sqrt{1-a}$), eliminating both click discontinuities and perceived volume dips at the loop seam.
- **Harmonic bell alarms (`AlarmPlayer`):** Synthesizes decaying fundamental + 2nd harmonic bells with a fast 10 ms linear attack:
  $$\text{bell}(x, f, \lambda) = \min(1, 100x)\,e^{-\lambda x}\big(\sin(2\pi f x) + 0.25\sin(4\pi f x)\big)$$
  - *Urgent alarm:* Ascending E-major triad (**659 Hz, 831 Hz, 988 Hz** at 0.0, 0.3, 0.6 s, repeating every 2 s) ramped smoothly from 10% to 100% over **30 s** via Android `VolumeShaper` and exact dB stream attenuation (`getStreamVolumeDb`).
  - *Gentle chime:* Descending two-note interval (**784 Hz → 659 Hz**, repeating every 6 s).

---

## 5. Computer Vision & Low-Light Camera Pipeline

Implementation: [`Sensors.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Sensors.kt), [`Camera.kt`](../android/app/src/main/kotlin/monster/hexe/schlummerfunk/connection/Camera.kt).

### 5.1 Illumination-Invariant `MotionDetector`
Camera frames are downscaled to a tiny **`32 × 24`** (768-pixel) grayscale luma grid. For each frame $I$:
1. **Global illumination compensation:** Computes the **median pixel delta** relative to the background model $B$:
   $$\Delta_{\text{med}} = \operatorname{median}_{i}\big(I_i - B_i\big)$$
   Subtracting $\Delta_{\text{med}}$ cleanly cancels whole-frame brightness shifts caused by auto-exposure stepping, passing clouds, headlights through curtains, or dimming lamps — without blurring local motion.
2. **Pixel change counting & EMA background update:** A pixel counts as changed if $|I_i - B_i - \Delta_{\text{med}}| > 14$. Meanwhile, the background adapts via an exponential moving average:
   $$B_i \leftarrow B_i + 0.3\,(I_i - B_i)$$
3. **Dual-bound area test:** Let $p = \text{changed} / 768$. Motion is flagged only if:
   $$p_{\min}(\text{level}) \le p < 0.70 \qquad \text{where } p_{\min} \in \{10\%,\; 4\%,\; 1.5\%\}$$
   The **70% upper cap** rejects someone picking up the phone or flipping on a room light switch.
4. **Temporal confirmation & cooldown:** Requires **2 consecutive moving frames** (`hits >= 2`) and enforces a **30-second cooldown** (`PAUSE_MS`).

### 5.2 Low-Light Capture & Frozen-Frame Protection
- **4:3 aspect selection:** Smartphone sensors are natively 4:3; cropping to 16:9 loses vertical headroom/footroom in a crib. `Camera.kt` scores candidate resolutions by Manhattan distance to `1024×768` plus a **300-pixel penalty** for non-4:3 ratios.
- **Brighter in the dark (`boost`):** Selects the Camera2 AE target FPS range with the **lowest minimum FPS** (allowing longer sensor integration/shutter times) combined with maximum hardware AE exposure compensation.
- **Orientation hysteresis:** Rotations only snap to a new 90° quadrant once device tilt moves > **55°** from the current orientation, preventing jitter when the phone is propped up near 45°.
- **Frozen-frame guard:** Both native apps and `/watch` monitor incoming decoded video frames (`framesDecoded` in WebRTC stats). If no new frame is decoded for **> 5 seconds**, the UI actively covers the frozen frame with a warning so a dead camera never impersonates a still, sleeping child.

---

## 6. Reliability, Failure Diagnosis & Escalation

Implementation: [`Alarms.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Alarms.kt), [`Backup.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Backup.kt), [`Escalation.kt`](../android/protocol/src/main/kotlin/monster/hexe/schlummerfunk/protocol/Escalation.kt), [`Awake.kt`](../android/app/src/main/kotlin/monster/hexe/schlummerfunk/monitor/Awake.kt).

### 6.1 Heartbeat, LinkWatch & Causal Fault Localization
Both phones exchange `hb` messages every 2 s over `live`. On the parent phone, **received audio packets are required alongside heartbeats** — a live data channel with dead audio still counts as silence.
- `LinkWatch` transitions: `WAITING` (grace period `max(alarmMs, 60 s)` on initial connect) → `OK` → `WARNING` (`warnMs`, default 10 s) → `LOST` (`alarmMs`, default 30 s).
- When a link weakens, `Signaling.setUrgent()` accelerates server pings and `Fault.of(network, server, baby)` localizes the break using signals observed within the last `RECENT_MS = 12 s`:
  - Baby answered recently → **`BETWEEN`** (media blocked between phones)
  - Local network down → **`HERE`** (parent phone offline)
  - Server answered recently → **`THERE`** (baby phone offline)
  - Otherwise → **`UNKNOWN`**

### 6.2 Alarm Lifecycle, Hysteresis & Watchdog
- **`AlarmBook`:** Classifies 16 `AlarmReason` values along four orthogonal traits: `urgent` (rising alarm vs. chime), `repeats` (re-rings 5 min after silence if condition persists), `brief` (auto-silences after 20 s), and `reminds` (re-chimes every 10 min until explicitly confirmed).
- **Hardware hysteresis:**
  - `BatteryWatch`: Alerts once per crossed threshold (**20%, 10%, 5%**), never while charging, resetting only when charging or above **25%** (5% hysteresis band prevents oscillation around 20%).
  - Thermal protection (`readPower`): Flags `hot` at **≥ 45.0 °C** (or `THERMAL_STATUS_SEVERE`) and only clears below **42.0 °C** (3 °C hysteresis).
- **`PlayWatch` (Active Playback Proof):** Verifies that the parent phone's audio renderer is actually outputting frames when audio is expected. After 5 s without playback progress it restarts the audio stack (max once every 30 s); after 10 s of unresolved failure it triggers an urgent `PLAYBACK` alarm.
- **`Watchdog` (Process-Death & Hang Recovery):** The monitor service runs in a dedicated Android process (`:monitor`) holding a partial wake lock and Wi-Fi lock, and feeds a system `AlarmManager` dead-man's switch every **30 s** with a **90 s** deadline (`setExactAndAllowWhileIdle`). If Android kills the process or the monitor loop deadlocks (verified after a 4 s re-check in `WatchdogReceiver`), the receiver kills the hung process and schedules an immediate 2 s restart.

### 6.3 Contact Escalation State Machine (`Escalation`)
- Ignores brief pauses up to **`GAP_MS = 60 s`** (a baby catching its breath doesn't reset the timer).
- Waits `delayMs` (1–15 min) of continuous unconfirmed problem before firing attempt `0`, then repeats every `repeatMs` (2–30 min), rotating through configured contacts modulo contact count.
- **Anti-spam cap:** After **`MANY = 6`** attempts, repeat spacing automatically backs off to at least **`LONG_PAUSE_MS = 30 min`**.
- **Delivery failure fast-retry:** If all channels fail to deliver (`failed()`), the next retry pulls forward to **`RETRY_MS = 60 s`**.

---

## 7. Server & Open-Relay Fairness Engine

Implementation: [`server/relay.go`](../server/relay.go), [`server/limits.go`](../server/limits.go), [`cloudflare/src/relay.js`](../cloudflare/src/relay.js).

Operating a public WebRTC TURN relay is notoriously risky because open TURN servers can be abused as anonymous UDP proxies or run up runaway bandwidth bills. schlummerfunk solves both structurally.

### 7.1 Zero-Port Internal-Only TURN (`relayNet`)
Instead of allocating real OS UDP sockets to the public internet, `server/relay.go` implements Pion TURN's `RelayAddressGenerator` as an **in-process virtual network (`relayNet`)**:
- Allocations live purely in a Go map keyed by virtual port (`10000..65535`) with a 256-packet non-blocking channel.
- `WriteTo()` only delivers packets to **another active allocation inside the same process** — packets addressed to any external internet or LAN IP are silently dropped.
- **Consequences:** (1) The relay cannot proxy traffic to third parties or scan internal networks; (2) Only port `3478` (and optional TLS `5349`) needs to be open on the host firewall — zero ephemeral media port ranges.

### 7.2 Packet-Size Audio Prioritization & Adaptive 4-Level Degradation
For unkeyed users on an open relay (`SF_RELAY_OPEN=true`), `Limits` classifies every packet by payload size (assuming `+50 B` IP/UDP/TURN header overhead) without decrypting SRTP:
- **Small packets (`≤ 300 B`, Opus audio / RTCP / ICE):** Routed through a dedicated high-priority per-connection token bucket (`256 kbit/s`) and per-source-prefix bucket (`/32` for IPv4, `/64` for IPv6; `5000 kbit/s` normal, `1000 kbit/s` after daily IP quota).
- **Large packets (`> 300 B`, video frames):** Routed through a separate `big` token bucket whose rate dynamically steps down across **4 degradation levels**:

| Level | App Video Cap | Server `big` Rate | Trigger |
|---|---|---|---|
| `0` — Full | 1000 kbit/s | 2000 kbit/s | Normal |
| `1` — Small picture | 300 kbit/s | 450 kbit/s | Load > 80% (step 1) or Day ≥ 100% of daily budget |
| `2` — Sound only | 0 kbit/s | 20 kbit/s (control) | Load > 80% (step 2), Day ≥ 200% budget, Month ≥ 90%, or IP daily cap reached |
| `3` — Off | 0 kbit/s | 0 | Day ≥ 500% budget or Month ≥ 100% |

Every 5 seconds, `Limits.tick()` evaluates two independent controllers and takes `max(loadLevel, budgetLevel)`:
1. **Real-time bandwidth hysteresis (`load`):**
   - Above **80%** of `SF_RELAY_MAX_MBIT`, steps down 1 level every **15 s** (capped at `levelSound` so active audio keeps flowing). Above **100%**, stops admitting new unkeyed allocations.
   - Steps back up 1 level only after staying continuously below **50%** for **5 minutes (`300 s`)**, preventing oscillation.
2. **Dynamic remaining-month budget pacing (`budgetLevel`):**
   At each tick (UTC), computes today's fair share from what remained at the start of the day:
   $$B_{\text{day}} = \frac{M_{\text{limit}} - (M_{\text{used}} - D_{\text{used}})}{\text{days\_left\_in\_month}}$$
   - Today $\ge 100\%\,B_{\text{day}}$ → small picture; $\ge 200\%\,B_{\text{day}}$ → sound only; $\ge 500\%\,B_{\text{day}}$ → off until midnight UTC.
   - Month $\ge 90\%\,M_{\text{limit}}$ → sound only; $\ge 100\%\,M_{\text{limit}}$ → off until next month.
   - **Result:** A single heavy day or abuse spike can never exhaust the entire month's budget, and **keyed family phones** bypass all rate/daily limits completely while their traffic is still accounted for in the persisted atomic `relay.json` state file.

---

## Further Reading

- [Wire Protocol Specification](../protocol/PROTOCOL.md) & [Cryptographic Test Vectors](../protocol/vectors.json)
- [Design & Plan](PLAN.md)
- [Privacy Architecture](PRIVACY.md)
- [Deploying Your Own Server](../DEPLOY.md) & [Cloudflare Worker Deployment](../cloudflare/README.md)
