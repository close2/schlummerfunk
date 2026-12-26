package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/logging"
	"github.com/pion/turn/v5"
)

const (
	topicA = "0123456789abcdef0123456789abcdef"
	key    = "a-relay-key-for-tests"
)

func testConfig(t *testing.T, env map[string]string) *Config {
	t.Helper()
	c, err := LoadConfig(func(k string) string { return env[k] })
	if err != nil {
		t.Fatal(err)
	}
	return c
}

type phone struct {
	t  *testing.T
	ws *websocket.Conn
}

func startHub(t *testing.T, env map[string]string) (*Hub, string) {
	cfg := testConfig(t, env)
	hub := NewHub(cfg, (&IceService{cfg: cfg, secret: "s"}).Servers)
	srv := httptest.NewServer(handler(hub))
	t.Cleanup(srv.Close)
	return hub, srv.URL
}

func dial(t *testing.T, url string) *phone {
	t.Helper()
	ws, _, err := websocket.Dial(t.Context(), url+"/v1/ws", nil)
	if err != nil {
		t.Fatal(err)
	}
	ws.SetReadLimit(maxMessageBytes * 2)
	t.Cleanup(func() { ws.CloseNow() })
	p := &phone{t, ws}
	p.want("welcome")
	return p
}

func (p *phone) send(m message) {
	p.t.Helper()
	b, _ := json.Marshal(m)
	if err := p.ws.Write(context.Background(), websocket.MessageText, b); err != nil {
		p.t.Fatal(err)
	}
}

func (p *phone) want(kind string) message {
	p.t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_, b, err := p.ws.Read(ctx)
	if err != nil {
		p.t.Fatalf("waiting for %s: %v", kind, err)
	}
	var m message
	if err := json.Unmarshal(b, &m); err != nil || m.T != kind {
		p.t.Fatalf("want %s, got %s", kind, b)
	}
	return m
}

func (p *phone) join(role string) bool {
	p.t.Helper()
	p.send(message{T: "join", Topic: topicA, Role: role})
	return *p.want("peer").Online
}

func TestForwardingAndPresence(t *testing.T) {
	hub, url := startHub(t, nil)
	baby, parent := dial(t, url), dial(t, url)
	if baby.join("baby") {
		t.Fatal("nobody else is there yet")
	}
	if !parent.join("parent") || !*baby.want("peer").Online {
		t.Fatal("both must see each other")
	}
	parent.send(message{T: "msg", Topic: topicA, Data: "secret"})
	if m := baby.want("msg"); m.Data != "secret" || m.Topic != topicA {
		t.Fatalf("got %+v", m)
	}
	parent.ws.CloseNow()
	if *baby.want("peer").Online {
		t.Fatal("parent left")
	}
	baby.send(message{T: "leave", Topic: topicA})
	baby.send(message{T: "ping"})
	baby.want("pong")
	if _, topics := hub.counts(); topics != 0 {
		t.Fatalf("%d topics leaked", topics)
	}
}

func TestOtherServers(t *testing.T) {
	_, url := startHub(t, map[string]string{"SF_OTHER_SERVERS": "wss://b.example.org, wss://c.example.org"})
	ws, _, err := websocket.Dial(t.Context(), url+"/v1/ws", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ws.CloseNow()
	m := (&phone{t, ws}).want("welcome")
	if len(m.Others) != 2 || m.Others[0] != "wss://b.example.org" {
		t.Fatalf("got %+v", m)
	}
	for _, bad := range []string{"b.example.org", "https://b.example.org", "ws://b.example.org", "wss://u:p@b.example.org", "wss://a,wss://b,wss://c"} {
		if _, err := LoadConfig(func(k string) string { return map[string]string{"SF_OTHER_SERVERS": bad}[k] }); err == nil {
			t.Errorf("%q was accepted", bad)
		}
	}
}

func TestReconnectReplacesDeadConnection(t *testing.T) {
	_, url := startHub(t, nil)
	baby, old := dial(t, url), dial(t, url)
	baby.join("baby")
	old.join("parent")
	baby.want("peer")
	fresh := dial(t, url)
	if !fresh.join("parent") {
		t.Fatal("baby is online")
	}
	if m := old.want("error"); m.Code != "replaced" {
		t.Fatalf("got %+v", m)
	}
	baby.want("peer")
	old.ws.CloseNow() // must not throw the new connection out
	fresh.send(message{T: "msg", Topic: topicA, Data: "x"})
	baby.want("msg")
	baby.send(message{T: "msg", Topic: topicA, Data: "y"})
	fresh.want("msg")
}

func TestBadInput(t *testing.T) {
	_, url := startHub(t, nil)
	p := dial(t, url)
	for _, m := range []message{
		{T: "join", Topic: "short", Role: "baby"},
		{T: "join", Topic: topicA, Role: "admin"},
		{T: "msg", Topic: topicA, Data: "not joined"},
	} {
		p.send(m)
		if e := p.want("error"); e.Code != "bad-message" {
			t.Fatalf("got %+v", e)
		}
	}
	for i := range maxTopics + 1 {
		p.send(message{T: "join", Topic: fmt.Sprintf("%032x", i), Role: "baby"})
		if i < maxTopics {
			p.want("peer")
		} else if e := p.want("error"); e.Code != "too-many-topics" {
			t.Fatalf("got %+v", e)
		}
	}
	p.send(message{T: "msg", Data: strings.Repeat("x", maxMessageBytes)})
	if _, _, err := p.ws.Read(t.Context()); err == nil {
		t.Fatal("oversized message must end the connection")
	}
}

func TestFloodIsDisconnected(t *testing.T) {
	_, url := startHub(t, nil)
	p := dial(t, url)
	for range 300 {
		if p.ws.Write(t.Context(), websocket.MessageText, []byte(`{"t":"leave"}`)) != nil {
			return
		}
	}
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	if _, _, err := p.ws.Read(ctx); websocket.CloseStatus(err) != websocket.StatusPolicyViolation {
		t.Fatalf("got %v", err)
	}
}

func TestConnectionLimitUsesForwardedAddress(t *testing.T) {
	_, url := startHub(t, map[string]string{"SF_MAX_CONNECTIONS_PER_IP": "1"})
	try := func(xff string) error {
		ws, _, err := websocket.Dial(t.Context(), url+"/v1/ws",
			&websocket.DialOptions{HTTPHeader: http.Header{"X-Forwarded-For": {xff}}})
		if err == nil {
			t.Cleanup(func() { ws.CloseNow() })
		}
		return err
	}
	if err := try("198.51.100.1"); err != nil {
		t.Fatal(err)
	}
	if err := try("198.51.100.2"); err != nil {
		t.Fatal(err)
	}
	if try("203.0.113.9, 198.51.100.1") == nil {
		t.Fatal("a client must not evade the limit by sending its own header")
	}
}

func TestUntrustedProxyHeaderIsIgnored(t *testing.T) {
	hub := NewHub(testConfig(t, map[string]string{"SF_TRUSTED_PROXIES": "10.0.0.1/32"}), nil)
	r := httptest.NewRequest("GET", "/", nil)
	r.RemoteAddr = "198.51.100.7:1"
	r.Header.Set("X-Forwarded-For", "203.0.113.1")
	if p := hub.clientPrefix(r); p != netip.MustParsePrefix("198.51.100.7/32") {
		t.Fatal(p)
	}
	r.RemoteAddr = "[2001:db8:1:2:3::4]:1"
	if p := hub.clientPrefix(r); p != netip.MustParsePrefix("2001:db8:1:2::/64") {
		t.Fatal(p)
	}
}

func TestRelayNeedsKey(t *testing.T) {
	_, url := startHub(t, map[string]string{"SF_RELAY_KEYS": key, "SF_RELAY_PUBLIC_IP": "203.0.113.5"})
	p := dial(t, url)
	p.send(message{T: "ice"})
	if m := p.want("ice"); *m.Relay || len(m.Servers) != 1 || m.Servers[0].URLs[0] != "stun:schlummerfunk.hexe.monster:3478" {
		t.Fatalf("got %+v", m)
	}
	p.send(message{T: "ice", RelayKey: key})
	if m := p.want("ice"); !*m.Relay || len(m.Servers) != 2 || m.Servers[1].Credential == "" {
		t.Fatalf("got %+v", m)
	}
	for i := range 11 {
		p.send(message{T: "ice", RelayKey: "wrong"})
		if m := p.want("ice"); *m.Relay {
			t.Fatal("wrong key accepted")
		}
		code := p.want("error").Code
		if want := map[bool]string{true: "bad-relay-key", false: "rate-limited"}[i < 10]; code != want {
			t.Fatalf("attempt %d: got %s", i, code)
		}
	}
	// Somebody else's guesses must not take the relay away from the owner of a key.
	p.send(message{T: "ice", RelayKey: key})
	if m := p.want("ice"); !*m.Relay {
		t.Fatal("right key refused")
	}
}

func TestExternalStun(t *testing.T) {
	_, url := startHub(t, map[string]string{"SF_STUN_LISTEN": "off", "SF_STUN_HOST": "stun.example.com"})
	p := dial(t, url)
	p.send(message{T: "ice"})
	if m := p.want("ice"); len(m.Servers) != 1 || m.Servers[0].URLs[0] != "stun:stun.example.com:3478" {
		t.Fatalf("got %+v", m)
	}
}

func TestConfigErrors(t *testing.T) {
	for _, env := range []map[string]string{
		{"SF_RELAY_KEYS": key},
		{"SF_RELAY_KEYS": "short", "SF_RELAY_PUBLIC_IP": "203.0.113.5"},
		{"SF_RELAY_KEYS_FILE": "/does/not/exist"},
		{"SF_RELAY_OPEN": "yes"},
		{"SF_RELAY_OPEN": "true", "SF_RELAY_PUBLIC_IP": "203.0.113.5", "SF_STATE_FILE": "x"},
		{"SF_RELAY_OPEN": "true", "SF_RELAY_PUBLIC_IP": "203.0.113.5", "SF_RELAY_MONTHLY_GB": "10"},
		{"SF_RELAY_OPEN": "true", "SF_RELAY_MONTHLY_GB": "10", "SF_STATE_FILE": "x"},
		{"SF_TLS_LISTEN": ":5349"},
		{"SF_TRUSTED_PROXIES": "nonsense"},
		{"SF_STUN_PUBLIC_PORT": "abc"},
	} {
		if _, err := LoadConfig(func(k string) string { return env[k] }); err == nil {
			t.Errorf("%v must be refused", env)
		}
	}
}

func startTurn(t *testing.T, env map[string]string) (*IceService, string) {
	t.Helper()
	l, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := l.LocalAddr().String()
	l.Close()
	env["SF_STUN_LISTEN"] = addr
	cfg := testConfig(t, env)
	s, err := StartIce(cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s, addr
}

func turnClient(t *testing.T, addr, user, pass string) *turn.Client {
	t.Helper()
	conn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	c, err := turn.NewClient(&turn.ClientConfig{STUNServerAddr: addr, TURNServerAddr: addr, Conn: conn,
		Username: user, Password: pass, LoggerFactory: logging.NewDefaultLoggerFactory()})
	if err != nil {
		t.Fatal(err)
	}
	if err := c.Listen(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close(); conn.Close() })
	return c
}

func TestStunIsOpenButRelayIsNot(t *testing.T) {
	_, addr := startTurn(t, map[string]string{})
	c := turnClient(t, addr, "sf", "x")
	if _, err := c.SendBindingRequest(); err != nil {
		t.Fatal(err)
	}
	if _, err := c.Allocate(); err == nil {
		t.Fatal("relay must be off without keys")
	}
}

func TestRelayCredentialsAndTargets(t *testing.T) {
	s, addr := startTurn(t, map[string]string{"SF_RELAY_KEYS": key, "SF_RELAY_PUBLIC_IP": "203.0.113.5"})
	if _, err := turnClient(t, addr, "9999999999:sf", "forged").Allocate(); err == nil {
		t.Fatal("forged credentials accepted")
	}
	servers, _ := s.Servers("key")
	c := turnClient(t, addr, servers[1].Username, servers[1].Credential)
	relay, err := c.Allocate()
	if err != nil {
		t.Fatal(err)
	}
	defer relay.Close()
	if ip := relay.LocalAddr().(*net.UDPAddr).IP.String(); ip != "203.0.113.5" {
		t.Fatal(ip)
	}
	for _, ip := range []net.IP{net.IPv4(192, 168, 1, 1), net.IPv4(127, 0, 0, 1), net.IPv4(1, 1, 1, 1)} {
		if err := c.CreatePermission(&net.UDPAddr{IP: ip, Port: 80}); err == nil {
			t.Fatalf("the relay must only lead to other phones, not to %v", ip)
		}
	}
	if err := c.CreatePermission(&net.UDPAddr{IP: net.IPv4(203, 0, 113, 5), Port: 9}); err != nil {
		t.Fatal(err)
	}
	if n := s.allocs.Load(); n != 1 {
		t.Fatalf("%d allocations", n)
	}
}

func TestRelayAddressForPhones(t *testing.T) {
	for want, env := range map[string]map[string]string{
		"turn:8.8.4.4:3478?transport=udp turn:8.8.4.4:3478?transport=tcp turns:web.example.com:443?transport=tcp": {},
		"turn:r.example.com:3478?transport=udp turn:r.example.com:3478?transport=tcp turns:r.example.com:443?transport=tcp": {
			"SF_RELAY_HOST": "r.example.com"},
	} {
		env["SF_PUBLIC_HOST"], env["SF_STUN_HOST"] = "web.example.com", "stun.example.com"
		env["SF_RELAY_KEYS"], env["SF_RELAY_PUBLIC_IP"] = key, "8.8.4.4"
		env["SF_TLS_LISTEN"], env["SF_TLS_PUBLIC_PORT"], env["SF_TLS_CERT"], env["SF_TLS_KEY"] = ":5349", "443", "c", "k"
		s := &IceService{cfg: testConfig(t, env), secret: "x"}
		servers, _ := s.Servers("key")
		if got := strings.Join(servers[1].URLs, " "); got != want {
			t.Errorf("got %s, want %s", got, want)
		}
		if servers, _ := s.Servers(""); len(servers) != 1 {
			t.Error("strangers must not learn the relay")
		}
	}
}

// Both phones use the relay, and what one sends reaches the other in both directions.
func TestRelayForwards(t *testing.T) {
	s, addr := startTurn(t, map[string]string{"SF_RELAY_KEYS": key, "SF_RELAY_PUBLIC_IP": "203.0.113.5"})
	servers, _ := s.Servers("key")
	allocate := func() (*turn.Client, net.PacketConn) {
		c := turnClient(t, addr, servers[1].Username, servers[1].Credential)
		relay, err := c.Allocate()
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { relay.Close() })
		return c, relay
	}
	babyClient, baby := allocate()
	parentClient, parent := allocate()
	if err := babyClient.CreatePermission(parent.LocalAddr()); err != nil {
		t.Fatal(err)
	}
	if err := parentClient.CreatePermission(baby.LocalAddr()); err != nil {
		t.Fatal(err)
	}
	pass := func(from, to net.PacketConn, text string) {
		t.Helper()
		if _, err := from.WriteTo([]byte(text), to.LocalAddr()); err != nil {
			t.Fatal(err)
		}
		to.SetReadDeadline(time.Now().Add(5 * time.Second))
		b := make([]byte, 1500)
		n, sender, err := to.ReadFrom(b)
		if err != nil {
			t.Fatal(err)
		}
		if string(b[:n]) != text || sender.String() != from.LocalAddr().String() {
			t.Fatalf("got %q from %v", b[:n], sender)
		}
	}
	for i := range 100 {
		pass(baby, parent, fmt.Sprintf("sound %d", i))
		pass(parent, baby, fmt.Sprintf("voice %d", i))
	}
}

func TestWatchPage(t *testing.T) {
	_, url := startHub(t, nil)
	for path, kind := range map[string]string{"/watch": "text/html", "/watch/app.js": "text/javascript", "/watch/style.css": "text/css"} {
		res, err := http.Get(url + path)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		if res.StatusCode != 200 || !strings.HasPrefix(res.Header.Get("Content-Type"), kind) || !strings.Contains(res.Header.Get("Content-Security-Policy"), "default-src 'none'") {
			t.Errorf("%s: %d %v", path, res.StatusCode, res.Header)
		}
	}
	_, url = startHub(t, map[string]string{"SF_WATCH_PAGE": "false"})
	if res, err := http.Get(url + "/watch/"); err != nil || res.StatusCode != 404 {
		t.Errorf("switched off: %v %v", res, err)
	}
}

func TestGuessLimiterNotClearedByManyPrefixes(t *testing.T) {
	hub := NewHub(testConfig(t, map[string]string{"SF_RELAY_KEYS": key, "SF_RELAY_PUBLIC_IP": "203.0.113.5"}), nil)
	attacker := netip.MustParsePrefix("203.0.113.1/32")
	for i := range 10 {
		if _, code := hub.relayAllowed("wrong", attacker); code != "bad-relay-key" {
			t.Fatalf("attempt %d: got %s", i, code)
		}
	}
	if _, code := hub.relayAllowed("wrong", attacker); code != "rate-limited" {
		t.Fatalf("expected rate-limited, got %s", code)
	}
	// Many other prefixes must not clear the active attacker's limiter.
	for i := range 10050 {
		p := netip.MustParsePrefix(fmt.Sprintf("2001:db8:%x:%x::/64", i/256, i%256))
		hub.relayAllowed("wrong", p)
	}
	if _, code := hub.relayAllowed("wrong", attacker); code != "rate-limited" {
		t.Fatalf("attacker limiter was reset: got %s", code)
	}
}

func TestCloudflareTTLWithoutStun(t *testing.T) {
	hub, url := startHub(t, with(cloudEnv, "SF_STUN_LISTEN", "off"))
	hub.cloud = func() *iceServer {
		return &iceServer{URLs: []string{"turn:turn.cloudflare.com:3478?transport=udp"}, Username: "u", Credential: "c"}
	}
	p := dial(t, url)
	p.send(message{T: "ice", RelayKey: key})
	if m := p.want("ice"); m.TTL != int(cloudLifetime.Seconds()) || !*m.Relay {
		t.Fatalf("got %+v", m)
	}
}
