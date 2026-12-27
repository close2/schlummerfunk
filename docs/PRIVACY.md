# Privacy

- Sound and video go from phone to phone, encrypted end to end. They are never recorded or stored.
- There is no account, no advertising, no analytics and no crash reporting.
- **On the phones:** settings, pair keys (encrypted) and an activity log of the last 14 days. Uninstalling the app removes them. They are excluded from backups.
- **Baby phone:** name, picture and sent sound files are stored on the paired phones and travel encrypted end to end, like the sound.
- **Calls and messages** to other people are off until you enter somebody. They contain the name of the baby or phone and what has happened,
  never sound or pictures. This app does not encrypt them end to end: your phone company, Telegram, WhatsApp's owner Meta or the service CallMeBot, the Matrix server, the ntfy server or your Signal server can read them.
  The app sees only the contact you choose, not the address book.
- **On the server** (default: `schlummerfunk.hexe.monster`): while the app is running, the server knows the IP addresses of the phones and which two
  phones belong together. This is gone when the connection ends, and there is no log of it. The server cannot read the content.
- **Cloudflare:** the default server runs on Cloudflare's services, and phones ask Cloudflare's STUN server (`stun.cloudflare.com`) for their public address.
  So Cloudflare sees what the server sees. The part that connects the phones runs in the EU; Cloudflare receives the connections at a location near the phone.
- **Relay:** sound and video normally go directly from phone to phone. If that is impossible and the server offers a relay, they pass through it, encrypted end to end.
  The relay of the default server is Cloudflare's. If it is open for everybody, the server keeps for one day which access belongs to which internet connection,
  under a scrambled name instead of the IP address, to lock out misuse. After a wrong relay key it remembers this name for up to ten minutes, against guessing.
- **Other servers:** with your own server you decide whether Cloudflare is involved. To share a free relay fairly, it counts for one day, in memory only,
  how much each IP address has used.
- **Watching in a browser** happens only with browsers that the baby phone has allowed by scanning their code. The connection is encrypted end to end,
  but the page comes from the server, so you have to trust its operator, and Cloudflare for the default server, not to change the page. The browser remembers the key until you press "Remove" there.
- **Smart home:** off until you set it up. Then the phone sends the name of the baby, the state of the connection, noise, crying, movement and battery to the address you enter
  (MQTT broker or webhook). No sound or pictures. In the local network this may be unencrypted.
- **GitHub:** at the start the app asks GitHub for the latest version. This tells GitHub your IP address. It can be switched off in the settings.
- **Sound recognition** runs on the baby phone itself. No sound is sent anywhere for it. The parent phone keeps a list of what was recognised ("dog", "crying") for two weeks.
- The technical report leaves the phone only if you share it yourself.

You can run [your own server](../DEPLOY.md) or [your own copy at Cloudflare](../cloudflare/README.md), or none at all on a local network.
