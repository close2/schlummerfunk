package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// fakeCloudflare answers like the documentation of Cloudflare says.
type fakeCloudflare struct {
	made         int
	used         int64
	fail         bool
	revokeStatus int
	revoked      []string
}

func (f *fakeCloudflare) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	auth := r.Header.Get("Authorization")
	switch {
	case f.fail:
		http.Error(w, "no", http.StatusBadGateway)
	case r.URL.Path == "/keys/key-id/credentials/generate-ice-servers" && auth == "Bearer turn-token":
		var in struct{ TTL int }
		if json.NewDecoder(r.Body).Decode(&in); in.TTL != 86400 {
			http.Error(w, "ttl", http.StatusBadRequest)
			return
		}
		f.made++
		w.WriteHeader(http.StatusCreated)
		fmt.Fprintf(w, `{"iceServers":[{"urls":["stun:stun.cloudflare.com:3478","stun:stun.cloudflare.com:53"]},{"urls":["turn:turn.cloudflare.com:3478?transport=udp",
			"turn:turn.cloudflare.com:53?transport=udp","turn:turn.cloudflare.com:3478?transport=tcp","turns:turn.cloudflare.com:443?transport=tcp"],
			"username":"user%d","credential":"pass"}]}`, f.made)
	case strings.HasSuffix(r.URL.Path, "/revoke") && auth == "Bearer turn-token":
		if f.revokeStatus != 0 && f.revokeStatus != http.StatusNoContent {
			http.Error(w, "revoke", f.revokeStatus)
			return
		}
		f.revoked = append(f.revoked, strings.Split(r.URL.Path, "/")[4])
		w.WriteHeader(http.StatusNoContent)
	case r.URL.Path == "/graphql" && auth == "Bearer analytics-token":
		b, _ := io.ReadAll(r.Body)
		if !strings.Contains(string(b), `"account":"account-id"`) || !strings.Contains(string(b), `"from":"2026-12-01"`) {
			http.Error(w, "query", http.StatusBadRequest)
			return
		}
		fmt.Fprintf(w, `{"data":{"viewer":{"accounts":[{"callsTurnUsageAdaptiveGroups":[{"dimensions":{"keyId":"key-id"},"sum":{"egressBytes":%d}},
			{"dimensions":{"keyId":"other"},"sum":{"egressBytes":99000000000}}]}]}},"errors":null}`, f.used)
	default:
		http.Error(w, "unknown", http.StatusForbidden)
	}
}

var cloudEnv = map[string]string{"SF_RELAY_KEYS": key, "SF_CLOUDFLARE_TURN_KEY_ID": "key-id", "SF_CLOUDFLARE_TURN_TOKEN": "turn-token", "SF_CLOUDFLARE_MONTHLY_GB": "10",
	"SF_CLOUDFLARE_ACCOUNT_ID": "account-id", "SF_CLOUDFLARE_ANALYTICS_TOKEN": "analytics-token"}

func with(base map[string]string, more ...string) map[string]string {
	out := map[string]string{}
	for k, v := range base {
		out[k] = v
	}
	for i := 0; i < len(more); i += 2 {
		out[more[i]] = more[i+1]
	}
	return out
}

func startCloud(t *testing.T, env map[string]string) (*fakeCloudflare, *Cloudflare) {
	f := &fakeCloudflare{}
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	cfg := testConfig(t, env).Cloudflare
	cfg.turnURL, cfg.graphURL = srv.URL+"/keys", srv.URL+"/graphql"
	return f, NewCloudflare(cfg)
}

func TestCloudflareCredentialsAndLimit(t *testing.T) {
	f, c := startCloud(t, cloudEnv)
	now := time.Date(2026, 12, 25, 12, 0, 0, 0, time.UTC)
	step := func(after time.Duration) *iceServer {
		now = now.Add(after)
		c.step(t.Context(), now)
		return c.Server()
	}
	f.fail = true
	if step(0) != nil {
		t.Fatal("nobody knows what was used")
	}
	f.fail = false
	s := step(6 * time.Minute)
	if s == nil || s.Username != "user1" || s.Credential != "pass" || len(s.URLs) != 3 {
		t.Fatalf("got %+v", s)
	}
	for range 60 {
		step(10 * time.Minute)
	}
	if f.made != 1 {
		t.Fatalf("%d credentials in 10 hours", f.made)
	}
	if step(3*time.Hour).Username != "user2" {
		t.Fatal("new ones long before the old ones end")
	}
	f.used = 10e9
	if step(6*time.Minute) != nil || len(f.revoked) != 2 {
		t.Fatalf("the month is used up, revoked %v", f.revoked)
	}
	step(time.Minute)
	if len(f.revoked) != 2 {
		t.Fatal("once is enough")
	}
	f.used = 5
	if s := step(6 * time.Minute); s == nil || s.Username != "user3" {
		t.Fatal("a new month")
	}
	f.fail = true
	if step(time.Hour) == nil {
		t.Fatal("a short failure of Cloudflare's statistics changes nothing")
	}
	for range 6 {
		step(time.Hour)
	}
	if c.Server() != nil {
		t.Fatal("nobody has known the costs for hours")
	}
	if c.errors.Load() == 0 {
		t.Fatal("errors are counted")
	}
}

func TestCloudflareWithoutLimit(t *testing.T) {
	f, c := startCloud(t, map[string]string{"SF_CLOUDFLARE_OPEN": "true", "SF_CLOUDFLARE_TURN_KEY_ID": "key-id", "SF_CLOUDFLARE_TURN_TOKEN": "turn-token", "SF_CLOUDFLARE_MONTHLY_GB": "0"})
	if c.step(t.Context(), time.Now()); c.Server() == nil || f.made != 1 {
		t.Fatal("needs no statistics")
	}
}

func TestCloudflareFillsTheGaps(t *testing.T) {
	start := func(env map[string]string) (*Hub, *phone, func(string) message, **iceServer) {
		hub, url := startHub(t, env)
		cloud := &iceServer{URLs: []string{"turn:turn.cloudflare.com:3478?transport=udp"}, Username: "u", Credential: "c"}
		hub.cloud = func() *iceServer { return cloud }
		p := dial(t, url)
		return hub, p, func(k string) message { p.send(message{T: "ice", RelayKey: k}); return p.want("ice") }, &cloud
	}
	kinds := func(m message) string {
		s := ""
		for _, i := range m.Servers {
			s += map[bool]string{true: "C", false: map[bool]string{true: "O", false: "s"}[i.Username != ""]}[i.Username == "u"]
		}
		return s
	}

	// Only keys, no own relay.
	_, _, ask, _ := start(cloudEnv)
	if m := ask(""); kinds(m) != "s" || *m.Relay || m.Video != nil {
		t.Fatalf("without a key: %+v", m)
	}
	if m := ask(key); kinds(m) != "sC" || !*m.Relay || m.Video != nil {
		t.Fatalf("with a key: %+v", m)
	}

	// The own relay is open. With a key Cloudflare is not needed.
	env := with(cloudEnv, "SF_RELAY_OPEN", "true", "SF_RELAY_PUBLIC_IP", "203.0.113.5", "SF_RELAY_MONTHLY_GB", "0")
	hub, p, ask, cloud := start(with(env, "SF_CLOUDFLARE_OPEN", "true", "SF_CLOUDFLARE_VIDEO_KBIT", "500"))
	if m := ask(key); kinds(m) != "sO" {
		t.Fatalf("own relay first: %+v", m)
	}
	if m := ask(""); kinds(m) != "sO" || *m.Video != 1000 {
		t.Fatalf("own relay first: %+v", m)
	}
	hub.RelayLevel(levelSound, nil)
	if m := p.want("relay"); !*m.Relay || *m.Video != 0 {
		t.Fatalf("got %+v", m)
	}
	hub.RelayLevel(levelOff, nil)
	if m := p.want("ice"); kinds(m) != "sC" || !*m.Relay || *m.Video != 500 {
		t.Fatalf("Cloudflare takes over without a question: %+v", m)
	}
	*cloud = nil
	hub.RelayLevel(levelOff, nil)
	if m := p.want("ice"); kinds(m) != "s" || *m.Relay || *m.Video != 0 {
		t.Fatalf("both used up: %+v", m)
	}
	hub.RelayLevel(levelFull, nil)
	if m := p.want("relay"); !*m.Relay || *m.Video != 1000 {
		t.Fatalf("own relay is back: %+v", m)
	}

	// Not for everybody.
	hub, p, ask, _ = start(env)
	ask("")
	hub.RelayLevel(levelOff, nil)
	if m := p.want("relay"); *m.Relay || *m.Video != 0 {
		t.Fatalf("got %+v", m)
	}
	// Always both.
	_, _, ask, _ = start(with(env, "SF_CLOUDFLARE_ALWAYS", "true"))
	if m := ask(key); kinds(m) != "sOC" {
		t.Fatalf("got %+v", m)
	}
}

func TestCloudflareConfig(t *testing.T) {
	for _, env := range []map[string]string{
		with(cloudEnv, "SF_CLOUDFLARE_TURN_TOKEN", ""), with(cloudEnv, "SF_CLOUDFLARE_MONTHLY_GB", ""), with(cloudEnv, "SF_CLOUDFLARE_ACCOUNT_ID", ""),
		with(cloudEnv, "SF_CLOUDFLARE_ANALYTICS_TOKEN", ""), with(cloudEnv, "SF_RELAY_KEYS", ""), with(cloudEnv, "SF_CLOUDFLARE_TURN_KEY_ID", ""),
		with(cloudEnv, "SF_RELAY_OPEN", "true", "SF_RELAY_MONTHLY_GB", "0"), with(cloudEnv, "SF_CLOUDFLARE_ALWAYS", "1"),
	} {
		if _, err := LoadConfig(func(k string) string { return env[k] }); err == nil {
			t.Errorf("%v must be refused", env)
		}
	}
	if c := testConfig(t, cloudEnv); c.RelayEnabled() || !strings.Contains(c.CloudflareSummary(), "10 GB") {
		t.Error("the keys are only for Cloudflare here")
	}
}

func TestCloudflareRevoke404IsForgotten(t *testing.T) {
	f, c := startCloud(t, cloudEnv)
	now := time.Date(2026, 12, 25, 12, 0, 0, 0, time.UTC)
	c.step(t.Context(), now)
	if c.Server() == nil || len(c.issued) != 1 {
		t.Fatalf("expected issued credential")
	}
	f.used = 10e9
	f.revokeStatus = http.StatusNotFound
	c.step(t.Context(), now.Add(6*time.Minute))
	if len(c.issued) != 0 || c.errors.Load() != 0 {
		t.Fatalf("404 must forget credential without error: issued=%d errors=%d", len(c.issued), c.errors.Load())
	}
	// Next tick must not retry or count errors.
	c.step(t.Context(), now.Add(7*time.Minute))
	if len(c.issued) != 0 || c.errors.Load() != 0 {
		t.Fatalf("unexpected retry after 404: issued=%d errors=%d", len(c.issued), c.errors.Load())
	}
}
