# Privacy

- Sound and video go from phone to phone, encrypted end to end. They are never recorded or stored.
- There is no account, no advertising, no analytics and no crash reporting.
- **On the phones:** settings, pair keys (encrypted) and an activity log of the last 14 days. Uninstalling the app removes them. They are excluded from backups.
- **On the server** (default: `schlummerfunk.hexe.monster`): while the app is running, the server knows the IP addresses of the phones and which two
  phones belong together. This is kept in memory only and is gone when the connection ends. It cannot read the content.
  If a relay is used, encrypted sound and video pass through it.
- **GitHub:** at the start the app asks GitHub for the latest version. This tells GitHub your IP address. It can be switched off in the settings.
- The technical report leaves the phone only if you share it yourself.

You can run [your own server](../DEPLOY.md), or none at all on a local network.
