package main

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/hex"
	"fmt"
	"io"
	"log/slog"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/logging"
	"github.com/pion/turn/v5"
)

const credentialLifetime = 24 * time.Hour

// IceService runs STUN for everybody and TURN for holders of a relay key, or for everybody.
type IceService struct {
	cfg    *Config
	secret string // new for every start: phones ask for new credentials whenever they connect
	server *turn.Server
	relay  *relayNet
	limits *Limits
	cloud  *Cloudflare // nil: not used
	allocs atomic.Int64
	errors atomic.Uint64
}

func StartIce(cfg *Config) (*IceService, error) {
	b := make([]byte, 32)
	rand.Read(b)
	limits, err := NewLimits(cfg, time.Now())
	if err != nil {
		return nil, err
	}
	s := &IceService{cfg: cfg, secret: hex.EncodeToString(b), limits: limits, relay: newRelayNet(cfg.RelayPublicIP, limits)}
	if cfg.StunListen == "off" {
		return s, nil
	}

	var relay turn.RelayAddressGenerator = s.relay
	if !cfg.RelayEnabled() {
		relay = &turn.RelayAddressGeneratorNone{Address: "127.0.0.1"}
	}
	permit := func(_ net.Addr, ip net.IP) bool { return cfg.RelayEnabled() && ip.Equal(cfg.RelayPublicIP) }

	lf := logging.NewDefaultLoggerFactory()
	lf.Writer = io.Discard // its messages contain IP addresses
	conf := turn.ServerConfig{
		Realm: cfg.PublicHost, LoggerFactory: lf, StrictAddressFamily: true,
		AuthHandler: turn.LongTermTURNRESTAuthHandler(s.secret, lf.NewLogger("auth")),
		QuotaHandler: func(user, _ string, src net.Addr) bool {
			_, open := openUser(user)
			return !open || limits.admit(addrPrefix(src))
		},
		EventHandler: turn.EventHandler{
			OnAllocationCreated: func(src, _ net.Addr, _, _, _ string, relayed net.Addr, _ int) {
				s.allocs.Add(1)
				if c := s.relay.at(relayed); c != nil {
					limits.opened(c, addrPrefix(src))
				}
			},
			OnAllocationDeleted: func(src, _ net.Addr, _, _, _ string) {
				s.allocs.Add(-1)
				limits.closed(addrPrefix(src))
			},
			OnAllocationError: func(_, _ net.Addr, _, _ string) { s.errors.Add(1) },
		},
	}
	if !cfg.RelayEnabled() {
		conf.AuthHandler = func(*turn.RequestAttributes) (string, []byte, bool) { return "", nil, false }
	}

	opened := 0
	var lastErr error
	for _, network := range []string{"udp4", "udp6"} {
		pc, err := net.ListenPacket(network, cfg.StunListen)
		if err != nil {
			lastErr = err // normal for hosts without IPv6 or for a listen address of one family
			continue
		}
		opened++
		conf.PacketConnConfigs = append(conf.PacketConnConfigs,
			turn.PacketConnConfig{PacketConn: pc, RelayAddressGenerator: relay, PermissionHandler: permit})
	}
	if opened == 0 {
		return nil, fmt.Errorf("STUN listener: %w", lastErr)
	}
	if cfg.RelayEnabled() {
		l, err := net.Listen("tcp", cfg.StunListen)
		if err != nil {
			return nil, fmt.Errorf("relay TCP listener: %w", err)
		}
		conf.ListenerConfigs = append(conf.ListenerConfigs,
			turn.ListenerConfig{Listener: l, RelayAddressGenerator: relay, PermissionHandler: permit})
		if cfg.TLSListen != "" {
			certs := &certLoader{certFile: cfg.TLSCert, keyFile: cfg.TLSKey}
			if _, err := certs.get(nil); err != nil {
				return nil, fmt.Errorf("relay TLS certificate: %w", err)
			}
			l, err := tls.Listen("tcp", cfg.TLSListen, &tls.Config{GetCertificate: certs.get, MinVersion: tls.VersionTLS12})
			if err != nil {
				return nil, fmt.Errorf("relay TLS listener: %w", err)
			}
			conf.ListenerConfigs = append(conf.ListenerConfigs,
				turn.ListenerConfig{Listener: l, RelayAddressGenerator: relay, PermissionHandler: permit})
		}
	}
	server, err := turn.NewServer(conf)
	if err != nil {
		return nil, err
	}
	s.server = server
	return s, nil
}

func (s *IceService) Close() {
	if s.server != nil {
		s.server.Close()
	}
	s.limits.tick(time.Now())
	s.limits.saveOrLog()
}

// Watch keeps the limits up to date and tells phones about changes.
func (s *IceService) Watch(ctx context.Context, hub *Hub) {
	saved := time.Now()
	t := time.NewTicker(tickEvery)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-t.C:
			s.limits.tick(now)
			hub.RelayLevel(s.limits.level.Load(), s.usedUp())
			if now.Sub(saved) >= saveEvery {
				saved = now
				s.limits.saveOrLog()
			}
		}
	}
}

// usedUp lists the clients whose internet connection has used its daily amount.
func (s *IceService) usedUp() map[string]bool {
	out := map[string]bool{}
	s.relay.mu.RLock()
	defer s.relay.mu.RUnlock()
	for _, c := range s.relay.conns {
		if a := c.owner.Load(); c.open && a != nil && s.limits.usedUp(a) {
			out[c.client] = true
		}
	}
	return out
}

// Servers is what a phone gets as ICE configuration. user is empty for phones that may not use the relay.
func (s *IceService) Servers(user string) ([]iceServer, int) {
	if s.cfg.StunListen == "off" && s.cfg.StunHost == s.cfg.PublicHost {
		return []iceServer{}, 0
	}
	out := []iceServer{{URLs: []string{"stun:" + net.JoinHostPort(s.cfg.StunHost, fmt.Sprint(s.cfg.StunPublicPort))}}}
	if user != "" && s.cfg.RelayEnabled() {
		user, pass, err := turn.GenerateLongTermTURNRESTCredentials(s.secret, user, credentialLifetime)
		if err != nil {
			slog.Error("relay credentials", "err", err)
			return out, 0
		}
		// The address works without any DNS name, also when the public name leads to a proxy such as Cloudflare.
		plain, secure := s.cfg.RelayHost, s.cfg.RelayHost
		if plain == "" {
			plain, secure = s.cfg.RelayPublicIP.String(), s.cfg.PublicHost // a certificate needs a name
		}
		host := net.JoinHostPort(plain, fmt.Sprint(s.cfg.StunPublicPort))
		urls := []string{"turn:" + host + "?transport=udp", "turn:" + host + "?transport=tcp"}
		if s.cfg.TLSListen != "" {
			urls = append(urls, "turns:"+net.JoinHostPort(secure, fmt.Sprint(s.cfg.TLSPublicPort))+"?transport=tcp")
		}
		out = append(out, iceServer{URLs: urls, Username: user, Credential: pass})
	}
	return out, int(credentialLifetime.Seconds())
}

// certLoader picks up renewed certificates without a restart.
type certLoader struct {
	certFile, keyFile string
	mu                sync.Mutex
	cert              *tls.Certificate
	modified, checked time.Time
}

func (l *certLoader) get(*tls.ClientHelloInfo) (*tls.Certificate, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.cert != nil && time.Since(l.checked) < time.Minute {
		return l.cert, nil
	}
	l.checked = time.Now()
	st, err := os.Stat(l.certFile)
	if err == nil && (l.cert == nil || !st.ModTime().Equal(l.modified)) {
		var c tls.Certificate
		if c, err = tls.LoadX509KeyPair(l.certFile, l.keyFile); err == nil {
			l.cert, l.modified = &c, st.ModTime()
		}
	}
	if l.cert != nil {
		return l.cert, nil // keep the old one while a renewal is half written
	}
	return nil, err
}
