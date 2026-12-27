# schlummerfunk protocol, version 1

Two devices share a **pair key** (32 random bytes). Everything else is derived from it.
`HKDF(key, info)` is HKDF-SHA256 with an empty salt and 32 bytes of output.
base64 is standard with padding, base64url is URL-safe without padding. Test vectors: [`vectors.json`](vectors.json).

## Derived values

| Name | Derivation |
|---|---|
| server topic | hex of the first 16 bytes of `HKDF(key, "sf1 server-topic")` |
| LAN topic | hex of the first 16 bytes of `HKDF(key, "sf1 lan-topic")` |
| baby → parent key | `HKDF(key, "sf1 baby-to-parent")` |
| parent → baby key | `HKDF(key, "sf1 parent-to-baby")` |

The LAN topic differs from the server topic, so somebody who sniffs the Wi-Fi learns nothing
that is usable on the server.

## Envelope

`base64(nonce[12] || AES-256-GCM(key, nonce, plaintext, aad))`, `aad` = topic in ASCII.
Whatever does not decrypt is dropped. On the LAN the connection is closed as well.

The plaintext is a JSON object (a *signal*). Unknown fields and unknown `k` values must be ignored.

| Field | Meaning |
|---|---|
| `k` | kind: `hello`, `offer`, `answer`, `cand`, `restart`, `bye`, `ask`, `snd` |
| `v` | highest protocol version the sender supports; `min` is the lowest |
| `sid` | random session id of the sender |
| `to` | session id of the receiver; all kinds but `hello` and `ask` with another `to` are dropped |
| `name` | device name (`hello`, `offer`) |
| `re` | `offer`: number of the offer; `answer`: number of the offer it answers |
| `sdp` | `offer`, `answer` |
| `cand`, `mid`, `mline` | `cand`: one ICE candidate |

Devices use `min(v, peer v)`. If that is below either side's `min`, both show "please update".

## Session

1. The parent sends `hello` with a new `sid`, and repeats it until it gets an `offer`.
2. The baby creates a peer connection and sends `offer`. An older session of this pair ends only when the `answer` arrives:
   a `hello` alone could be a recorded old one, an `answer` names the new session of the baby.
   A repeated `hello` with a known `sid` makes the baby repeat its current offer.
3. The parent sends `answer`; both sides send `cand`.
4. To repair a session the parent sends `restart`; the baby sends an `offer` with an ICE restart.
   If this does not help, the parent starts again with a new `sid`.
5. `bye` says that the baby phone has ended the session, or does not know it (any more). The parent starts again with a new `sid`.
   `why: "user"` means that somebody has stopped the monitoring on purpose: the parent phone gives a gentle hint instead of an alarm.

Signals may arrive through the LAN and the server at the same time. The receiver ignores duplicates:
every signal has a counter `n` that grows within a `sid`, and a pair (`sid`, `n`) is handled once.

After the end of a connection a client waits before it connects to the server again: a random time between half and all of a pause that
doubles from 2 to 15 seconds, so that not all phones return in the same moment.

The offer always has, in this order: audio (sendrecv), video (sendonly from the baby) and data.
Tracks are attached and detached without renegotiation. The DTLS fingerprints travel inside
the envelope, so the server cannot get between the devices.

## Emergency path

If the parent phone has received no sound over WebRTC for 6 seconds, it asks for it in the envelope, through LAN and server. It goes on trying to repair the session, after three
attempts in vain only once a minute, or when something has changed (network, servers, the baby phone came back). It ends the emergency path by no longer asking, but only after WebRTC has worked steadily for 8 seconds: single packets that get through must not switch it off.

1. parent → baby `ask`, every 2 seconds: `sid` is a random id for this interruption, `n` counts from 1, `to` is the `sid` of the baby phone's `snd`, missing until it is known,
   `re` is the highest `n` of the `snd` messages that have arrived.
2. If `to` is not the current id, the baby phone answers with one `snd` without content (at most two per second). So a recorded `ask` switches nothing on. The parent then asks again at once.
   As soon as another `sid` asks validly, the one before is refused for good.
3. baby → parent `snd`, every second until 8 seconds after the last valid `ask`: `sid` (another id after every pause), `to`, `n` counts, `re` is the `n` of the last `ask`,
   `live`: list of the messages that the `live` channel would carry, oldest first, `opus`: base64 of Opus packets, each with its length before it (2 bytes, big endian).
   Every packet has 20 ms, one channel; at most 100 in a message. A phone without an encoder for Opus (some with Android 10) sends `adpcm` instead: the same with packets of
   163 bytes, IMA ADPCM with 16 kHz: first sample (2 bytes, big endian), index of the step (1 byte), then 4 bits for each of the 320 samples, the earlier one in the higher bits.

If the oldest `snd` that `re` does not confirm is more than 2 seconds old, or five with sound are not confirmed, the connection is too slow. The baby phone then leaves out
the sound, but not `live`, until it has caught up: everything would arrive too late otherwise.

The parent drops a `snd` whose `n` has not grown, or whose `re` names no `ask` of the last 8 seconds: a recorded or late message must not look like a quiet baby.
Both check `n` themselves, because these messages would push others out of the list of known (`sid`, `n`).
A baby phone that does not know `ask` ignores it. Browsers get nothing this way.

## Data channels

All are pre-negotiated. Messages are JSON with a kind `k`.

**`live`** (id 0, unordered, no retransmits)

| `k` | Direction | Content |
|---|---|---|
| `hb` | both, every 2 s | `n` counter, `bat` percent, `chg` charging, `hot`, `mic` (`ok`, `silent`, `dead`), `video`, `sound`, `lim` (optional: a busy relay limits the picture to this many kbit/s, 0: only sound), `lit` (night light in percent), `vis` (the app is on the screen, so that the light can be seen) |
| `lvl` | baby → parent, 4/s | `db`: loudest 20 ms since the last message, dBFS; `snd`: recognised kind of sound (`cry`, `dog`, … `unknown`), missing while undecided; `oth`: true if it is certainly not the baby; `flr`: only while a soothing sound plays, dBFS: anything quieter may be that sound and is no reason for an alert |

**`ctl`** (id 1, reliable, ordered)

| `k` | Direction | Content |
|---|---|---|
| `want` | parent → baby | complete wish: `video`, `motion`, `motionLevel`, `torch`, `boost`, `camera` (`back`, `front`) |
| `talk` | parent → baby | `on` |
| `sound` | parent → baby | `on`, `name` (`white`, `pink`, `brown`; `file`: the one with the id `file`, or else the one chosen on the baby phone; `app`: the music app that played last; `link`: opens the https address `link`; `next`: next song of the app), `volume` 0–100 percent of the phone's volume, `minutes` (0 = endless) |
| `light` | parent → baby | night light with the screen: `volume` 0–100 percent of brightness (0 = off), `minutes` (0 = endless). Only if `caps` had `light` |
| `get` | parent → baby | asks for the photo with the id `file` |
| `delete` | parent → baby | removes the stored sound `file` |
| `caps` | baby → parent | `videoAllowed`, `hasFile`, `name` and `symbol` (an emoji) of the baby, `photo` (id), `files` (stored sounds: `id`, `name`; missing if none can be stored), `loud` (other apps can make a sound), `gaps` (what "do not disturb" lets through: `calls`, `contacts`, `favourites`, `repeated`, `messages`, `reminders`, `other`), `alarmAt` (next alarm clock of the phone, Unix ms), `light` (there is a night light), `relayKey` (only one that the server accepts; the parent phone uses it if it has no working one) |
| `event` | baby → parent | `name` (`motion`, `videoOff`, `soundFailed`) |

**`file`** (id 2, reliable, ordered). A file is announced by the text `{"k":"file","id":…,"kind":"sound"|"photo","name":…,"size":…}`, followed by its
content in binary messages of at most 16 000 bytes. The id is the SHA-256 of the content in lower-case hex. The receiver answers `{"k":"done","id":…,"ok":true}` when
it is complete and correct, `false` if it was refused or damaged. One file at a time in each direction. A phone sends files only after `files` was present in `caps`, or if asked with `get`.

## Server connection

WebSocket `/v1/ws`, JSON text messages with a type `t`.

| Client → server | |
|---|---|
| `{"t":"join","topic":…,"role":"baby"\|"parent"}` | the newest connection owns the role in a topic |
| `{"t":"leave","topic":…}` | |
| `{"t":"msg","topic":…,"data":…}` | forwarded to the other role |
| `{"t":"ice","relayKey":…}` | asks for ICE servers; `relayKey` is optional |
| `{"t":"ping"}` | at least every 60 s |

| Server → client | |
|---|---|
| `{"t":"welcome","v":1,"others":["wss://…"]}` | `others` (optional): at most two servers that take over if this one fails. The client stores them and uses all servers at the same time, with the same topics and relay key. Only the server that the pair was made with may name others |
| `{"t":"peer","topic":…,"online":true}` | the other role came or went |
| `{"t":"msg","topic":…,"data":…}` | |
| `{"t":"ice","servers":[{"urls":[…],"username":…,"credential":…}],"relay":true,"ttl":86400,"video":1000}` | `video` only without an accepted key, on a relay that is open for everybody: what each phone may send for the picture, in kbit/s. 0: only sound. With `"relay":false` that relay has nothing left at the moment |
| `{"t":"relay","relay":true,"video":300}` | this has changed. The client asks for ICE servers again if `relay` has changed |
| `{"t":"ice",…}` without being asked | other servers from now on, for example because a relay has failed |
| `{"t":"pong"}` | |
| `{"t":"error","code":…}` | `bad-message`, `too-many-topics`, `rate-limited`, `bad-relay-key`, `replaced` |

The relay is a TURN server, but its relayed addresses exist only inside the server: they reach other relayed addresses of the same server and nothing else.
Both phones therefore need a relay. Without a key, packets of up to 300 bytes (sound) go first; larger ones are dropped above the limit.

## LAN connection

While monitoring or pairing, the baby phone listens on a TCP port and announces it by DNS-SD as
`_sfk1._tcp` with a random instance name. Messages are one JSON object per line, at most 64 KiB.
The client sends `join` with the LAN topic, then both sides exchange `msg` as above. The baby
closes connections with an unknown topic, or without a valid envelope within 5 seconds.

## Pairing

The QR code holds `schlummerfunk://pair?d=` + base64url of

`{"v":1,"s":base64url(secret[32]),"exp":unix seconds,"name":…,"server":"wss://…","relayKey":…,"lan":["192.0.2.7:47113"],"pk":base64url(SHA-256(baby's pub))}`

It is valid for 5 minutes and for up to four devices. The secret is used like a pair key (topics, envelope),
with these signals:

1. parent → baby `pair-req`: `pub`, `name`. `pub` is an ephemeral P-256 key (base64, X.509 SubjectPublicKeyInfo).
2. Both phones show `PBKDF2-HMAC-SHA256(pk || parent's pub, secret, 20000 rounds, 32 bit) mod 10^6` as six digits.
   The baby phone asks its user to compare them and to confirm the name.
3. baby → parent `pair-ok`: `pub`, `name`, or `pair-no`. The parent ignores a `pub` that does not match `pk`.
4. Both compute `pairKey = HKDF(ECDH || secret, "sf1 pair-key")` and forget the secret.

The ephemeral keys make sure that a photo of the QR code does not reveal the later traffic.
`pk` and the digits make sure that somebody with a photo cannot get between the phones during pairing either.
The relay key, however, is readable for everybody who sees the code.

### Browsers that only watch

Here the browser shows the code: `schlummerfunk://watch?d=` + base64url of `{"v":1,"s":…,"exp":…,"name":…,"server":"wss://…","pk":base64url(SHA-256(browser's pub))}`.
It joins the topic of the secret as `parent` and repeats `pair-req` until the baby phone, which has scanned the code, answers with `pair-ok`. The baby phone accepts only the `pub` that
matches `pk`. Nobody compares digits: the baby phone has seen the key of the browser itself, and the browser gets an answer only from somebody who has seen its screen.
The code shows nothing but this browser's wish to watch, so a photo of it is of use only to somebody who wants to show their own baby phone there.

After that a browser is like a parent phone with fewer rights: of its `ctl` messages only `video` in `want` has an effect, it cannot send files, and `caps` contains only `videoAllowed` and `name`.
