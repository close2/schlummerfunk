<img src="assets/icon.svg" width="64" height="64" alt="">

# schlummerfunk

An open source baby monitor for two (or more) phones.

- **Local first.** Works on your Wi-Fi or a phone hotspot, without internet.
- **Private.** Pairing by QR code, end-to-end encrypted, no account, no analytics, no recording in a cloud.
- **Tells you when it breaks.** If the connection or the microphone fails, an alarm starts quietly and rises. Smaller problems only chime.
- **Gentle.** Night light, soothing sounds and talking from the other room; noise that is no baby can be ignored.
- **Fits in.** Watch on a computer or TV in the browser, connect Home Assistant, or let it call grandma if you do not react.
- **Self-hostable.** The small server only helps two phones find each other. An optional relay needs your own key, or is open for everybody within limits.

> **Not a medical device.** schlummerfunk does not monitor breathing or health and does not
> replace supervision by an adult. Keep phones and charging cables out of the child's reach.

Status: early development. Android first (10 or newer). The [iPhone app](ios) is written and compiles, but has not run on a phone yet.

| Path | Content |
|---|---|
| [`android/`](android) | Android app (Kotlin, Compose, WebRTC) |
| [`ios/`](ios) | iPhone app (Swift, SwiftUI, WebRTC) |
| [`cloudflare/`](cloudflare) | What the phones need from the internet, on Cloudflare's services. Optional, instead of `server/` |
| [`server/`](server) | Signaling, STUN and optional relay, for your own machine (Go). The default server runs it |
| [`tools/testphone/`](tools/testphone) | The other phone in a browser, for trying an app with one phone |
| [`protocol/`](protocol) | Wire protocol and test vectors |
| [`DEPLOY.md`](DEPLOY.md) | What your own server expects from its environment |
| [`docs/PLAN.md`](docs/PLAN.md) | Design and plan |
| [`docs/TESTING.md`](docs/TESTING.md) | Overnight test checklist |

## Build

```sh
cd server  && go test ./... && go build -o schlummerfunk-server .
cd cloudflare && npm ci --ignore-scripts && npm test     # needs Node.js 22.19
cd android && ./gradlew test assembleDebug     # needs JDK 21 and the Android SDK
cd ios/Protocol && swift test                  # the iPhone app itself needs a Mac, see ios/README.md
```

## License

[Apache-2.0](LICENSE)
