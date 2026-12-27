# schlummerfunk at Cloudflare

An option, not a must: everything that phones need from the internet, without a server of your own. The apps need no change: it speaks the same [protocol](../protocol/PROTOCOL.md)
under the same address as the program in [`server/`](../server).

| Function | Service of Cloudflare | Costs (December 2026, check them) |
|---|---|---|
| Phones find each other (`/v1/ws`) | Worker and one Durable Object | free up to 100 000 requests a day, enough for about 500 phones that are connected day and night |
| Page for browsers (`/watch`) | static assets | free |
| Phones learn their public address | `stun.cloudflare.com` | free |
| Relay, if no direct connection is possible (off until you set it up) | Realtime TURN | 1000 GB a month free, then 0.05 USD per GB |

## Why it needs little care

- There is no machine, no operating system, no certificate and no open port. Cloudflare looks after all of that.
- The running code has **no dependencies**. `wrangler`, in a fixed version, is only the tool that uploads it.
- `compatibility_date` stays as it is: [Cloudflare supports old dates forever](https://developers.cloudflare.com/workers/configuration/compatibility-dates/).
- Nothing is stored that needs a backup, only the current access to the relay, who has had too much of it today, and who has just tried wrong relay keys (scrambled, without IP addresses).

So upload it once and leave it alone. A new upload is needed only for a change you want. **Create the API tokens without an expiry date**, or the relay stops on that day.

## What is safe without any setting

- No relay, so nothing can cost money on the free plan. With a relay: only for phones with your key, and only up to a monthly limit below the free amount.
  If the usage cannot be read for 6 hours, the relay is off.
- If phones cannot connect in any other way, the encrypted sound passes through the Durable Object: about 2.5 messages a second for each pair of phones, together with pings and further attempts of WebRTC, which Cloudflare counts as 450 requests an hour. The Durable Object cannot sleep meanwhile. `MESSAGES_PER_SECOND` is enough for a baby phone with three parent phones that all need this; for more, raise it to 10.
- Limits for each connection and each address, for size and speed of messages, and for wrong keys.
- Other websites cannot use the connection, and the page for browsers loads nothing from elsewhere.
- No request log. The log has only errors of the service, without addresses of phones. The part that knows who is connected runs in the EU.
- Only one address: no `workers.dev`, no previews.
- GitHub has no access to your Cloudflare account. Nothing is uploaded automatically, so a stolen GitHub account cannot change what is running.

What it cannot prevent: a determined attacker with many addresses can use up the free requests of a day. Then **new** connections over the internet fail until midnight UTC.
Phones that are already connected stay connected, and at home everything goes on. The paid plan (5 USD a month) has no daily limit; set a
[spending limit](https://developers.cloudflare.com/billing/manage/spend-management/) there.

## Upload it

You need [Node.js](https://nodejs.org) 22.19 or newer and a domain that is already at Cloudflare. The address is under `routes` in [`wrangler.jsonc`](wrangler.jsonc).

**Try it under another name first**, for example `sf-test.hexe.monster`: change `pattern`, upload, and enter `wss://sf-test.hexe.monster` as server in the settings of both apps.

```sh
cd cloudflare
npm ci --ignore-scripts
npx wrangler login          # opens the browser; without one: CLOUDFLARE_API_TOKEN with the template "Edit Cloudflare Workers"
npx wrangler deploy
npm run check -- https://sf-test.hexe.monster
```

Then the real name:

1. In the DNS settings of the domain delete the record of `schlummerfunk` that leads to the old server, and a tunnel route if there is one. Note them down for the way back.
2. Put the real name back into `pattern`, then `npx wrangler deploy` and `npm run check -- https://schlummerfunk.hexe.monster`.
3. In the security settings of the domain, **Bot Fight Mode must be off**. It sends puzzles to visitors that look like programs, and the apps cannot solve them. It cannot be switched off for single names.
   Do not use "Under Attack" mode either. "Always Use HTTPS" should be on.
4. When all is well: `npx wrangler logout`, or delete the API token. The service does not need them.
5. Correct [`docs/PRIVACY.md`](../docs/PRIVACY.md): it says that the default server does not run at Cloudflare.
6. Switch off the old server. Close its ports on the router (3478 UDP and TCP, 5349 if used).

Between steps 1 and 2 phones cannot find each other over the internet for some minutes. Connected ones stay connected, so do it during the day.

**The way back:** delete the custom domain in the dashboard under *Workers & Pages → schlummerfunk → Settings → Domains & Routes* and restore the DNS record.

## Relay

1. In the dashboard, under *Realtime → TURN Server*, create a TURN key. It has an id and an API token.
2. Create a second API token with the single permission *Account Analytics: Read*. The service asks with it how much has been used.
3. Invent a relay key: `openssl rand -hex 16`. It goes into the settings of the baby phone, which passes it on to the parent phones.
4. Write everything to `secrets.env` (git ignores it) and send it **in one piece**, because the service refuses to run with half of it:

```sh
cat > secrets.env <<'EOF'
TURN_KEY_ID=…
TURN_TOKEN=…
ACCOUNT_ID=…
ANALYTICS_TOKEN=…
RELAY_KEYS=…
EOF
npx wrangler secret bulk secrets.env && rm secrets.env
RELAY_KEY=… npm run check -- https://schlummerfunk.hexe.monster
```

Secrets stay when you upload the code again. For scale: ten hours of picture with 1000 kbit/s to one parent phone are about 4.5 GB, ten hours of sound less than
0.5 GB. Most connections are direct and use nothing.

### For everybody

`RELAY_OPEN` = `true`: no key needed. Cloudflare's relay reaches any address on the internet and cannot limit single phones, so somebody could take the access data out of the app
and use it for something else. Against that:

- Each internet connection without a key gets access data of its own. Whoever moves more than `RELAY_DAILY_GB_PER_IP` in a day, in both directions together, loses the relay until midnight UTC, and nobody else does.
  The measure is the address, so connecting again does not help. Phones that share one address, as some mobile networks do, share this amount too.
- What is left of `RELAY_OPEN_MONTHLY_GB` is spread over the days left. On a day that uses twice its share they get only sound, and at five times the share
  the relay is off for them until midnight UTC. So one bad day cannot use up the month.
- All of them together stop at `RELAY_OPEN_MONTHLY_GB`. Phones with a key keep the rest of the month for themselves.

It costs nothing while the monthly limits stay below the free 1000 GB.

**If the relay is free for you without a limit**, set for example `RELAY_OPEN` = `true`, `RELAY_MONTHLY_GB` = `10000`, `RELAY_OPEN_MONTHLY_GB` = `9000`, `RELAY_OPEN_PICTURE_GB` = `0`
and `RELAY_VIDEO_KBIT` = `2500` with `RELAY_DAILY_GB_PER_IP` = `60`. Keep some limit: such an offer can end, and then every GB costs money.

## Settings

They are in `vars` in [`wrangler.jsonc`](wrangler.jsonc); upload again after a change. Changes in the dashboard are lost with the next upload. Secrets never belong there.
Those that are not in the file can be added. A wrong value stops the service: `/healthz` answers 500, and the log names the setting.

| Setting | Default | Meaning |
|---|---|---|
| `JURISDICTION` | `eu` | where the part runs that connects phones. `none`: near the first phone |
| `OTHER_SERVERS` | none | up to two more servers that take over if this one fails, for example `wss://home.example.org` with the program from [`server/`](../server) |
| `STUN_URL` | `stun:stun.cloudflare.com:3478` | |
| `RELAY_OPEN` | `false` | relay also for phones without a key |
| `RELAY_MONTHLY_GB` | `900` | when so much is used in a calendar month (UTC), nobody gets the relay any more, and access that is out is revoked. `0`: no limit, **you pay whatever is used** |
| `RELAY_OPEN_MONTHLY_GB` | `700` | the same for phones without a key |
| `RELAY_OPEN_PICTURE_GB` | `600` | from here on phones without a key get only sound. `0`: never |
| `RELAY_DAY_SOUND_PERCENT` | `200` | of the share of a day, see above: from here on phones without a key get only sound |
| `RELAY_DAY_OFF_PERCENT` | `500` | the same for off. `10000` for both: practically no limit for a day |
| `RELAY_DAILY_GB_PER_IP` | `30` | what one internet connection without a key may move in a day (UTC). `0`: no limit. A picture with 1000 kbit/s around the clock is about 11 GB |
| `RELAY_MAX_ADDRESSES` | `10000` | so many internet connections without a key can have access at the same time. When it is reached, those whose phones are not connected any more lose theirs first |
| `RELAY_VIDEO_KBIT` | `1000` | picture of phones without a key. `0`: only sound. The app keeps to it, but nobody enforces it |
| `MAX_CONNECTIONS`, `MAX_CONNECTIONS_PER_IP` | `5000`, `32` | |
| `MESSAGE_BURST`, `MESSAGES_PER_SECOND` | `200`, `5` | of one connection: so many at once, and so many in the long run |
| `MESSAGE_BURST_PER_IP`, `MESSAGES_PER_SECOND_PER_IP` | `600`, `10` | the same for one address |
| `IDLE_SECONDS` | `90` | a phone that is silent for so long is gone. Phones send something every 25 seconds, so not below 60 |

The limits count the usage of the TURN key, so do not share it with other services. They are checked every 5 minutes, so a little more can be used. New connections of one address in a minute: `ratelimits` in the same file.

No page for browsers: remove the `assets` block.

## Watching it

Any uptime monitor on `https://…/healthz`, which must answer `ok`. Usage is in the dashboard; Cloudflare can send an e-mail when a limit comes near (*Notifications*).
`npx wrangler tail` shows errors live.

## Privacy

Cloudflare sees the addresses of the phones, when they are connected and which two belong together. It cannot see or hear the child: that is encrypted between the phones.
The page for browsers comes from Cloudflare, so whoever controls your Cloudflare account could change it. **Protect the account with two-factor authentication.** The apps do not have this weakness.

## Development

`npm test` runs everything in Cloudflare's own runtime on this computer, with a stand-in for the relay. `test/as-server.js` behaves like the program in `server/`, so the tests of the apps run against it too.
`public/watch` is a link to `../../server/watch`: there is only one page. Two things cannot be tested here: `JURISDICTION` and the real relay. `npm run check` does it after an upload.
