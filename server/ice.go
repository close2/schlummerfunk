package main

import (
	"crypto/rand"
	"crypto/tls"
	"encoding/hex"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/netip"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/logging"
	"github.com/pion/turn/v5"
)

const credentialLifetime = 24 * time.Hour

// blockedPrefixes are targets the relay refuses, so that it is no door into a private network.
var blockedPrefixes = func() (out []netip.Prefix) {
	for _, s := range []string{
		"0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
		"192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16", "198.18.0.0/15",
		"198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/3",
		"::/127", "64:ff9b::/96", "64:ff9b:1::/48", "2001::/32", "2002::/16", "fc00::/7", "fe80::/10", "ff00::/8",
	} {
		out = append(out, netip.MustParsePrefix(s))
	}
	return
}()

func peerAllowed(ip net.IP) bool {
	a, ok := netip.AddrFromSlice(ip)
	if !ok {
		return false
	}
	a = a.Unmap()
	for _, p := range blockedPrefixes {
		if p.Contains(a) {
			return false
		}
	}
	return true
}

// IceService runs STUN for everybody and TURN for holders of a relay key.
type IceService struct {
	cfg    *Config
	secret string // new for every start: phones ask for new credentials whenever they connect
	server *turn.Server
	allocs atomic.Int64
	errors atomic.Uint64
}

func StartIce(cfg *Config) (*IceService, error) {
	b := make([]byte, 32)
	rand.Read(b)
	s := &IceService{cfg: cfg, secret: hex.EncodeToString(b)}
	if cfg.StunListen == "off" {
		return s, nil
	}

	var relay turn.RelayAddressGenerator = &turn.RelayAddressGeneratorPortRange{
		RelayAddress: cfg.RelayPublicIP, Address: cfg.RelayBindIP,
		MinPort: cfg.RelayPortMin, MaxPort: cfg.RelayPortMax, MaxRetries: 50,
	}
	if !cfg.RelayEnabled() {
		relay = &turn.RelayAddressGeneratorNone{Address: "127.0.0.1"}
	}
	permit := func(_ net.Addr, ip net.IP) bool { return cfg.RelayEnabled() && cfg.PeerAllowed(ip) }

	lf := logging.NewDefaultLoggerFactory()
	lf.Writer = io.Discard // its messages contain IP addresses
	conf := turn.ServerConfig{
		Realm: cfg.PublicHost, LoggerFactory: lf, StrictAddressFamily: true,
		AuthHandler: turn.LongTermTURNRESTAuthHandler(s.secret, lf.NewLogger("auth")),
		QuotaHandler: func(string, string, net.Addr) bool {
			return s.allocs.Load() < int64(cfg.RelayPortMax-cfg.RelayPortMin)+1
		},
		EventHandler: turn.EventHandler{
			OnAllocationCreated: func(_, _ net.Addr, _, _, _ string, _ net.Addr, _ int) { s.allocs.Add(1) },
			OnAllocationDeleted: func(_, _ net.Addr, _, _, _ string) { s.allocs.Add(-1) },
			OnAllocationError:   func(_, _ net.Addr, _, _ string) { s.errors.Add(1) },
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
}

// Servers is what a phone gets as ICE configuration.
func (s *IceService) Servers(relay bool) ([]iceServer, int) {
	if s.cfg.StunListen == "off" && s.cfg.StunHost == s.cfg.PublicHost {
		return []iceServer{}, 0
	}
	out := []iceServer{{URLs: []string{"stun:" + net.JoinHostPort(s.cfg.StunHost, fmt.Sprint(s.cfg.StunPublicPort))}}}
	if relay && s.cfg.RelayEnabled() {
		user, pass, err := turn.GenerateLongTermTURNRESTCredentials(s.secret, "sf", credentialLifetime)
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
