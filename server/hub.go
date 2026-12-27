package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"golang.org/x/time/rate"
)

const (
	maxMessageBytes = 64 << 10
	maxTopics       = 16
	sendQueue       = 128
	maxQueuedBytes  = 1 << 20
	idleTimeout     = 90 * time.Second
	writeTimeout    = 10 * time.Second
)

var topicPattern = regexp.MustCompile(`^[0-9a-f]{32}$`)

type message struct {
	T        string      `json:"t"`
	V        int         `json:"v,omitempty"`
	Topic    string      `json:"topic,omitempty"`
	Role     string      `json:"role,omitempty"`
	Data     string      `json:"data,omitempty"`
	RelayKey string      `json:"relayKey,omitempty"`
	Online   *bool       `json:"online,omitempty"`
	Code     string      `json:"code,omitempty"`
	Servers  []iceServer `json:"servers,omitempty"`
	Relay    *bool       `json:"relay,omitempty"`
	TTL      int         `json:"ttl,omitempty"`
	Video    *int        `json:"video,omitempty"` // kbit/s that each phone may send through the relay, absent: no limit
	Others   []string    `json:"others,omitempty"`
}

type iceServer struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

// client is one WebSocket connection. topics is guarded by Hub.mu.
type client struct {
	send   chan message
	cancel context.CancelFunc
	topics map[string]int
	queued atomic.Int64 // bytes

	id string // in the relay credentials, says nothing about the phone
	// Guarded by Hub.mu.
	asked bool  // for ICE servers
	keyed bool  // with an accepted key
	level int32 // of the own relay, as it was told; not for phones with a key
	cloud bool  // it has got the relay of Cloudflare
}

// deliver never blocks: a client that does not read is disconnected and will reconnect.
func (c *client) deliver(m message) {
	if c.queued.Add(int64(len(m.Data))) > maxQueuedBytes {
		c.cancel()
		return
	}
	select {
	case c.send <- m:
	default:
		c.cancel()
	}
}

// Hub connects the two roles of a topic. It only sees encrypted messages and stores nothing.
type Hub struct {
	cfg *Config
	ice func(user string) ([]iceServer, int)
	// cloud is the relay of Cloudflare, nil if there is none at the moment.
	cloud func() *iceServer

	mu       sync.Mutex
	topics   map[string]*[2]*client // index: 0 baby, 1 parent
	clients  map[*client]bool
	level    int32 // of the relay for phones without a key
	perIP    map[netip.Prefix]int
	guesses  map[netip.Prefix]*rate.Limiter
	conns    int
	messages atomic.Uint64
	rejected atomic.Uint64
}

func NewHub(cfg *Config, ice func(string) ([]iceServer, int)) *Hub {
	return &Hub{cfg: cfg, ice: ice, cloud: func() *iceServer { return nil }, topics: map[string]*[2]*client{}, clients: map[*client]bool{},
		perIP: map[netip.Prefix]int{}, guesses: map[netip.Prefix]*rate.Limiter{}}
}

// ownRelay says whether this phone may use the relay of this server now.
func (h *Hub) ownRelay(c *client) bool {
	return h.cfg.RelayEnabled() && (c.keyed || h.cfg.RelayOpen && c.level < levelOff)
}

// cloudFor is the relay of Cloudflare if this phone gets it now. It costs money, so it normally only fills the gaps.
func (h *Hub) cloudFor(c *client) *iceServer {
	cf := h.cfg.Cloudflare
	if !(c.keyed || cf.ForAll) || h.ownRelay(c) && !cf.Always {
		return nil
	}
	return h.cloud()
}

// relayMessage tells a phone without a key what relays can do for it now.
func (h *Hub) relayMessage(c *client) message {
	m := message{T: "relay", Relay: ptr(h.ownRelay(c) || c.cloud)}
	switch {
	case h.ownRelay(c):
		m.Video = ptr(h.cfg.Relay.Video(c.level))
	case c.cloud:
		m.Video = ptr(h.cfg.Cloudflare.VideoKbit)
	case h.cfg.RelayOpen || h.cfg.Cloudflare.ForAll:
		m.Video = ptr(0)
	}
	return m
}

// iceMessage has everything for the connection. Phones understand it at any time.
func (h *Hub) iceMessage(c *client) message {
	user := ""
	if h.ownRelay(c) {
		user = openPrefix + c.id
		if c.keyed {
			user = "key"
		}
	}
	extra := h.cloudFor(c)
	c.cloud = extra != nil
	m := h.relayMessage(c)
	m.T = "ice"
	if c.keyed {
		m.Video = nil
	}
	m.Servers, m.TTL = h.ice(user)
	if extra != nil {
		m.Servers = append(m.Servers, *extra)
		if m.TTL == 0 {
			m.TTL = int(cloudLifetime.Seconds())
		}
	}
	return m
}

// RelayLevel tells phones about changes. usedUp are those without a key that had enough for today.
func (h *Hub) RelayLevel(level int32, usedUp map[string]bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.level = level
	for c := range h.clients {
		if !c.asked {
			continue
		}
		own := level
		if usedUp[c.id] {
			own = max(own, levelSound)
		}
		changed := !c.keyed && h.cfg.RelayOpen && own != c.level
		c.level = own
		if (h.cloudFor(c) != nil) != c.cloud {
			c.deliver(h.iceMessage(c)) // other servers
		} else if changed {
			c.deliver(h.relayMessage(c))
		}
	}
}

// relayAccess answers a phone that asks for the relay.
func (h *Hub) relayAccess(c *client, key string, ip netip.Prefix) (m message, code string) {
	allowed, code := h.relayAllowed(key, ip)
	h.mu.Lock()
	defer h.mu.Unlock()
	c.level = max(h.level, min(c.level, levelSound))
	c.asked, c.keyed = true, allowed
	return h.iceMessage(c), code
}

func ptr[T any](v T) *T { return &v }

func (h *Hub) join(c *client, topic string, role int) (code string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if old, ok := c.topics[topic]; ok && old != role {
		return "bad-message"
	}
	if _, ok := c.topics[topic]; !ok && len(c.topics) >= maxTopics {
		return "too-many-topics"
	}
	slots := h.topics[topic]
	if slots == nil {
		slots = &[2]*client{}
		h.topics[topic] = slots
	}
	if old := slots[role]; old != nil && old != c {
		// Usually a dead connection of the same phone after a network change.
		delete(old.topics, topic)
		old.deliver(message{T: "error", Code: "replaced", Topic: topic})
	}
	slots[role] = c
	c.topics[topic] = role
	other := slots[1-role]
	c.deliver(message{T: "peer", Topic: topic, Online: ptr(other != nil)})
	if other != nil {
		other.deliver(message{T: "peer", Topic: topic, Online: ptr(true)})
	}
	return ""
}

func (h *Hub) leaveLocked(c *client, topic string) {
	role, ok := c.topics[topic]
	if !ok {
		return
	}
	delete(c.topics, topic)
	slots := h.topics[topic]
	if slots == nil || slots[role] != c {
		return
	}
	slots[role] = nil
	if other := slots[1-role]; other != nil {
		other.deliver(message{T: "peer", Topic: topic, Online: ptr(false)})
	} else {
		delete(h.topics, topic)
	}
}

func (h *Hub) leave(c *client, topic string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.leaveLocked(c, topic)
}

func (h *Hub) forward(c *client, m message) (code string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	role, ok := c.topics[m.Topic]
	if !ok {
		return "bad-message"
	}
	if other := h.topics[m.Topic][1-role]; other != nil {
		other.deliver(message{T: "msg", Topic: m.Topic, Data: m.Data})
		h.messages.Add(1)
	}
	return ""
}

// relayAllowed checks the key in constant time. Wrong keys are counted per address; the caller disconnects
// clients that are "rate-limited", which together with the length of the keys makes guessing hopeless.
func (h *Hub) relayAllowed(key string, ip netip.Prefix) (ok bool, code string) {
	if key == "" || len(h.cfg.RelayKeys) == 0 && !h.cfg.RelayOpen && !h.cfg.Cloudflare.ForAll {
		return false, ""
	}
	given := sha256.Sum256([]byte(key))
	match := 0
	for _, k := range h.cfg.RelayKeys {
		want := sha256.Sum256([]byte(k))
		match |= subtle.ConstantTimeCompare(given[:], want[:])
	}
	if match == 1 {
		return true, "" // even if somebody else behind the same address is guessing
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	lim := h.guesses[ip]
	if lim == nil {
		if len(h.guesses) >= 10000 {
			// Whoever has guessed least is forgotten, so nobody gets rid of the own limit by using many addresses.
			var least netip.Prefix
			most := -1.0
			for k, l := range h.guesses {
				tokens := l.Tokens()
				if tokens >= 9.9 {
					delete(h.guesses, k)
				} else if tokens > most {
					least, most = k, tokens
				}
			}
			if len(h.guesses) >= 10000 {
				delete(h.guesses, least)
			}
		}
		lim = rate.NewLimiter(rate.Every(30*time.Second), 10)
		h.guesses[ip] = lim
	}
	if !lim.Allow() {
		return false, "rate-limited"
	}
	return false, "bad-relay-key"
}

func (h *Hub) admit(c *client, ip netip.Prefix) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.conns >= h.cfg.MaxConnections || h.perIP[ip] >= h.cfg.MaxConnectionsPerIP {
		h.rejected.Add(1)
		return false
	}
	h.conns++
	h.clients[c] = true
	h.perIP[ip]++
	return true
}

func (h *Hub) drop(c *client, ip netip.Prefix) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for topic := range c.topics {
		h.leaveLocked(c, topic)
	}
	h.conns--
	delete(h.clients, c)
	if h.perIP[ip]--; h.perIP[ip] <= 0 {
		delete(h.perIP, ip)
	}
}

func (h *Hub) counts() (conns, topics int) {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.conns, len(h.topics)
}

// clientPrefix is the address used for limits: IPv4 /32, IPv6 /64. It is never logged.
func (h *Hub) clientPrefix(r *http.Request) netip.Prefix {
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	addr, _ := netip.ParseAddr(host)
	addr = addr.Unmap()
	trusted := func(a netip.Addr) bool {
		for _, p := range h.cfg.TrustedProxies {
			if p.Contains(a) {
				return true
			}
		}
		return false
	}
	if trusted(addr) {
		parts := strings.Split(strings.Join(r.Header.Values("X-Forwarded-For"), ","), ",")
		for i := len(parts) - 1; i >= 0; i-- {
			a, err := netip.ParseAddr(strings.TrimSpace(parts[i]))
			if err != nil {
				break
			}
			addr = a.Unmap()
			if !trusted(addr) {
				break
			}
		}
	}
	return limitPrefix(addr)
}

func (h *Hub) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	ip := h.clientPrefix(r)
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	c := &client{send: make(chan message, sendQueue), cancel: cancel, topics: map[string]int{}, id: rand.Text()}
	if !h.admit(c, ip) {
		http.Error(w, "too many connections", http.StatusTooManyRequests)
		return
	}
	defer h.drop(c, ip)

	ws, err := websocket.Accept(w, r, nil)
	if err != nil {
		return
	}
	defer ws.CloseNow()
	ws.SetReadLimit(maxMessageBytes)

	go func() {
		defer cancel()
		for {
			select {
			case <-ctx.Done():
				return
			case m := <-c.send:
				c.queued.Add(-int64(len(m.Data)))
				b, _ := json.Marshal(m)
				wctx, done := context.WithTimeout(ctx, writeTimeout)
				err := ws.Write(wctx, websocket.MessageText, b)
				done()
				if err != nil {
					return
				}
			}
		}
	}()

	c.deliver(message{T: "welcome", V: 1, Others: h.cfg.OtherServers})
	limit := rate.NewLimiter(20, 100)
	wrongKeys := 0
	for {
		rctx, done := context.WithTimeout(ctx, idleTimeout)
		_, b, err := ws.Read(rctx)
		done()
		if err != nil {
			return
		}
		if !limit.Allow() {
			slog.Debug("client disconnected: rate limit")
			ws.Close(websocket.StatusPolicyViolation, "rate-limited")
			return
		}
		var m message
		code := ""
		if json.Unmarshal(b, &m) != nil {
			code = "bad-message"
		} else {
			switch m.T {
			case "ping":
				c.deliver(message{T: "pong"})
			case "join":
				role := map[string]int{"baby": 0, "parent": 1}
				if i, ok := role[m.Role]; ok && topicPattern.MatchString(m.Topic) {
					code = h.join(c, m.Topic, i)
				} else {
					code = "bad-message"
				}
			case "leave":
				h.leave(c, m.Topic)
			case "msg":
				code = h.forward(c, m)
			case "ice":
				var answer message
				answer, code = h.relayAccess(c, m.RelayKey, ip)
				c.deliver(answer)
				if code == "rate-limited" {
					if wrongKeys++; wrongKeys > 3 {
						ws.Close(websocket.StatusPolicyViolation, "rate-limited")
						return
					}
				}
			default:
				// A newer app may know more types than this server.
			}
		}
		if code != "" {
			c.deliver(message{T: "error", Code: code, Topic: m.Topic})
		}
	}
}
