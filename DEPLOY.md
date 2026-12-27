# Deploying the schlummerfunk server

Audience: the person or agent who runs the infrastructure. This describes **what the server expects**.
How it is packaged (container, LXC, VM, plain service) is your decision.

**Without a server of your own:** [`cloudflare/`](cloudflare/README.md) does the same with Cloudflare's services and needs less care. Both work with the same apps, and you can change from one to the other.
The rest of this page is about the program for your own machine.

## What it is

One static Go binary. No database, nothing to back up and nothing to migrate. Only a relay with a monthly limit has a state:
one small file with the amount used so far.

It does four things:

| Function | For whom | Transport |
|---|---|---|
| **Signaling** (required): two phones find each other | everybody, rate limited | HTTP/WebSocket behind your TLS proxy |
| **STUN** (strongly recommended): phones learn their public address | everybody | UDP 3478, direct |
| **Page for browsers** (on by default): a computer or TV can watch | whoever the baby phone has allowed | HTTP behind your TLS proxy, `/watch` |
| **Relay / TURN** (optional): forwards traffic when no direct connection is possible | with a relay key, or [everybody](#a-relay-for-everybody) within limits | UDP+TCP 3478, optionally TLS 5349, direct |

All content is end-to-end encrypted between the phones. The server never sees audio, video or keys.

**One address, one instance.** Both phones must reach the same process, so no load balancing and no DNS name with several servers behind it:
the phones could end up on different ones and never find each other. For a second server see [Several servers](#several-servers).

## Get the binary

From the GitHub release (use `arm64` instead of `amd64` where needed):

```sh
V=v0.1.13
B=https://github.com/close2/schlummerfunk/releases/download/$V
curl -fLO $B/schlummerfunk-server-linux-amd64 -fLO $B/SHA256SUMS
sha256sum --ignore-missing -c SHA256SUMS
install -m 755 schlummerfunk-server-linux-amd64 /usr/local/bin/schlummerfunk-server
schlummerfunk-server -version      # prints v0.1.13
```

Or build it:

```sh
cd server
CGO_ENABLED=0 go build -trimpath -ldflags="-s -w -X main.version=$(git describe --tags --always)" -o schlummerfunk-server .
```

It needs Go 1.26 or newer to build, and only a Linux kernel to run (no libc). CA certificates are needed only for [Cloudflare's relay](#cloudflares-relay).

## Requirements

- **CPU and memory:** idle use is about 10 MB of RAM. 128 MB and a fraction of one core are plenty for private use.
  Up to 1 MB may be buffered per slow connection: for a public server allow 512 MB, or lower `SF_MAX_CONNECTIONS_PER_IP`.
- **Disk:** the binary (about 8 MB), and `SF_STATE_FILE` if the relay has a monthly limit.
- **User:** an unprivileged user. No capabilities are needed, all default ports are above 1024.
- **File system:** may be read-only, except for the directory of `SF_STATE_FILE`.
- **Outgoing connections:** none are needed, except HTTPS to `rtc.live.cloudflare.com` and `api.cloudflare.com` for [Cloudflare's relay](#cloudflares-relay).
- **Bandwidth:** negligible without relay. With relay, each relayed parent phone costs about 50 kbit/s
  in *and* out for audio, plus up to about 1 Mbit/s each way while video is watched.
- **Open files:** two per connected phone. Raise `ulimit -n` above `SF_MAX_CONNECTIONS` if you expect thousands.

## Network

Replace the host name if you do not use the default `schlummerfunk.hexe.monster`.

| From the internet | To the server | Needed for |
|---|---|---|
| TCP 443 → your TLS reverse proxy | TCP 8080 (`SF_LISTEN`) | signaling |
| **UDP 3478** | UDP 3478 | STUN |
| TCP 3478 | TCP 3478 | relay |
| TCP 5349 | TCP 5349 (`SF_TLS_LISTEN`) | relay over TLS (optional) |

- **DNS:** an `A` record, and an `AAAA` record if the host has working IPv6. The name must point to the address
  that receives UDP 3478. HTTP-only proxies such as Cloudflare's orange cloud do not forward these ports.
- **IPv6** is worth having: it often allows a direct connection from mobile networks. Open the same ports for it.
- **Source addresses:** STUN tells a phone its own public address, so UDP 3478 must arrive with the
  **original source address**. NAT that rewrites the source (SNAT, masquerading, Docker's userland proxy) breaks it.
  Plain port forwarding (DNAT) is fine. When in doubt, use the host network.
- **Relay behind NAT:** set `SF_RELAY_PUBLIC_IP` to the public IPv4 address. Nothing else is needed.
- **Changing public IP,** as with most home connections: set `SF_RELAY_HOST` to a DNS name that always leads directly to this server (dynamic DNS,
  not through a proxy like Cloudflare). Then `SF_RELAY_PUBLIC_IP` may be out of date. Without a name, phones get the address in `SF_RELAY_PUBLIC_IP`,
  and it must be changed and the server restarted. Signaling and STUN are not affected.

### Reverse proxy

- Terminates TLS with a publicly trusted certificate. The app refuses unencrypted connections.
- Forwards `/v1/ws` as WebSocket (HTTP/1.1 `Upgrade`), `/healthz`, and `/watch` with everything below it.
- Passes on the original `Host` header. Browsers are refused otherwise; the app does not mind.
- Does not change the page below `/watch`: no injected scripts (with Cloudflare: no Web Analytics, Rocket Loader or email obfuscation for this host).
  The page forbids them, so they would not run, but only cause errors.
- **Idle timeout of at least 120 seconds**; the app sends a ping every 25 seconds. No limit on the total duration:
  a connection stays open all night.
- Appends the client address to `X-Forwarded-For`. List the proxy's address in `SF_TRUSTED_PROXIES`,
  otherwise all phones share one connection limit.
- **Behind Cloudflare** (or another CDN) also list all [address ranges of Cloudflare](https://www.cloudflare.com/ips/) in
  `SF_TRUSTED_PROXIES`, unless you use a tunnel. Otherwise all phones behind one Cloudflare node share one limit.
  UDP does not pass through Cloudflare: set `SF_STUN_HOST`, or use a second DNS name without the proxy.
- Please do not log client addresses for this host longer than necessary.

Example (Caddy): `schlummerfunk.hexe.monster { reverse_proxy 10.0.0.5:8080 }`

Example (nginx), inside the TLS `server` block:

```nginx
location / {
    proxy_pass http://10.0.0.5:8080;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_read_timeout 300s;
    proxy_send_timeout 300s;
}
```

## Configuration

Environment variables only. Every one has a default; an invalid value stops the start with a clear message.

| Variable | Default | Meaning |
|---|---|---|
| `SF_PUBLIC_HOST` | `schlummerfunk.hexe.monster` | name that phones use for STUN and the TLS relay |
| `SF_STUN_HOST` | like `SF_PUBLIC_HOST` | STUN server that phones are told to use. Set it to an external one, such as `stun.cloudflare.com`, if UDP 3478 of this host is not reachable. Works with `SF_STUN_LISTEN=off` |
| `SF_LISTEN` | `127.0.0.1:8080` | HTTP listener. **Use `0.0.0.0:8080` if the proxy is on another host or in another container** |
| `SF_TRUSTED_PROXIES` | `127.0.0.0/8,::1/128` | networks (CIDR) whose `X-Forwarded-For` is believed |
| `SF_METRICS_LISTEN` | off | e.g. `127.0.0.1:9090`, serves Prometheus `/metrics`. Do not expose it |
| `SF_STUN_LISTEN` | `:3478` | STUN and relay listener, IPv4 and IPv6; `off` disables it |
| `SF_STUN_PUBLIC_PORT` | `3478` | port of STUN and relay as seen from the internet. Also used for an external `SF_STUN_HOST`, so keep `3478` if you use one |
| `SF_OTHER_SERVERS` | none | up to two more servers that take over if this one fails, e.g. `wss://b.example.org`. See [Several servers](#several-servers) |
| `SF_WATCH_PAGE` | `true` | the page for browsers at `/watch` |
| `SF_MAX_CONNECTIONS` | `5000` | all WebSocket connections |
| `SF_MAX_CONNECTIONS_PER_IP` | `32` | per IPv4 address or IPv6 /64 |

Relay, off unless at least one key is set or `SF_RELAY_OPEN=true`:

| Variable | Default | Meaning |
|---|---|---|
| `SF_RELAY_KEYS` | none | access keys, separated by commas, at least 16 characters each. Use random ones, e.g. from `openssl rand -hex 16`. **Secret** |
| `SF_RELAY_KEYS_FILE` | none | the same from a file, one key per line. Preferred for secrets |
| `SF_RELAY_PUBLIC_IP` | none | public IPv4 address, **required** for the relay |
| `SF_RELAY_HOST` | the address in `SF_RELAY_PUBLIC_IP` | name or address that phones use for the relay. Only needed if you prefer a name; it must lead **directly** to this server, not to a proxy like Cloudflare |
| `SF_RELAY_OPEN` | `false` | `true`: phones without a key may use the relay too, within the limits below. See [A relay for everybody](#a-relay-for-everybody) |
| `SF_RELAY_MONTHLY_GB` | none | what the relay may send in a calendar month (UTC), in units of 1000³ bytes. `0`: no limit. **Must be set** with `SF_RELAY_OPEN` |
| `SF_STATE_FILE` | none | where the amount used so far is stored, e.g. `/var/lib/schlummerfunk/relay.json`. **Required** with a monthly limit, not needed without one. Must survive restarts and updates; the directory must be writable |
| `SF_RELAY_MAX_MBIT` | `100` | upload in Mbit/s that the relay may use. Above 80 % of it pictures get smaller. Set it well below the real upload of the line |
| `SF_RELAY_DAILY_GB_PER_IP` | `5` | after this amount in a day, an internet connection (IPv4 address or IPv6 /64) without a key gets only sound. `0`: no limit |
| `SF_TLS_LISTEN` | off | e.g. `:5349`, relay over TLS for networks that block everything unusual |
| `SF_TLS_PUBLIC_PORT` | `5349` | port as seen from the internet |
| `SF_TLS_CERT`, `SF_TLS_KEY` | none | PEM files valid for `SF_RELAY_HOST`, or `SF_PUBLIC_HOST` if that is not set, readable by the service user. Renewals are picked up within a minute |

Give the key to the owner of the phones. It is entered under *Settings → Relay key*, best on the baby phone, which
passes it on to the parent phones the next time they are connected. Pairing again is not necessary.

**Turning the relay on**, also behind Cloudflare and without another DNS name:

1. Create a key: `openssl rand -hex 16`.
2. Set `SF_RELAY_KEYS_FILE` (or `SF_RELAY_KEYS`) and `SF_RELAY_PUBLIC_IP`. `SF_STUN_LISTEN` must not be `off`.
   `SF_STUN_HOST` may stay at an external server.
3. Open UDP 3478 and TCP 3478 from the internet directly to this server.
4. Restart. The log line `started` must say `relay=true`.

**Both** phones need access to the relay. The baby phone passes its key on to parent phones when they are connected, for example at home.

Versions up to 0.1.10 needed the UDP ports 49160–49359 as well. Close them. `SF_RELAY_BIND_IP`, `SF_RELAY_PORT_MIN` and `SF_RELAY_PORT_MAX` have no effect any more.

For the strictest networks, port 443 works best for the TLS relay. This needs a second public address, or a proxy
that forwards raw TCP. Then set `SF_TLS_PUBLIC_PORT=443`. It is not needed for a normal setup.

## A relay for everybody

```sh
SF_RELAY_OPEN=true
SF_RELAY_PUBLIC_IP=198.51.100.7
SF_RELAY_MONTHLY_GB=10000                          # the traffic you want to pay for, with some reserve
SF_STATE_FILE=/var/lib/schlummerfunk/relay.json
```

At home, where traffic costs nothing but the upload is shared with the household, limit the speed instead. For a line with 200 Mbit/s upload:

```sh
SF_RELAY_OPEN=true
SF_RELAY_PUBLIC_IP=198.51.100.7
SF_RELAY_HOST=relay.example.org                    # if the public address changes from time to time
SF_RELAY_MAX_MBIT=100                              # half of the upload, the rest stays free
SF_RELAY_MONTHLY_GB=0                              # no limit; no SF_STATE_FILE needed
```

100 Mbit/s are enough for about 75 large pictures at the same time, or for more listening phones than one server process can handle (about 800). The value is not a hard limit: sound has priority and
may go beyond it, and so may phones with a key. The download needs the same speed as the upload. `schlummerfunk-server -check-config` prints the limits in effect.

The app contains no key: whatever is in an app that everybody can download is public. The server assumes that anybody may pretend to be the app,
and makes that neither useful nor expensive:

- **It leads nowhere.** The relay only passes data from one phone on this relay to another phone on this relay, never to an address on the internet.
  So it is no proxy and cannot attack others.
- **Sound goes first.** Each phone may send little more than sound needs, plus one picture. Sound and pictures are told apart by the size of the packets.
- **When it is busy,** above 80 % of `SF_RELAY_MAX_MBIT`, pictures first get small and then stop. They return step by step after 5 minutes below 50 %.
  Sound goes on, but above 100 % no new phones are accepted.
- **The monthly amount,** if there is one, **is spread over the days.** What is left is divided by the days left. A day that uses its share gets small pictures,
  at twice the share only sound, and at five times the share the relay is off until the next day (UTC). So one bad day cannot use up the month.
- **At 90 % of the month** there is only sound, **at 100 % the relay is off** until the next month. Nothing can go beyond that except phones with a key.

All these thresholds are defaults and can be changed. Except for the last one they never affect phones with a key.

| Variable | Default | Meaning |
|---|---|---|
| `SF_RELAY_BUSY_PERCENT` | `80` | of `SF_RELAY_MAX_MBIT`: above it, pictures get small, then stop |
| `SF_RELAY_FULL_PERCENT` | `100` | above it, no new phones are accepted |
| `SF_RELAY_CALM_PERCENT` | `50` | below it, pictures return step by step |
| `SF_RELAY_STEP_SECONDS` | `15` | time between two steps down |
| `SF_RELAY_CALM_SECONDS` | `300` | how long it must be calm before each step up |
| `SF_RELAY_MONTH_SOUND_PERCENT` | `90` | of `SF_RELAY_MONTHLY_GB`: above it, only sound. At 100 % the relay is always off |
| `SF_RELAY_DAY_LOW_PERCENT` | `100` | of the share of a day: above it, small pictures |
| `SF_RELAY_DAY_SOUND_PERCENT` | `200` | the same for only sound |
| `SF_RELAY_DAY_OFF_PERCENT` | `500` | the same for off |
| `SF_RELAY_VIDEO_KBIT` | `1000` | size of a normal picture. The app never uses more than 1000, and tells the parents if it is less. The server lets twice as much through before it drops packets |
| `SF_RELAY_VIDEO_LOW_KBIT` | `300` | size of a small picture. Here the server lets 1.5 times as much through |
| `SF_RELAY_SOUND_KBIT` | `256` | small packets of each phone. Sound needs about 65 |
| `SF_RELAY_SMALL_PACKET` | `300` | up to this size in bytes a packet counts as sound |
| `SF_RELAY_CONTROL_KBIT` | `20` | large packets of each phone while there are no pictures. Needed to make connections |
| `SF_RELAY_SOUND_KBIT_PER_IP` | `5000` | small packets of all phones behind one internet connection |
| `SF_RELAY_SOUND_KBIT_PER_IP_LATE` | `1000` | the same after `SF_RELAY_DAILY_GB_PER_IP` is used up |
| `SF_RELAY_ALLOCATIONS_PER_IP` | `200` | relay addresses for one internet connection. A phone needs about 5 |
| `SF_RELAY_MAX_ALLOCATIONS` | `20000` | relay addresses in total, including phones with a key |

The load is measured every 5 seconds, so shorter times have no effect.

The app tells the parents when the relay stops the picture or is used up.

Phones **with a key** have no limits and keep working when the relay is off for the others. Their traffic counts, so choose the monthly amount
with that in mind.

Only what the server **sends** is counted, with 50 bytes per packet for the headers. Some providers also charge for what it receives, which is
about the same amount again: then set half. Signaling is not included and is negligible.

With several servers every one counts for itself.

Useful metrics: `schlummerfunk_relay_month_bytes`, `schlummerfunk_relay_day_bytes`, `schlummerfunk_relay_dropped_packets_total` and
`schlummerfunk_relay_level` (0 full, 1 small picture, 2 only sound, 3 off). An alert at level 2 or above is worth having. Every change of the level is logged.

## Cloudflare's relay

Instead of the own relay, or if it fails, the server can hand out [Cloudflare's TURN service](https://developers.cloudflare.com/realtime/turn/).
Nothing in the app needs to change, and also versions that are already installed use it. It helps if your line has too little upload, if ports cannot be opened,
or in networks that block everything but TCP 443. Cloudflare sees the addresses of the phones and encrypted data, nothing else.
It costs 0.05 USD per GB sent to the phones, and the first 1000 GB of a month are free (December 2026; check the current prices).

1. In the Cloudflare dashboard, under *Realtime → TURN Server*, create a TURN key. It has an id and an API token.
2. Create a second API token with the permission *Account Analytics: Read*. The server asks with it how much has been used.
3. Set the variables and restart. The log line `started` must show the settings after `cloudflare=`.

```sh
SF_CLOUDFLARE_TURN_KEY_ID=…
SF_CLOUDFLARE_TURN_TOKEN_FILE=/run/secrets/cloudflare-turn
SF_CLOUDFLARE_ACCOUNT_ID=…
SF_CLOUDFLARE_ANALYTICS_TOKEN_FILE=/run/secrets/cloudflare-analytics
SF_CLOUDFLARE_MONTHLY_GB=900                       # some reserve, because usage is known only after some minutes
```

| Variable | Default | Meaning |
|---|---|---|
| `SF_CLOUDFLARE_TURN_KEY_ID` | none | id of the TURN key. Switches this on |
| `SF_CLOUDFLARE_TURN_TOKEN`, `…_FILE` | none | its API token. **Secret** |
| `SF_CLOUDFLARE_MONTHLY_GB` | none | when so much is used in a calendar month (UTC), access is withdrawn until the next month. **Must be set.** `0`: no limit, you pay whatever is used |
| `SF_CLOUDFLARE_ACCOUNT_ID` | none | needed with a monthly limit |
| `SF_CLOUDFLARE_ANALYTICS_TOKEN`, `…_FILE` | none | needed with a monthly limit. **Secret** |
| `SF_CLOUDFLARE_ALWAYS` | `false` | `false`: phones get it only while the own relay gives them nothing. `true`: always both, and the phones choose |
| `SF_CLOUDFLARE_OPEN` | `false` | `false`: only phones with a key from `SF_RELAY_KEYS`. `true`: everybody |
| `SF_CLOUDFLARE_VIDEO_KBIT` | `1000` | picture size for phones without a key. `0`: only sound. The app keeps to it, but nobody enforces it |

**Think twice before `SF_CLOUDFLARE_OPEN=true`.** Unlike the own relay, Cloudflare's reaches any address on the internet, and neither speed nor use is limited for each phone.
Somebody could take the access data from the app and use it for something else, at your cost, until the monthly amount is used up. With relay keys only people you know can do that.

- The limit is checked every 5 minutes. Cloudflare reports usage with some delay, so a little more than the limit can be used. Everything that uses this TURN key counts,
  so do not share the key with other services.
- If the usage cannot be read for 6 hours, access is withdrawn as well.
- After a restart the server can no longer withdraw access that it gave out before. That expires by itself within 24 hours.
- It is enough if one of the two phones gets this relay.
- Metrics: `schlummerfunk_cloudflare_available`, `schlummerfunk_cloudflare_month_bytes`, `schlummerfunk_cloudflare_errors_total`.

## The page for browsers

`https://<your server>/watch` shows a code, which the baby phone scans under *Add a browser or TV*. From then on this browser can watch and listen, but do nothing else.
It never rings. Sound, picture and keys are end-to-end encrypted between baby phone and browser, as with a parent phone.

There is one difference: **the page itself comes from your server.** Whoever controls the server, or a proxy that terminates TLS (also Cloudflare), could deliver a changed page that
passes on what it sees. The apps do not have this weakness. If you do not want to offer it, set `SF_WATCH_PAGE=false`.

## Several servers

Two or three independent servers protect against the failure of one, best at different providers or places. They do not talk to each other.

- Every server has **its own DNS name**, certificate and public address, and the whole setup described above.
- All of them have the **same relay keys**.
- Only the server that is entered in the app needs to know the others: `SF_OTHER_SERVERS=wss://b.example.org`.

The app (0.1.10 or later) learns the other servers the first time it is connected and remembers them. From then on both phones are connected to all of
them at the same time and know all relays. If a server fails, signaling goes on without a pause, and a relayed connection changes to another relay
within some seconds. Removing a server from the list takes effect the next time the phones connect to the first one.

Phones that have never reached the first server do not know the others. The names in this list must be yours: phones give them the relay key.

## How much a relay needs

Only phones that cannot connect directly use the relay, never phones in the same Wi-Fi.

- **Emergency path:** phones that cannot connect at all, not even through a relay, send the sound through `/v1/ws`: about 50 kbit/s in and out for each parent phone, while that lasts. No setting is needed.
- **Traffic:** listening costs about 65 kbit/s, which is 0.3 GB in 10 hours and about 9 GB a month for one parent phone that is relayed every night.
  Video costs up to 1 Mbit/s more, or 0.5 GB an hour. Every byte comes in once and goes out once.
- **Processor:** measured on an old server processor (EPYC 7301): about 300 listening phones or 100 video streams for each core.
  One process handles at most about 800 listening phones.
- **Memory:** 40 MB for 1000 relayed connections, plus the buffers mentioned under Requirements.
- **Connections:** both phones reserve about 5 addresses each on the relay, even if they end up with a direct connection. They exist only in memory.
  The server allows 20000 (`SF_RELAY_MAX_ALLOCATIONS`).

There are no limits per key: whoever has one can use the relay as much as they like. Give every family its own, so that you can remove it.

## Security notes

- The relay only connects phones that use it with each other. It cannot reach any other address, neither in your network nor on the internet.
- To limit the relay, the server keeps the addresses that use it in memory for the day. They are never stored or logged.
- Relay credentials for phones are short-lived and are created with a random secret at every start.
- Removing a key and restarting locks out everybody who used it.
- The server logs starts, stops and errors to stderr. It never logs client addresses.

## Operation

- **Start:** `schlummerfunk-server`. `-check-config` validates the settings, `-version` prints the version.
- **Stop:** `SIGTERM`. It exits immediately.
- **Restart policy:** always, with a delay of a few seconds.
- **Restarts are harmless for local and direct connections:** audio keeps flowing and phones reconnect to the server
  within 15 seconds. **Relayed connections are interrupted** for some seconds. Prefer daytime for updates.
- **Health check:** `GET /healthz` on `SF_LISTEN` returns `200 ok`.
- **Worth an alert:** the process is down, `/healthz` fails from outside, the certificate expires soon.

## Verification

Run these **from outside** your network:

```sh
H=schlummerfunk.hexe.monster
S=$H    # the value of SF_STUN_HOST, if you set it
R=$H    # the value of SF_RELAY_HOST, or else of SF_RELAY_PUBLIC_IP (only with relay keys)
T=$H    # the value of SF_RELAY_HOST, or else of SF_PUBLIC_HOST (only with SF_TLS_LISTEN)

# 1. Proxy and server: prints "ok"
curl -fsS https://$H/healthz

# 2. WebSocket upgrade: the first line must be "HTTP/1.1 101 Switching Protocols"
curl -sS -i -N --http1.1 --max-time 3 -H 'Connection: Upgrade' -H 'Upgrade: websocket' \
     -H 'Sec-WebSocket-Version: 13' -H 'Sec-WebSocket-Key: c2NobHVtbWVyZnVuazEyMw==' https://$H/v1/ws | head -1

# 2b. Page for browsers: prints 200 (with SF_WATCH_PAGE=false: 404)
curl -sS -o /dev/null -w '%{http_code}\n' https://$H/watch/

# 3. STUN: must print the public address of the machine where you run it,
#    not an address of the proxy, the container or the NAT.
#    With relay keys it must work for $R too: phones reach the relay through the same UDP port
cat > stun.py <<'PY'
import os, socket, struct, sys
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(3)
s.sendto(struct.pack("!HHI", 1, 0, 0x2112A442) + os.urandom(12), (sys.argv[1], 3478))
d = s.recv(1500); i = 20
while i < len(d):
    t, n = struct.unpack("!HH", d[i:i+4])
    if t == 0x20:
        port = struct.unpack("!H", d[i+6:i+8])[0] ^ 0x2112
        print(socket.inet_ntoa(bytes(a ^ b for a, b in zip(d[i+8:i+12], b"\x21\x12\xa4\x42"))), port)
    i += 4 + n + (-n % 4)
PY
python3 stun.py "$S"
python3 stun.py "$R"    # only with relay keys

# 4. Relay over TCP is reachable (only with relay keys)
nc -vz $R 3478

# 5. Relay certificate (only with SF_TLS_LISTEN)
openssl s_client -connect $T:5349 -servername $T </dev/null 2>/dev/null | openssl x509 -noout -subject -enddate
```

The relay itself can only be tested with phones. **"Relay available"** in the app only shows that the key was
accepted, not that the ports are open. Data really flows when the parent phone shows **"relayed"**, for example with the baby phone on Wi-Fi, the
parent phone on mobile data and a network that prevents direct connections. If it shows "direct", the relay was not needed.
