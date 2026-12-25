package main

import (
	"fmt"
	"net"
	"net/netip"
	"net/url"
	"os"
	"strconv"
	"strings"
)

const maxOtherServers = 2

// Config comes from environment variables only. DEPLOY.md documents them.
type Config struct {
	Listen         string
	MetricsListen  string
	PublicHost     string
	TrustedProxies []netip.Prefix
	OtherServers   []string

	StunListen     string
	StunPublicPort int
	StunHost       string
	RelayHost      string
	RelayKeys      []string
	RelayPublicIP  net.IP
	RelayBindIP    string
	RelayPortMin   uint16
	RelayPortMax   uint16
	PeerAllowed    func(net.IP) bool // tests relay between loopback addresses
	TLSListen      string
	TLSPublicPort  int
	TLSCert        string
	TLSKey         string

	MaxConnections      int
	MaxConnectionsPerIP int
}

func (c *Config) RelayEnabled() bool { return len(c.RelayKeys) > 0 }

func LoadConfig(getenv func(string) string) (*Config, error) {
	str := func(name, def string) string {
		if v := strings.TrimSpace(getenv("SF_" + name)); v != "" {
			return v
		}
		return def
	}
	var firstErr error
	fail := func(name string, err error) {
		if firstErr == nil {
			firstErr = fmt.Errorf("SF_%s: %w", name, err)
		}
	}
	num := func(name string, def, min, max int) int {
		n, err := strconv.Atoi(str(name, strconv.Itoa(def)))
		if err == nil && (n < min || n > max) {
			err = fmt.Errorf("must be between %d and %d", min, max)
		}
		if err != nil {
			fail(name, err)
		}
		return n
	}

	c := &Config{
		Listen:              str("LISTEN", "127.0.0.1:8080"),
		MetricsListen:       str("METRICS_LISTEN", ""),
		PublicHost:          str("PUBLIC_HOST", "schlummerfunk.hexe.monster"),
		StunListen:          str("STUN_LISTEN", ":3478"),
		StunPublicPort:      num("STUN_PUBLIC_PORT", 3478, 1, 65535),
		RelayHost:           str("RELAY_HOST", ""),
		PeerAllowed:         peerAllowed,
		RelayBindIP:         str("RELAY_BIND_IP", "0.0.0.0"),
		RelayPortMin:        uint16(num("RELAY_PORT_MIN", 49160, 1024, 65535)),
		RelayPortMax:        uint16(num("RELAY_PORT_MAX", 49359, 1024, 65535)),
		TLSListen:           str("TLS_LISTEN", ""),
		TLSPublicPort:       num("TLS_PUBLIC_PORT", 5349, 1, 65535),
		TLSCert:             str("TLS_CERT", ""),
		TLSKey:              str("TLS_KEY", ""),
		MaxConnections:      num("MAX_CONNECTIONS", 5000, 1, 1000000),
		MaxConnectionsPerIP: num("MAX_CONNECTIONS_PER_IP", 32, 1, 100000),
	}

	c.StunHost = str("STUN_HOST", c.PublicHost)

	for _, p := range splitList(str("TRUSTED_PROXIES", "127.0.0.0/8,::1/128")) {
		prefix, err := netip.ParsePrefix(p)
		if err != nil {
			fail("TRUSTED_PROXIES", err)
			break
		}
		c.TrustedProxies = append(c.TrustedProxies, prefix)
	}

	c.OtherServers = splitList(str("OTHER_SERVERS", ""))
	for _, s := range c.OtherServers {
		u, err := url.Parse(s)
		if err != nil || u.Host == "" || u.User != nil || !(u.Scheme == "wss" || u.Scheme == "ws" && u.Hostname() == "127.0.0.1") {
			fail("OTHER_SERVERS", fmt.Errorf("%q must look like wss://host", s))
		}
	}
	if len(c.OtherServers) > maxOtherServers {
		fail("OTHER_SERVERS", fmt.Errorf("phones use at most %d", maxOtherServers))
	}

	keys := str("RELAY_KEYS", "")
	if file := str("RELAY_KEYS_FILE", ""); file != "" {
		b, err := os.ReadFile(file)
		if err != nil {
			fail("RELAY_KEYS_FILE", err)
		}
		keys += "\n" + string(b)
	}
	c.RelayKeys = splitList(keys)
	for _, k := range c.RelayKeys {
		if len(k) < 16 {
			fail("RELAY_KEYS", fmt.Errorf("a key needs at least 16 characters"))
		}
	}
	if c.RelayEnabled() {
		c.RelayPublicIP = net.ParseIP(str("RELAY_PUBLIC_IP", "")).To4()
		if c.RelayPublicIP == nil {
			fail("RELAY_PUBLIC_IP", fmt.Errorf("a public IPv4 address is required when relay keys are set"))
		}
		if c.StunListen == "off" {
			fail("STUN_LISTEN", fmt.Errorf("must not be off when relay keys are set"))
		}
	}
	if c.RelayPortMin > c.RelayPortMax {
		fail("RELAY_PORT_MIN", fmt.Errorf("must not be above SF_RELAY_PORT_MAX"))
	}
	if c.TLSListen != "" && (c.TLSCert == "" || c.TLSKey == "") {
		fail("TLS_LISTEN", fmt.Errorf("needs SF_TLS_CERT and SF_TLS_KEY"))
	}
	return c, firstErr
}

func splitList(s string) []string {
	return strings.FieldsFunc(s, func(r rune) bool { return r == ',' || r == '\n' || r == '\r' || r == ' ' || r == '\t' })
}
