# Deploying the schlummerfunk server

Audience: the person or agent who runs the infrastructure. This describes **what the server expects**.
How it is packaged (container, LXC, VM, plain service) is your decision.

## What it is

One static Go binary. No database, no files, no state: there is nothing to back up and nothing to migrate.

It does three things:

| Function | For whom | Transport |
|---|---|---|
| **Signaling** (required): two phones find each other | everybody, rate limited | HTTP/WebSocket behind your TLS proxy |
| **STUN** (strongly recommended): phones learn their public address | everybody | UDP 3478, direct |
| **Relay / TURN** (optional): forwards traffic when no direct connection is possible | only with a relay key | UDP+TCP 3478, a UDP port range, optionally TLS 5349, direct |

All content is end-to-end encrypted between the phones. The server never sees audio, video or keys.

**One address, one instance.** Both phones must reach the same process, so no load balancing and no DNS name with several servers behind it:
the phones could end up on different ones and never find each other. For a second server see [Several servers](#several-servers).

## Get the binary

From the GitHub release (use `arm64` instead of `amd64` where needed):

```sh
V=v0.1.4
B=https://github.com/close2/schlummerfunk/releases/download/$V
curl -fLO $B/schlummerfunk-server-linux-amd64 -fLO $B/SHA256SUMS
sha256sum --ignore-missing -c SHA256SUMS
install -m 755 schlummerfunk-server-linux-amd64 /usr/local/bin/schlummerfunk-server
schlummerfunk-server -version      # prints v0.1.4
```

Or build it:

```sh
cd server
CGO_ENABLED=0 go build -trimpath -ldflags="-s -w -X main.version=$(git describe --tags --always)" -o schlummerfunk-server .
```

It needs Go 1.26 or newer to build, and only a Linux kernel to run (no libc, no CA certificates).

## Requirements

- **CPU and memory:** idle use is about 10 MB of RAM. 128 MB and a fraction of one core are plenty for private use.
  Up to 1 MB may be buffered per slow connection: for a public server allow 512 MB, or lower `SF_MAX_CONNECTIONS_PER_IP`.
- **Disk:** only the binary (about 8 MB).
- **User:** an unprivileged user. No capabilities are needed, all default ports are above 1024.
- **File system:** may be read-only.
- **Outgoing connections:** none are needed, except relayed UDP traffic when the relay is on.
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
| UDP 49160–49359 | the same UDP ports, **unchanged** | relay |
| TCP 5349 | TCP 5349 (`SF_TLS_LISTEN`) | relay over TLS (optional) |

- **DNS:** an `A` record, and an `AAAA` record if the host has working IPv6. The name must point to the address
  that receives UDP 3478. HTTP-only proxies such as Cloudflare's orange cloud do not forward these ports.
- **IPv6** is worth having: it often allows a direct connection from mobile networks. Open the same ports for it.
- **Source addresses:** STUN tells a phone its own public address, so UDP 3478 must arrive with the
  **original source address**. NAT that rewrites the source (SNAT, masquerading, Docker's userland proxy) breaks it.
  Plain port forwarding (DNAT) is fine. When in doubt, use the host network.
- **Relay behind NAT:** set `SF_RELAY_PUBLIC_IP` to the public IPv4 address. Two phones that both use the relay
  talk to each other through that address, so the server must be able to reach its own public address (NAT hairpinning).
- **Changing public IP:** the relay address is read at start. Restart the server when the address changes.
  Signaling and STUN are not affected.

### Reverse proxy

- Terminates TLS with a publicly trusted certificate. The app refuses unencrypted connections.
- Forwards `/v1/ws` as WebSocket (HTTP/1.1 `Upgrade`), and `/healthz`.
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
| `SF_MAX_CONNECTIONS` | `5000` | all WebSocket connections |
| `SF_MAX_CONNECTIONS_PER_IP` | `32` | per IPv4 address or IPv6 /64 |

Relay, off unless at least one key is set:

| Variable | Default | Meaning |
|---|---|---|
| `SF_RELAY_KEYS` | none | access keys, separated by commas, at least 16 characters each. Use random ones, e.g. from `openssl rand -hex 16`. **Secret** |
| `SF_RELAY_KEYS_FILE` | none | the same from a file, one key per line. Preferred for secrets |
| `SF_RELAY_PUBLIC_IP` | none | public IPv4 address, **required** with keys |
| `SF_RELAY_HOST` | the address in `SF_RELAY_PUBLIC_IP` | name or address that phones use for the relay. Only needed if you prefer a name; it must lead **directly** to this server, not to a proxy like Cloudflare |
| `SF_RELAY_BIND_IP` | `0.0.0.0` | local address of the relay ports |
| `SF_RELAY_PORT_MIN`, `SF_RELAY_PORT_MAX` | `49160`, `49359` | UDP range. One phone uses several ports, so keep at least 50 |
| `SF_TLS_LISTEN` | off | e.g. `:5349`, relay over TLS for networks that block everything unusual |
| `SF_TLS_PUBLIC_PORT` | `5349` | port as seen from the internet |
| `SF_TLS_CERT`, `SF_TLS_KEY` | none | PEM files valid for `SF_RELAY_HOST`, or `SF_PUBLIC_HOST` if that is not set, readable by the service user. Renewals are picked up within a minute |

Give the key to the owner of the phones. It is entered under *Settings → Relay key*, best on the baby phone, which
passes it on to the parent phones the next time they are connected. Pairing again is not necessary.

**Turning the relay on**, also behind Cloudflare and without another DNS name:

1. Create a key: `openssl rand -hex 16`.
2. Set `SF_RELAY_KEYS_FILE` (or `SF_RELAY_KEYS`) and `SF_RELAY_PUBLIC_IP`. `SF_STUN_LISTEN` must not be `off`.
   `SF_STUN_HOST` may stay at an external server.
3. Open UDP 3478, TCP 3478 and UDP 49160–49359 from the internet directly to this server, with unchanged port numbers.
4. Restart. The log line `started` must say `relay=true`.

For the strictest networks, port 443 works best for the TLS relay. This needs a second public address, or a proxy
that forwards raw TCP. Then set `SF_TLS_PUBLIC_PORT=443`. It is not needed for a normal setup.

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

- **Traffic:** listening costs about 65 kbit/s, which is 0.3 GB in 10 hours and about 9 GB a month for one parent phone that is relayed every night.
  Video costs up to 1 Mbit/s more, or 0.5 GB an hour. Every byte comes in once and goes out once.
- **Processor:** measured on an old server processor (EPYC 7301): about 300 listening phones or 100 video streams for each core.
  One process handles at most about 800 listening phones.
- **Memory:** 40 MB for 1000 relayed connections, plus the buffers mentioned under Requirements.
- **Ports:** both phones reserve ports as soon as they have a key, even if they end up with a direct connection. Plan 10 for each pair that is
  connected at the same time, and widen `SF_RELAY_PORT_MIN` to `SF_RELAY_PORT_MAX` and the firewall accordingly. The default range is enough for about 20 pairs.

There are no limits per key: whoever has one can use the relay as much as they like. Give every family its own, so that you can remove it.

## Security notes

- The relay refuses private, loopback, link-local and other special addresses. It can still send UDP to any
  **public** address, including other services on your own public address. Block that in the firewall if it matters.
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
