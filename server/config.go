package main

import (
	"fmt"
	"net"
	"net/netip"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"time"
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
	Relay             RelayLimits
	Cloudflare        CloudflareConfig
	Watch             bool // serves the page for browsers

	TLSListen     string
	TLSPublicPort int
	TLSCert       string
	TLSKey        string

	MaxConnections      int
	MaxConnectionsPerIP int
}

// RelayLimits are the thresholds for phones without a key. DEPLOY.md explains them.
type RelayLimits struct {
	BusyPercent, FullPercent, CalmPercent int // of RelayMaxBits
	StepAfter, CalmAfter                  time.Duration

	MonthSoundPercent                             int // of the monthly amount
	DayLowPercent, DaySoundPercent, DayOffPercent int // of the share of a day

	VideoKbit, VideoLowKbit, SoundKbit, ControlKbit int // for each phone
	AddressKbit, AddressLateKbit                    int // sound of one internet connection
	SmallPacket                                     int // bytes
	AllocationsPerAddress, MaxAllocations           int
}

// RelayEnabled is about the relay of this server, not the one of Cloudflare.
func (c *Config) RelayEnabled() bool {
	return c.RelayPublicIP != nil && (c.RelayOpen || len(c.RelayKeys) > 0)
}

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

	c.Relay = RelayLimits{
		BusyPercent:           num("RELAY_BUSY_PERCENT", 80, 1, 1000),
		FullPercent:           num("RELAY_FULL_PERCENT", 100, 1, 1000),
		CalmPercent:           num("RELAY_CALM_PERCENT", 50, 1, 1000),
		StepAfter:             time.Duration(num("RELAY_STEP_SECONDS", 15, 5, 3600)) * time.Second,
		CalmAfter:             time.Duration(num("RELAY_CALM_SECONDS", 300, 5, 86400)) * time.Second,
		MonthSoundPercent:     num("RELAY_MONTH_SOUND_PERCENT", 90, 1, 100),
		DayLowPercent:         num("RELAY_DAY_LOW_PERCENT", 100, 1, 10000),
		DaySoundPercent:       num("RELAY_DAY_SOUND_PERCENT", 200, 1, 10000),
		DayOffPercent:         num("RELAY_DAY_OFF_PERCENT", 500, 1, 10000),
		VideoKbit:             num("RELAY_VIDEO_KBIT", 1000, 100, 100000),
		VideoLowKbit:          num("RELAY_VIDEO_LOW_KBIT", 300, 100, 100000),
		SoundKbit:             num("RELAY_SOUND_KBIT", 256, 100, 100000),
		ControlKbit:           num("RELAY_CONTROL_KBIT", 20, 10, 100000),
		AddressKbit:           num("RELAY_SOUND_KBIT_PER_IP", 5000, 100, 10000000),
		AddressLateKbit:       num("RELAY_SOUND_KBIT_PER_IP_LATE", 1000, 100, 10000000),
		SmallPacket:           num("RELAY_SMALL_PACKET", 300, 200, 1500),
		AllocationsPerAddress: num("RELAY_ALLOCATIONS_PER_IP", 200, 10, 50000),
		MaxAllocations:        num("RELAY_MAX_ALLOCATIONS", 20000, 10, 50000),
	}
	ordered := func(names string, values ...int) {
		if !slices.IsSorted(values) {
			fail(names, fmt.Errorf("must not get smaller in this order: %v", values))
		}
	}
	r := c.Relay
	ordered("RELAY_CALM_PERCENT, SF_RELAY_BUSY_PERCENT, SF_RELAY_FULL_PERCENT", r.CalmPercent, r.BusyPercent, r.FullPercent)
	ordered("RELAY_DAY_LOW_PERCENT, SF_RELAY_DAY_SOUND_PERCENT, SF_RELAY_DAY_OFF_PERCENT", r.DayLowPercent, r.DaySoundPercent, r.DayOffPercent)
	ordered("RELAY_VIDEO_LOW_KBIT, SF_RELAY_VIDEO_KBIT", r.VideoLowKbit, r.VideoKbit)
	ordered("RELAY_SOUND_KBIT_PER_IP_LATE, SF_RELAY_SOUND_KBIT_PER_IP", r.AddressLateKbit, r.AddressKbit)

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

	yes := func(name, def string) bool {
		v := str(name, def)
		if v != "true" && v != "false" {
			fail(name, fmt.Errorf("must be true or false"))
		}
		return v == "true"
	}
	secret := func(name string) string {
		v := str(name, "")
		if file := str(name+"_FILE", ""); file != "" {
			b, err := os.ReadFile(file)
			if err != nil {
				fail(name+"_FILE", err)
			}
			v += "\n" + string(b)
		}
		return strings.TrimSpace(v)
	}
	c.RelayOpen = yes("RELAY_OPEN", "false")
	c.Watch = yes("WATCH_PAGE", "true")

	c.RelayKeys = splitList(secret("RELAY_KEYS"))
	for _, k := range c.RelayKeys {
		if len(k) < 16 {
			fail("RELAY_KEYS", fmt.Errorf("a key needs at least 16 characters"))
		}
	}
	c.Cloudflare = CloudflareConfig{
		KeyID:          str("CLOUDFLARE_TURN_KEY_ID", ""),
		Token:          secret("CLOUDFLARE_TURN_TOKEN"),
		ForAll:         yes("CLOUDFLARE_OPEN", "false"),
		Always:         yes("CLOUDFLARE_ALWAYS", "false"),
		MonthlyBytes:   int64(num("CLOUDFLARE_MONTHLY_GB", 0, 0, 1000000)) * 1e9,
		VideoKbit:      num("CLOUDFLARE_VIDEO_KBIT", 1000, 0, 100000),
		AccountID:      str("CLOUDFLARE_ACCOUNT_ID", ""),
		AnalyticsToken: secret("CLOUDFLARE_ANALYTICS_TOKEN"),
		turnURL:        "https://rtc.live.cloudflare.com/v1/turn/keys",
		graphURL:       "https://api.cloudflare.com/client/v4/graphql",
	}
	if cf := c.Cloudflare; cf.Enabled() {
		switch {
		case cf.Token == "":
			fail("CLOUDFLARE_TURN_TOKEN", fmt.Errorf("the key needs its secret"))
		case str("CLOUDFLARE_MONTHLY_GB", "") == "":
			fail("CLOUDFLARE_MONTHLY_GB", fmt.Errorf("traffic at Cloudflare costs money, so set a limit, or 0 for none"))
		case cf.MonthlyBytes > 0 && (cf.AccountID == "" || cf.AnalyticsToken == ""):
			fail("CLOUDFLARE_MONTHLY_GB", fmt.Errorf("needs SF_CLOUDFLARE_ACCOUNT_ID and SF_CLOUDFLARE_ANALYTICS_TOKEN to see what was used"))
		case !cf.ForAll && len(c.RelayKeys) == 0:
			fail("CLOUDFLARE_TURN_KEY_ID", fmt.Errorf("nobody could use it: set SF_RELAY_KEYS or SF_CLOUDFLARE_OPEN=true"))
		}
	} else if cf.Token != "" {
		fail("CLOUDFLARE_TURN_KEY_ID", fmt.Errorf("missing for SF_CLOUDFLARE_TURN_TOKEN"))
	}
	ip := str("RELAY_PUBLIC_IP", "")
	// With Cloudflare the keys make sense without an own relay.
	if c.RelayOpen || len(c.RelayKeys) > 0 && (ip != "" || !c.Cloudflare.Enabled()) {
		c.RelayPublicIP = net.ParseIP(ip).To4()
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

func (c *Config) CloudflareSummary() string {
	cf := c.Cloudflare
	if !cf.Enabled() {
		return "off"
	}
	who, when, limit := "with a key", "if the own relay gives nothing", "no limit a month"
	if cf.ForAll {
		who = "for everybody"
	}
	if cf.Always {
		when = "always"
	}
	if cf.MonthlyBytes > 0 {
		limit = fmt.Sprintf("%d GB a month", cf.MonthlyBytes/1e9)
	}
	return who + ", " + when + ", " + limit
}

func splitList(s string) []string {
	return strings.FieldsFunc(s, func(r rune) bool { return r == ',' || r == '\n' || r == '\r' || r == ' ' || r == '\t' })
}
