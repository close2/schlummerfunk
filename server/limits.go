package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/time/rate"
)

// Levels of the relay for phones without a key. Sound is the last thing to go.
const (
	levelFull  = iota
	levelLow   // a small picture
	levelSound // no picture
	levelOff
)

var levelNames = [...]string{"full", "small picture", "sound only", "off"}

const (
	packetOverhead = 50 // bytes for IP, UDP and TURN
	kbit           = 1000 / 8

	// How much may come at once, in bytes.
	smallBurst   = 32 << 10
	addressBurst = 256 << 10

	tickEvery = 5 * time.Second
	saveEvery = time.Minute
)

var bigBursts = [...]int{256 << 10, 128 << 10, 64 << 10, 0}

// Video is what phones are told, in kbit/s.
func (r RelayLimits) Video(level int32) int {
	return [...]int{r.VideoKbit, r.VideoLowKbit, 0, 0}[level]
}

// bigRate is what one phone may send in big packets, with room for headers and corrections.
// Something always passes, so that connections can still be made and messages arrive.
func (r RelayLimits) bigRate(level int32) rate.Limit {
	return rate.Limit([...]int{r.VideoKbit * 2, r.VideoLowKbit * 3 / 2, r.ControlKbit, 0}[level] * kbit)
}

// addressUse counts one internet connection for a day, in memory only.
type addressUse struct {
	bytes       atomic.Int64
	allocs      int // guarded by Limits.mu
	early, late *rate.Limiter
}

type relayUse struct {
	Month      string `json:"month"`
	MonthBytes int64  `json:"monthBytes"`
	Day        string `json:"day"`
	DayBytes   int64  `json:"dayBytes"`
}

// Limits counts what the relay sends and decides how much phones without a key may use.
type Limits struct {
	monthly    int64 // bytes, 0: no limit
	perAddress int64 // bytes a day, 0: no limit
	capacity   int64 // bits/s
	file       string
	conf       RelayLimits

	sent    atomic.Int64 // bytes since the start
	dropped atomic.Uint64
	level   atomic.Int32
	busy    atomic.Bool // no room for new connections

	mu         sync.Mutex
	use        relayUse
	counted    int64 // part of sent that is already in use
	addresses  map[netip.Prefix]*addressUse
	loadLevel  int32
	lastTick   time.Time
	lastStep   time.Time
	calmSince  time.Time
	saveFailed bool
}

func NewLimits(cfg *Config, now time.Time) (*Limits, error) {
	l := &Limits{monthly: cfg.RelayMonthlyBytes, perAddress: cfg.RelayAddressBytes, capacity: cfg.RelayMaxBits,
		file: cfg.StateFile, conf: cfg.Relay, addresses: map[netip.Prefix]*addressUse{}, lastTick: now, lastStep: now, calmSince: now}
	if l.file != "" {
		b, err := os.ReadFile(l.file)
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return nil, fmt.Errorf("SF_STATE_FILE: %w", err)
		}
		if err == nil {
			if json.Unmarshal(b, &l.use) != nil || l.use.MonthBytes < 0 || l.use.DayBytes < 0 {
				// Signaling matters more than the count, so this must not stop the server.
				slog.Error("SF_STATE_FILE is damaged, the relay counts from zero")
				l.use = relayUse{}
			}
		}
	}
	l.tick(now)
	if err := l.save(); err != nil {
		return nil, fmt.Errorf("SF_STATE_FILE: %w", err)
	}
	return l, nil
}

// pass decides about one packet that a phone sends through the relay, and counts it.
func (l *Limits) pass(c *relayConn, n int) bool {
	size := n + packetOverhead
	if c.open && !l.allow(c, n, size) {
		l.dropped.Add(1)
		return false
	}
	l.sent.Add(int64(size))
	return true
}

func (l *Limits) allow(c *relayConn, n, size int) bool {
	a := c.owner.Load()
	level := l.level.Load()
	if a == nil || level == levelOff {
		return false
	}
	late := l.usedUp(a)
	if late {
		level = max(level, levelSound)
	}
	if c.level.Swap(level) != level {
		c.big.SetLimit(l.conf.bigRate(level))
		c.big.SetBurst(bigBursts[level])
	}
	if n <= l.conf.SmallPacket && c.small.AllowN(time.Now(), size) {
		all := a.early
		if late {
			all = a.late
		}
		if !all.AllowN(time.Now(), size) {
			return false
		}
	} else if !c.big.AllowN(time.Now(), size) {
		return false
	}
	a.bytes.Add(int64(size))
	return true
}

func (l *Limits) usedUp(a *addressUse) bool {
	return l.perAddress > 0 && a.bytes.Load() >= l.perAddress
}

// admit decides whether a phone without a key may get a relayed address.
func (l *Limits) admit(ip netip.Prefix) bool {
	if l.level.Load() == levelOff || l.busy.Load() {
		return false
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	a := l.addresses[ip]
	return a == nil || a.allocs < l.conf.AllocationsPerAddress
}

func (l *Limits) opened(c *relayConn, ip netip.Prefix) {
	l.mu.Lock()
	defer l.mu.Unlock()
	a := l.addresses[ip]
	if a == nil {
		a = &addressUse{early: rate.NewLimiter(rate.Limit(l.conf.AddressKbit*kbit), addressBurst), late: rate.NewLimiter(rate.Limit(l.conf.AddressLateKbit*kbit), addressBurst)}
		l.addresses[ip] = a
	}
	a.allocs++
	c.owner.Store(a)
}

func (l *Limits) closed(ip netip.Prefix) {
	l.mu.Lock()
	defer l.mu.Unlock()
	a := l.addresses[ip]
	if a == nil {
		return
	}
	if a.allocs--; a.allocs <= 0 && a.bytes.Load() < 10e6 {
		delete(l.addresses, ip) // most never use the relay, so do not remember them
	}
}

// tick updates the count, the load and the level.
func (l *Limits) tick(now time.Time) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now = now.UTC()
	sent := l.sent.Load()
	delta := sent - l.counted
	l.counted = sent

	// Never back: a clock that is wrong for a moment must not start the month again.
	if month := now.Format("2006-01"); month > l.use.Month {
		l.use = relayUse{Month: month}
	}
	if day := now.Format("2006-01-02"); day > l.use.Day {
		l.use.Day, l.use.DayBytes = day, 0
		for ip, a := range l.addresses {
			a.bytes.Store(0)
			if a.allocs <= 0 {
				delete(l.addresses, ip)
			}
		}
	}
	l.use.MonthBytes += delta
	l.use.DayBytes += delta

	if seconds := now.Sub(l.lastTick).Seconds(); seconds > 0 && l.capacity > 0 {
		l.load(float64(delta)*8/seconds/float64(l.capacity)*100, now)
	}
	l.lastTick = now

	level := max(l.loadLevel, l.budgetLevel(now))
	if old := l.level.Swap(level); old != level {
		slog.Info("relay for phones without a key", "level", levelNames[level], "month_gb", l.use.MonthBytes/1e9, "today_gb", l.use.DayBytes/1e9)
	}
}

func (l *Limits) load(percent float64, now time.Time) {
	l.busy.Store(percent > float64(l.conf.FullPercent))
	if percent > float64(l.conf.CalmPercent) {
		l.calmSince = now
	}
	switch {
	case percent > float64(l.conf.BusyPercent) && l.loadLevel < levelSound && now.Sub(l.lastStep) >= l.conf.StepAfter:
		l.loadLevel++
		l.lastStep = now
	case l.loadLevel > 0 && now.Sub(l.calmSince) >= l.conf.CalmAfter && now.Sub(l.lastStep) >= l.conf.CalmAfter:
		l.loadLevel--
		l.lastStep = now
	}
}

// budgetLevel spreads the monthly amount, so that a single bad day cannot use it up.
func (l *Limits) budgetLevel(now time.Time) int32 {
	month, day := l.use.MonthBytes, l.use.DayBytes
	daysLeft := int64(time.Date(now.Year(), now.Month()+1, 0, 0, 0, 0, 0, time.UTC).Day() - now.Day() + 1)
	of := func(amount int64, percent int) int64 { return int64(float64(amount) * float64(percent) / 100) }
	budget := (l.monthly - (month - day)) / daysLeft // what was left this morning, for each day
	switch {
	case l.monthly == 0:
		return levelFull
	case month >= l.monthly || day >= of(budget, l.conf.DayOffPercent):
		return levelOff
	case month >= of(l.monthly, l.conf.MonthSoundPercent) || day >= of(budget, l.conf.DaySoundPercent):
		return levelSound
	case day >= of(budget, l.conf.DayLowPercent):
		return levelLow
	}
	return levelFull
}

func (l *Limits) used() relayUse {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.use
}

func (l *Limits) save() error {
	if l.file == "" {
		return nil
	}
	b, _ := json.Marshal(l.used())
	tmp := l.file + ".new"
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	if err := errors.Join(err, f.Sync(), f.Close()); err != nil {
		return err
	}
	return os.Rename(tmp, l.file)
}

func (l *Limits) saveOrLog() {
	err := l.save()
	if err != nil && !l.saveFailed {
		slog.Error("SF_STATE_FILE cannot be written, the count is lost at the next restart", "err", err)
	}
	l.saveFailed = err != nil
}

// Phones without a key are told apart by the user name of their relay credentials.
const openPrefix = "open-"

func openUser(user string) (client string, open bool) { return strings.CutPrefix(user, openPrefix) }
