# Privacy

- Sound and video go from phone to phone, encrypted end to end. They are never recorded or stored.
- There is no account, no advertising, no analytics and no crash reporting.
- **On the phones:** settings, pair keys (encrypted) and an activity log of the last 14 days. Uninstalling the app removes them. They are excluded from backups.
- **Baby phone:** name, picture and sent sound files are stored on the paired phones and travel encrypted end to end, like the sound.
- **Calls and messages** to other people are off until you enter somebody. They contain the name of the baby or phone and what has happened,
  never sound or pictures. This app does not encrypt them end to end: your phone company, Telegram, WhatsApp's owner Meta or the service CallMeBot, the Matrix server, the ntfy server or your Signal server can read them.
  The app sees only the contact you choose, not the address book.
- **On the server** (default: `schlummerfunk.hexe.monster`): while the app is running, the server knows the IP addresses of the phones and which two
  phones belong together. This is kept in memory only and is gone when the connection ends. It cannot read the content.
  If a relay is used, encrypted sound and video pass through it. To share a free relay fairly, the server counts for one day, in memory only,
  how much each IP address has used.
- **Cloudflare:** the default server is reached through Cloudflare, and phones ask Cloudflare's STUN server (`stun.cloudflare.com`) for their public address.
  So Cloudflare also sees the IP addresses of the phones, when they are connected and which two belong together. It cannot read the content,
  and sound and video do not pass through it. With your own server you decide whether Cloudflare is involved.
- **GitHub:** at the start the app asks GitHub for the latest version. This tells GitHub your IP address. It can be switched off in the settings.
- **Sound recognition** runs on the baby phone itself. No sound is sent anywhere for it. The parent phone keeps a list of what was recognised ("dog", "crying") for two weeks.
- The technical report leaves the phone only if you share it yourself.

You can run [your own server](../DEPLOY.md), or none at all on a local network.
