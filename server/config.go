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
	RelayOpen      bool // for phones without a key too
	StateFile      string

	RelayMonthlyBytes int64
	RelayAddressBytes int64 // a day
	RelayMaxBits      int64 // a second

	TLSListen     string
	TLSPublicPort int
	TLSCert       string
	TLSKey        string

	MaxConnections      int
	MaxConnectionsPerIP int
}

func (c *Config) RelayEnabled() bool { return c.RelayOpen || len(c.RelayKeys) > 0 }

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
		StateFile:           str("STATE_FILE", ""),
		RelayMonthlyBytes:   int64(num("RELAY_MONTHLY_GB", 0, 0, 1000000)) * 1e9,
		RelayAddressBytes:   int64(num("RELAY_DAILY_GB_PER_IP", 5, 0, 100000)) * 1e9,
		RelayMaxBits:        int64(num("RELAY_MAX_MBIT", 100, 1, 100000)) * 1e6,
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

	switch v := str("RELAY_OPEN", "false"); v {
	case "true", "false":
		c.RelayOpen = v == "true"
	default:
		fail("RELAY_OPEN", fmt.Errorf("must be true or false"))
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
			fail("RELAY_PUBLIC_IP", fmt.Errorf("a public IPv4 address is required for the relay"))
		}
		if c.StunListen == "off" {
			fail("STUN_LISTEN", fmt.Errorf("must not be off, the relay needs it"))
		}
	}
	if c.RelayOpen && str("RELAY_MONTHLY_GB", "") == "" {
		fail("RELAY_MONTHLY_GB", fmt.Errorf("a relay for everybody needs a limit, or 0 if traffic costs nothing"))
	}
	if c.RelayMonthlyBytes > 0 && c.StateFile == "" {
		fail("STATE_FILE", fmt.Errorf("needed to remember what was used this month"))
	}
	if c.TLSListen != "" && (c.TLSCert == "" || c.TLSKey == "") {
		fail("TLS_LISTEN", fmt.Errorf("needs SF_TLS_CERT and SF_TLS_KEY"))
	}
	return c, firstErr
}

// RelaySummary is for the operator, to see what is in effect.
func (c *Config) RelaySummary() string {
	if !c.RelayEnabled() {
		return "off"
	}
	limit := func(n int64, unit string) string {
		if n == 0 {
			return "no limit " + unit
		}
		return fmt.Sprintf("%d GB %s", n/1e9, unit)
	}
	if !c.RelayOpen {
		return fmt.Sprintf("only with a key (%d keys), no limits", len(c.RelayKeys))
	}
	return fmt.Sprintf("for everybody, %d Mbit/s, %s, %s, %d keys without limits", c.RelayMaxBits/1e6,
		limit(c.RelayMonthlyBytes, "a month"), limit(c.RelayAddressBytes, "a day for each address"), len(c.RelayKeys))
}

func splitList(s string) []string {
	return strings.FieldsFunc(s, func(r rune) bool { return r == ',' || r == '\n' || r == '\r' || r == ' ' || r == '\t' })
}
