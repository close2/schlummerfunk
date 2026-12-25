package main

import (
	"cmp"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/pion/turn/v5"
)

var start = time.Date(2026, 6, 1, 0, 0, 0, 0, time.UTC) // a month with 30 days

func openEnv(t *testing.T) map[string]string {
	return map[string]string{"SF_RELAY_OPEN": "true", "SF_RELAY_KEYS": key, "SF_RELAY_PUBLIC_IP": "203.0.113.5",
		"SF_RELAY_MONTHLY_GB": "300", "SF_STATE_FILE": filepath.Join(t.TempDir(), "state")}
}

func newLimits(t *testing.T, env map[string]string, now time.Time) *Limits {
	t.Helper()
	l, err := NewLimits(testConfig(t, env), now)
	if err != nil {
		t.Fatal(err)
	}
	return l
}

func openConn(t *testing.T, l *Limits, user, ip string) *relayConn {
	t.Helper()
	c, _, err := newRelayNet(net.IPv4(203, 0, 113, 5), l).AllocatePacketConn(turn.AllocateListenerConfig{Network: "udp4", UserID: user})
	if err != nil {
		t.Fatal(err)
	}
	l.opened(c.(*relayConn), netip.MustParsePrefix(ip))
	return c.(*relayConn)
}

func (l *Limits) want(t *testing.T, level int32) {
	t.Helper()
	if got := l.level.Load(); got != level {
		t.Fatalf("level is %s, want %s", levelNames[got], levelNames[level])
	}
}

// 300 GB a month are 10 GB a day.
func TestMonthlyAmount(t *testing.T) {
	env := openEnv(t)
	l := newLimits(t, env, start)
	use := func(gb int64, now time.Time, level int32) {
		t.Helper()
		l.sent.Add(gb * 1e9)
		l.lastTick = now.Add(-24 * time.Hour) // this is not about the load
		l.tick(now)
		l.want(t, level)
	}
	use(9, start.Add(time.Hour), levelFull)
	use(2, start.Add(2*time.Hour), levelLow)
	use(10, start.Add(3*time.Hour), levelSound)
	use(30, start.Add(4*time.Hour), levelOff)
	day := start.AddDate(0, 0, 1)
	use(0, day, levelFull) // 249 GB for 29 days
	use(9, day.Add(time.Hour), levelLow)

	// A restart must not start again, and neither must a clock that is wrong.
	if err := l.save(); err != nil {
		t.Fatal(err)
	}
	l = newLimits(t, env, day.Add(2*time.Hour))
	if u := l.used(); u.MonthBytes != 60e9 || u.DayBytes != 9e9 {
		t.Fatalf("%+v", u)
	}
	l.want(t, levelLow)
	l.tick(start.AddDate(0, -3, 0))
	if u := l.used(); u.MonthBytes != 60e9 {
		t.Fatalf("%+v", u)
	}

	last := start.AddDate(0, 0, 29)
	use(209, last, levelFull)
	use(5, last.Add(time.Hour), levelSound) // above 90 %
	use(30, last.Add(2*time.Hour), levelOff)
	use(0, start.AddDate(0, 1, 0), levelFull)
}

func TestDamagedStateDoesNotStopTheServer(t *testing.T) {
	env := openEnv(t)
	os.WriteFile(env["SF_STATE_FILE"], []byte("{"), 0o600)
	newLimits(t, env, start).want(t, levelFull)
	env["SF_STATE_FILE"] = "/does/not/exist"
	if _, err := NewLimits(testConfig(t, env), start); err == nil {
		t.Fatal("a file that cannot be written must be noticed at the start")
	}
}

func TestLoad(t *testing.T) {
	env := openEnv(t)
	env["SF_RELAY_MONTHLY_GB"] = "30000" // this is not about the amount
	l := newLimits(t, env, start)
	now := start
	run := func(mbit int64, d time.Duration) {
		for range int(d / tickEvery) {
			now = now.Add(tickEvery)
			l.sent.Add(mbit * 1e6 / 8 * int64(tickEvery/time.Second))
			l.tick(now)
		}
	}
	run(70, time.Minute)
	l.want(t, levelFull)
	run(90, 15*time.Second)
	l.want(t, levelLow)
	run(70, 10*time.Minute) // not calm enough
	l.want(t, levelLow)
	run(110, 15*time.Second)
	l.want(t, levelSound)
	run(110, 10*time.Minute) // sound is never switched off because of the load, but there is no room for more
	l.want(t, levelSound)
	if l.admit(netip.MustParsePrefix("198.51.100.1/32")) {
		t.Fatal("no room")
	}
	run(10, l.conf.CalmAfter+2*tickEvery)
	l.want(t, levelLow)
	run(10, l.conf.CalmAfter)
	l.want(t, levelFull)
	if !l.admit(netip.MustParsePrefix("198.51.100.1/32")) {
		t.Fatal("there is room again")
	}
}

// send counts what passes of one second of sound (50 packets) and as many big packets.
func send(l *Limits, c *relayConn, big int) (sound, pictures int) {
	for range 50 {
		if l.pass(c, 100) {
			sound++
		}
	}
	for range big {
		if l.pass(c, 1200) {
			pictures++
		}
	}
	return
}

func TestSoundGoesFirst(t *testing.T) {
	l := newLimits(t, openEnv(t), start)
	for level, want := range map[int32][2]int{levelFull: {50, 209}, levelLow: {50, 104}, levelSound: {50, 52}, levelOff: {0, 0}} {
		l.level.Store(level)
		c := openConn(t, l, "open-x", "198.51.100.1/32")
		sound, pictures := send(l, c, 1000)
		// Time goes on during the test, so some more may pass.
		if sound != want[0] || pictures < want[1] || pictures > want[1]+20 {
			t.Errorf("%s: %d sound, %d pictures", levelNames[level], sound, pictures)
		}
		if sound, pictures = send(l, openConn(t, l, "key", "198.51.100.1/32"), 1000); sound != 50 || pictures != 1000 {
			t.Errorf("%s: a key has no limits", levelNames[level])
		}
	}
}

func TestDailyAmountPerAddress(t *testing.T) {
	l := newLimits(t, openEnv(t), start)
	a, b := openConn(t, l, "open-a", "198.51.100.1/32"), openConn(t, l, "open-b", "198.51.100.2/32")
	a.owner.Load().bytes.Store(5e9)
	if sound, pictures := send(l, a, 1000); sound != 50 || pictures > 230 {
		t.Fatalf("%d %d", sound, pictures)
	}
	if a.level.Load() != levelSound || !l.usedUp(a.owner.Load()) {
		t.Fatal("only sound for the rest of the day")
	}
	if send(l, b, 1); b.level.Load() != levelFull {
		t.Fatal("others are not affected")
	}
	l.closed(netip.MustParsePrefix("198.51.100.1/32"))
	if l.addresses[netip.MustParsePrefix("198.51.100.1/32")] == nil {
		t.Fatal("a new connection must not start again")
	}
	l.tick(start.AddDate(0, 0, 1))
	if send(l, a, 1); a.level.Load() != levelFull || len(l.addresses) != 1 {
		t.Fatal("the next day starts again")
	}
}

func TestAllocationsPerAddress(t *testing.T) {
	l := newLimits(t, openEnv(t), start)
	ip := netip.MustParsePrefix("198.51.100.1/32")
	for range l.conf.AllocationsPerAddress {
		if !l.admit(ip) {
			t.Fatal("too early")
		}
		openConn(t, l, "open-a", "198.51.100.1/32")
	}
	if l.admit(ip) || !l.admit(netip.MustParsePrefix("198.51.100.2/32")) {
		t.Fatal("limit per address")
	}
	l.closed(ip)
	if !l.admit(ip) {
		t.Fatal("room again")
	}
}

func TestOpenRelay(t *testing.T) {
	hub, url := startHub(t, openEnv(t))
	p, owner := dial(t, url), dial(t, url)
	p.send(message{T: "ice"})
	m := p.want("ice")
	if !*m.Relay || len(m.Servers) != 2 || !strings.Contains(m.Servers[1].Username, ":"+openPrefix) || *m.Video != 1000 {
		t.Fatalf("got %+v", m)
	}
	_, id, _ := strings.Cut(m.Servers[1].Username, openPrefix)
	owner.send(message{T: "ice", RelayKey: key})
	if m := owner.want("ice"); !*m.Relay || m.Video != nil || !strings.HasSuffix(m.Servers[1].Username, ":key") {
		t.Fatalf("got %+v", m)
	}
	step := func(level int32, usedUp map[string]bool, relay bool, video int) {
		t.Helper()
		hub.RelayLevel(level, usedUp)
		if m := p.want("relay"); *m.Relay != relay || *m.Video != video {
			t.Fatalf("got %+v", m)
		}
	}
	step(levelLow, nil, true, 300)
	hub.RelayLevel(levelLow, nil) // no news
	step(levelFull, map[string]bool{id: true}, true, 0)
	step(levelOff, nil, false, 0)
	p.send(message{T: "ice", RelayKey: "wrong"})
	if m := p.want("ice"); *m.Relay || len(m.Servers) != 1 || *m.Video != 0 {
		t.Fatalf("got %+v", m)
	}
	if code := p.want("error").Code; code != "bad-relay-key" {
		t.Fatal(code)
	}
	step(levelFull, nil, true, 1000)
	owner.send(message{T: "ping"})
	owner.want("pong") // and nothing about limits before it
}

func TestOpenRelayOff(t *testing.T) {
	s, addr := startTurn(t, openEnv(t))
	servers, _ := s.Servers(openPrefix + "x")
	allocate := func() error {
		relay, err := turnClient(t, addr, servers[1].Username, servers[1].Credential).Allocate()
		if err == nil {
			t.Cleanup(func() { relay.Close() })
		}
		return err
	}
	if err := allocate(); err != nil {
		t.Fatal(err)
	}
	s.limits.mu.Lock()
	n := len(s.limits.addresses)
	s.limits.mu.Unlock()
	if n != 1 {
		t.Fatalf("%d addresses", n)
	}
	s.limits.level.Store(levelOff)
	if allocate() == nil {
		t.Fatal("the relay is off")
	}
}

// At home traffic costs nothing, only the upload is limited.
func TestNoMonthlyAmount(t *testing.T) {
	cfg := testConfig(t, map[string]string{"SF_RELAY_OPEN": "true", "SF_RELAY_PUBLIC_IP": "203.0.113.5", "SF_RELAY_MONTHLY_GB": "0", "SF_RELAY_MAX_MBIT": "150"})
	if s := cfg.RelaySummary(); s != "for everybody, 150 Mbit/s, no limit a month, 5 GB a day for each address, 0 keys without limits" {
		t.Fatal(s)
	}
	l, err := NewLimits(cfg, start)
	if err != nil {
		t.Fatal(err)
	}
	now := start.Add(24 * time.Hour)
	l.sent.Add(1000e9) // 93 Mbit/s for a day
	l.tick(now)
	l.want(t, levelFull)
	now = now.Add(20 * time.Second)
	l.sent.Add(140e6 / 8 * 20)
	l.tick(now)
	l.want(t, levelLow)
}

func TestOwnThresholds(t *testing.T) {
	env := openEnv(t)
	for k, v := range map[string]string{"DAY_LOW_PERCENT": "150", "DAY_SOUND_PERCENT": "160", "DAY_OFF_PERCENT": "170", "MONTH_SOUND_PERCENT": "50",
		"VIDEO_KBIT": "800", "VIDEO_LOW_KBIT": "200", "SMALL_PACKET": "200", "ALLOCATIONS_PER_IP": "10", "MAX_ALLOCATIONS": "11",
		"BUSY_PERCENT": "30", "CALM_PERCENT": "20", "FULL_PERCENT": "40", "STEP_SECONDS": "5", "CALM_SECONDS": "10"} {
		env["SF_RELAY_"+k] = v
	}
	l := newLimits(t, env, start)
	now := start
	run := func(mbit int64, seconds int64) {
		now = now.Add(time.Duration(seconds) * time.Second)
		l.sent.Add(mbit * 1e6 / 8 * seconds)
		l.tick(now)
	}
	run(35, 5)
	l.want(t, levelLow)
	if l.busy.Load() {
		t.Fatal("not full yet")
	}
	run(45, 5)
	l.want(t, levelSound)
	if !l.busy.Load() {
		t.Fatal("full")
	}
	run(1, 10)
	l.want(t, levelLow)
	run(1, 10)
	l.want(t, levelFull)
	for _, step := range []struct {
		gb    int64
		level int32
	}{{14, levelFull}, {1, levelLow}, {1, levelSound}, {1, levelOff}} { // the share is 10 GB
		l.sent.Add(step.gb * 1e9)
		l.lastTick = now.Add(-24 * time.Hour)
		l.tick(now)
		l.want(t, step.level)
	}
	if l.conf.Video(levelFull) != 800 || l.conf.Video(levelLow) != 200 || l.conf.Video(levelSound) != 0 {
		t.Fatal("video")
	}
	for name, value := range map[string]string{"CALM_PERCENT": "31", "DAY_OFF_PERCENT": "155", "VIDEO_LOW_KBIT": "900"} {
		bad := map[string]string{"SF_RELAY_" + name: value}
		if _, err := LoadConfig(func(k string) string { return cmp.Or(bad[k], env[k]) }); err == nil {
			t.Errorf("%s=%s must be refused", name, value)
		}
	}
}
