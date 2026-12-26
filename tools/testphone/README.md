# Test phone

A pretended second phone, so that **one** real phone is enough to try the apps. It runs in a browser on a Mac or a Linux PC
and plays either the baby phone or the parent phone. It is not a simulation of the app: it speaks the real
[protocol](../../protocol/PROTOCOL.md) through the real server, with the same encryption and a real WebRTC connection.
What it shows is therefore what the phone really sends.

```sh
python3 tools/testphone/testphone.py
```

Nothing has to be installed: Python 3 comes with Xcode on a Mac and with every Linux. The program opens
`http://localhost:8787/` in the browser. Use **Chrome**; keep the tab visible in its own window.

A test tool: it keeps the keys of its pairs unprotected in the browser. Do not watch a real baby with it.

## Why a program and not only a page

A schlummerfunk server accepts a browser only if the page comes from the server itself. `testphone.py` delivers the page
from your computer and passes its connection on to the server, byte for byte. It listens on this computer only.

## The phone is the parent phone

1. On the page choose **baby phone**, press **Start**, then **Show a pairing code**.
2. On the phone: “Parent phone”, “Add a baby phone”, scan the code. Compare the six digits, accept on the page.
3. On the phone start listening.

| Do this on the page | The phone should |
|---|---|
| Sound: *crying* | play it, show the level, raise the noise alert if that is switched on |
| Sound: *this computer's microphone* | let you hear yourself with little delay |
| “says it is” *dog* + *certainly not the baby* | name the sound, and stay quiet if other sounds are filtered |
| battery 5 %, not charging | warn about the battery of the baby phone; unticking *charging* alone: “unplugged” |
| microphone *dead* | warn that the microphone of the baby phone fails |
| *freeze* | warn after the time set on the phone, then ring; recover when you untick it |
| **Vanish without a word** | the same, and find the baby phone again after **Start** |
| **Stop on purpose** | give a gentle hint, no alarm |
| on the phone: picture on | show the test picture with a running clock |
| … then *stands still* | cover the picture with a hint after 5 seconds, and show it again when you untick it |
| on the phone: night light | the log here says “night light: 30 %”; without *app on the screen* the phone says that it cannot be seen |
| Sound: *crying*, on the phone “No noise alerts until the baby sleeps” | stay quiet, and still ring at **Vanish without a word** |
| on the phone: hold to talk | be heard from this computer; the page shows “TALKING” |
| **Report motion** (motion watching on) | raise the motion alert |

Then the things only a phone can fail at: lock it, put the app in the background, switch between Wi-Fi and mobile data,
take a call. The sound must go on, or the phone must ring.

## The phone is the baby phone

1. On the phone: “Baby phone”, “Add a parent phone”.
2. On the page choose **parent phone**, press **Scan with the camera** and hold the phone's code in front of the camera.
   Compare the digits, accept on the phone.
3. Start monitoring on the phone, press **Listen** on the page.

| Look at / do on the page | Expected |
|---|---|
| Connection | `connected` within a few seconds; route `local network` in the same Wi-Fi |
| Sound packets | keep counting, also while the phone is locked for a long time |
| Level and the player | follow what the phone hears |
| Heartbeat | every 2 s: battery, charging, microphone `ok` |
| *picture*, *light*, *brighter*, camera | picture appears, torch goes on, front and back camera switch |
| **Hold to talk** | your voice comes out of the phone |
| **Sound on** (white, pink, brown) | the phone plays it; **Sound off** ends it |
| **Light on** | the screen of the phone glows red, and comes up slowly |
| **Ask for a repair**, **Start a new session** | sound returns within seconds |
| *freeze* | after about 45 s the phone drops this parent phone |
| on the phone: stop monitoring | “stopped on purpose on the baby phone” |
| on the phone: kill the app | `repairing`, then `searching`; back when the app is started again |

## Good to know

- The log at the bottom of the page shows every step. The app keeps a log of its own.
- A page in a browser hides its local addresses until it may use the microphone or camera. If the route is not
  `local network`, choose “this computer's microphone” once (baby) or press “Hold to talk” once (parent).
- Not covered: finding each other in the local network without the server, sending sound files and photos,
  several servers at once.
- A browser that watches is something else: open `https://<server>/watch` and scan its code with the phone as baby phone.
- Baby and parent in two tabs talk to each other as well. [`selftest.js`](selftest.js) does that automatically and checks the page.
