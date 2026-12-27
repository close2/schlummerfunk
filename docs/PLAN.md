# Design and plan

## Principles

1. **Never fail silently.** Every interruption of the connection either heals within 30 seconds or raises an alarm.
2. **Local first.** No internet, account or push service is needed on the same network.
3. **The server knows nothing.** It sees IP addresses and timing, never sound, video or keys.
4. **Always visible.** The baby phone shows that it is monitoring, and who listens or watches.

## Parts

| Part | Technology |
|---|---|
| Android app (10 or newer), `monster.hexe.schlummerfunk` | Kotlin, Compose, WebRTC, no Google services |
| `android/protocol` | pure Kotlin: messages, encryption, connection and alarm logic, tested without a phone |
| `android/app` | service in its own process (`monitor`), WebRTC (`connection`), user interface (`ui`) |
| Server | Go: signaling, STUN, optional relay. See [DEPLOY.md](../DEPLOY.md) |
| The same at Cloudflare (optional) | Worker, Durable Object, STUN, optional relay. No machine to look after. See [cloudflare/](../cloudflare/README.md) |
| iPhone app (16 or newer), [`ios/`](../ios) | Swift, SwiftUI, WebRTC. Shares [the protocol](../protocol/PROTOCOL.md), its test vectors and the texts, not code. [What an iPhone does not allow](../ios/README.md#what-an-iphone-does-not-allow) |

## Connection

LAN and server are tried at the same time. ICE picks the best path: local, IPv6, direct IPv4, a port opened
on the router (opt-in), relay (with the server owner's key, or open for everybody within limits). After a network change the session is repaired by an ICE restart, then rebuilt.
Retrying never stops; the longest pause is 15 seconds. Pauses before connecting to a server are random, so that not all phones return at once.

If WebRTC does not get through for 6 seconds, for example in a network without UDP and without a relay, the sound takes an **emergency path**: Opus in the encrypted messages
that otherwise set up the connection, over server and LAN. It is about a second late and needs 50 kbit/s (120 if a phone with Android 10 has no encoder for Opus). No picture, no talking, no remote control. The parent phone
says so, and changes back when WebRTC has worked steadily for 8 seconds. If the connection is too slow, parts of the sound are left out rather than arriving too late. Every message proves that it is new, so a server cannot play an old quiet night to the parents.

## Alarms on the parent phone

Heartbeat every 2 s: warning after 10 s without one, alarm after 30 s. Missing audio packets count like a missing heartbeat.
The alarm says whose network has failed, if that is known: this phone has no network; the server answers here, but the baby phone does not; or the baby phone answers and only its sound is missing.
Also: silenced or dead microphone, low battery on either phone, unplugged charger, overheating.
The alarm must not wake the baby without need. Only a lost connection, a dead microphone and an overheated phone ring the real alarm,
which rises from quiet to the volume set in the app within 30 s. Batteries and the like chime softly. A baby phone that
was stopped on purpose, or was never found since the start, chimes for 20 s only.
If the parent phone cannot play sound any more, audio is started again; if that does not help, it alarms. A volume of zero gives a soft hint.
If the system ends the parent app, Android usually starts it again within seconds. If not, or if the app hangs, a watchdog in the
system alarm manager starts it after at most 90 seconds, later if exact alarms are not allowed. If Android forbids starting, a
notification chimes until somebody taps it. This needs the exception from battery optimisation to be reliable.

## Calling and writing

If nobody silences the alarm on the parent phone for some minutes, it calls or writes to somebody else. The baby phone does the same if it gets loud, its
microphone fails or its battery runs low while no parent phone is connected, also if none was ever paired. Attempts are at least some minutes apart, rare after the sixth,
and call one person after the other. Ways: phone call on loudspeaker, SMS, Telegram bot, Matrix, ntfy, own signal-cli server.
A call from the baby phone is set to the lowest call volume, so that the other person does not wake the child. A low battery is only written about.
The parent phone cannot tell whether somebody has answered, so it goes on until the alarm is silenced or over.

## Browsers and TVs

A page of the server shows a code with a one-time secret and the fingerprint of the browser's key; the baby phone scans it. So the usual pairing runs the other way round, and
no digits need to be compared. A browser may do nothing but watch: the baby phone ignores everything else, never passes on the relay key, and does not count it as a parent phone.
The browser keeps its keys in a form that scripts cannot read. It covers a picture that is older than 5 seconds. It does not ring, because browsers fall asleep without notice.

## Smart home

Either phone can report to an MQTT broker (with discovery for Home Assistant) or a webhook. It only sends and takes no orders, so a broken smart home cannot disturb the monitoring.

## Silence on the baby phone

While it watches, the app switches on its own "do not disturb" profile, which lets only alarm clocks and media through. Android combines
all profiles, and the strictest one counts, so exceptions in the user's own profile (favourites, repeated calls) do not ring either.
Where Android has a page for it (Android 15 with later updates, Android 16), the user can edit this profile. Whatever may still ring is shown on both phones.

After a crash the profile stays on and the screen dark until somebody opens the app. Silenced notifications do not light up the screen either (Android 15 or later).

## Alerts while a soothing sound plays

The baby phone measures how loud its own sound is at its microphone, from the quietest moments of the first 30 seconds. Alerts and calls need a noise
that is 8 dB louder, and never more than -20 dBFS. Afterwards that limit can only fall, so long crying never becomes part of the sound.
Playing the room on the parent phone is not affected. "Alerts only" rings as long as the noise lasts, and after a minute with the alarm tone.

## Other music apps

Spotify, YouTube and Audible neither allow nor offer to send their sound to another phone. So the baby phone plays them itself, with its own apps:
the parent phone presses "play", "pause" and "next", or opens a shared link there.

## Noise filter

Single short noises, such as clicks, do not alert unless they come from a person. Louder noise rings sooner. Alerts can be paused until the baby sleeps
(5 minutes of quiet, at most 45 minutes); the connection is watched all the time.

The filter is off until the parents switch it on. The baby phone names sounds with the YAMNet model; the parent phone shows them.
Only dogs, traffic and weather can be ignored, only if two looks in a row are certain and no voice, cry or alarm has more than a trace,
for at most 5 seconds at a time and 10 seconds within two minutes. If recognition is unsure, late or broken, the noise is let through.
Measured before release: 40 recordings of crying babies and 120 of talking children, also at 2 to 5 % of the loudness: none was ever ignored.
Mixed with louder traffic or barking, up to 8 % of the half seconds were.

## Staying awake

- Foreground service with the matching types, partial wake lock, Wi-Fi lock.
- **Night screen:** the app stays visible, dimmed to black, while charging. Then Android neither dozes nor
  sees an idle phone, which also avoids most night-time updates and restarts.
- A check before the night covers permissions, battery settings, update and restart settings, volume and "do not disturb".
- Android does not let an app restart the microphone from the background. After a crash, an update or a reboot the baby phone
  shows "tap to resume", and the parent phone sounds the alarm.
- A parent phone that restarts at night chimes even before it is unlocked. Android lets the app do nothing else until then.

## Order of work

- [x] Repository, protocol
- [x] Server, `DEPLOY.md`
- [x] Pairing, local audio, service
- [x] Alarms, watchdog, night screen, setup check
- [ ] Remote connection (written; not yet tested between two networks)
- [x] Video, talk-back, several devices, sounds, motion alerts, activity log
- [x] Automatic failure tests, test APK
- [ ] Overnight test on Pixel and Samsung, fixes, first release
- [ ] iPhone app (written, compiled and tested in CI as far as that goes without a phone; not yet run on an iPhone)

## Not planned

Accounts, cloud recording, cry recognition by AI, health monitoring.
