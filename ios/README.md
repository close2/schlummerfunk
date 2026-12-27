# schlummerfunk for iPhone

The same baby monitor as the [Android app](../android), in Swift. An iPhone and an Android phone work together in either
role, because both speak [the same protocol](../protocol/PROTOCOL.md).

**Status: written without an iPhone.** GitHub's Mac runs the protocol tests (also against the real server) and compiles the app
for the simulator. Nobody has run it on a phone yet. Everything that needs real hardware is listed under
[What still has to be tried](#what-still-has-to-be-tried).

| Path | Content |
|---|---|
| [`Protocol/`](Protocol) | Swift package: messages, encryption, pairing, signaling over server and local network, alarm logic. Tested with the vectors and the cases of the Android app. |
| [`App/Sources/Connection`](App/Sources/Connection) | WebRTC session, audio settings, camera |
| [`App/Sources/Monitor`](App/Sources/Monitor) | Baby phone, parent phone, alarms, sounds, messengers, the engine that holds it together |
| [`App/Sources/UI`](App/Sources/UI) | SwiftUI screens |
| [`tools/`](tools) | Makes the texts from those of the Android app |
| [`project.yml`](project.yml) | The Xcode project, for [XcodeGen](https://github.com/yonaskolb/XcodeGen) |

## Build

On a Mac with Xcode 16 or newer:

```sh
brew install xcodegen
cd ios
python3 tools/strings.py      # English and German texts from android/app/src/main/res
xcodegen generate             # makes Schlummerfunk.xcodeproj
open Schlummerfunk.xcodeproj  # choose your team under Signing & Capabilities, then run on a phone
```

Run both commands again after pulling: the project and the texts are not in the repository.

```sh
cd ios/Protocol && swift test                                   # logic only, also runs on Linux
SF_TEST_SERVER_BINARY=/path/to/schlummerfunk-server swift test  # also through a real server
```

The simulator has no camera and no usable microphone, so it only shows the screens. Two real phones are needed for everything else.

## TestFlight from GitHub

[`ios-release.yml`](../.github/workflows/ios-release.yml) builds, signs and uploads to App Store Connect. Run it by hand
(Actions → ios-release → Run workflow); it does nothing until these exist under Settings → Secrets and variables → Actions:

| Secret | What |
|---|---|
| `IOS_TEAM_ID` | Team ID of the Apple developer account (10 characters, Membership page) |
| `IOS_ASC_KEY_ID` | Key ID of an App Store Connect API key (Users and Access → Integrations → App Store Connect API). The key needs the role **Admin**, because Xcode creates the certificate and the profile with it. |
| `IOS_ASC_ISSUER_ID` | Issuer ID from the same page |
| `IOS_ASC_KEY_P8` | Content of the downloaded `AuthKey_….p8` file |

| Variable (optional) | What |
|---|---|
| `IOS_BUNDLE_ID` | Bundle identifier, if `monster.hexe.schlummerfunk` cannot be registered in that account |

Before the first upload, create the app once in App Store Connect (My Apps → +) with that bundle identifier.
The capability “Time Sensitive Notifications” is switched on for the identifier automatically.

## What an iPhone does not allow

| Android app | iPhone app |
|---|---|
| Calls and sends SMS by itself | Not possible. Only Telegram, ntfy, Matrix, WhatsApp and Signal. |
| Own “do not disturb” profile on the baby phone, warns about alarm clocks | Not possible. The night check asks to switch on a focus or flight mode. |
| Sets the media volume for alarm, voice and sounds | Not possible. Volumes are a share of what is set on the phone; the night check looks at it. |
| Camera with the screen off | Only while the app is on the screen. The night screen keeps it there, black. |
| Starts and pauses other music apps on the baby phone | Not possible. Generated noise and files sent by the parents work. |
| Runs as a service, restarts after a crash, alarm by a watchdog | The app keeps itself alive by recording (baby) or playing (parent). If iOS stops it anyway, a message of the system appears about a minute later; on the parent phone it rings. It cannot restart by itself. |
| Opens a port on the router | Not done. |
| Repeats its announcement in the local network while a phone is missing | Not needed: the system of the iPhone announces it all the time. |
| Recognises sounds with YAMNet and can ignore dogs, traffic and weather | Names sounds with Apple's classifier, but never marks one as “certainly not the baby”. A parent iPhone still honours that mark from an Android baby phone. |
| Looks for updates | Left to TestFlight and the App Store. |

## What still has to be tried

Written from the headers of the WebRTC build and Apple's documentation, never run. One iPhone is enough for most of it:
[`tools/testphone`](../tools/testphone) plays the other phone in a browser on a Mac or PC.

- Sound from baby to parent, in the foreground and behind the lock screen, over a whole night.
- That the baby phone's microphone runs without the system's voice processing (quiet sounds must arrive), and that the level meter moves.
- That the parent phone needs no microphone permission until “Hold to talk”, and that talking works.
- Picture, light, front camera, motion alert; what happens to the picture when the baby phone is locked.
- Local network: the permission question, finding each other without internet.
- The emergency path: block UDP in the router, or use two networks without a relay. Sound must arrive about a second late in both roles, also behind the lock screen. Connect headphones and take them off again; during a phone call the alarm must say that this phone cannot play, and afterwards the sound must return.
- Alarm tones, their volume, the alarm with headphones connected, the message after the app was stopped.
- Night light: the baby phone glows red without waking anybody, and the brightness of the screen is as before afterwards. The parent's night screen brightens slowly.
- A browser or TV at `https://<server>/watch` (needs the server of version 0.1.13): scan its code with the baby phone, picture and sound arrive, parent phones go on undisturbed.
- A picture that stands still is covered, and the camera of the baby phone starts again. The picture is 4:3.
- Smart home: MQTT to `homeassistant.local` and a webhook with `http://` in the own network.
- Phone calls, Siri and alarm clocks interrupting the audio, and that it comes back afterwards.
- An iPhone with an Android phone in both directions.

[`docs/TESTING.md`](../docs/TESTING.md) has the checklist for a night.
