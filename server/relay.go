package main

import (
	"errors"
	"math/rand/v2"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/turn/v5"
	"golang.org/x/time/rate"
)

const (
	relayPortMin = 10000
	relayQueue   = 256
)

var errRelay = errors.New("not available")

// relayNet hands packets from one relayed phone to another inside this process. Its addresses exist only here:
// the relay needs no ports of its own, and nobody can use it to reach anything except another phone on this relay.
type relayNet struct {
	ip     net.IP
	limits *Limits

	mu    sync.RWMutex
	conns map[int]*relayConn
}

func newRelayNet(ip net.IP, limits *Limits) *relayNet {
	return &relayNet{ip: ip, limits: limits, conns: map[int]*relayConn{}}
}

func (r *relayNet) Validate() error { return nil }

func (r *relayNet) AllocatePacketConn(conf turn.AllocateListenerConfig) (net.PacketConn, net.Addr, error) {
	if conf.Network != "udp4" {
		return nil, nil, errRelay
	}
	c := &relayConn{net: r, packets: make(chan relayPacket, relayQueue), closed: make(chan struct{})}
	c.client, c.open = openUser(conf.UserID)
	c.small = rate.NewLimiter(rate.Limit(r.limits.conf.SoundKbit*kbit), smallBurst)
	c.big = rate.NewLimiter(r.limits.conf.bigRate(levelFull), bigBursts[levelFull])
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.conns) >= r.limits.conf.MaxAllocations {
		return nil, nil, errRelay
	}
	port := conf.RequestedPort
	for range 100 {
		if conf.RequestedPort == 0 {
			port = relayPortMin + rand.IntN(65536-relayPortMin)
		}
		if r.conns[port] == nil {
			c.addr = &net.UDPAddr{IP: r.ip, Port: port}
			r.conns[port] = c
			return c, c.addr, nil
		}
	}
	return nil, nil, errRelay
}

// TCP between phone and peer (RFC 6062) is not offered. Phones may still reach the relay itself over TCP.
func (r *relayNet) AllocateListener(turn.AllocateListenerConfig) (net.Listener, net.Addr, error) {
	return nil, nil, errRelay
}

func (r *relayNet) AllocateConn(turn.AllocateConnConfig) (net.Conn, error) { return nil, errRelay }

func (r *relayNet) at(addr net.Addr) *relayConn {
	a, ok := addr.(*net.UDPAddr)
	if !ok || !a.IP.Equal(r.ip) {
		return nil
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.conns[a.Port]
}

type relayPacket struct {
	data []byte
	from net.Addr
}

// relayConn is the relayed address of one phone.
type relayConn struct {
	net     *relayNet
	addr    *net.UDPAddr
	packets chan relayPacket
	once    sync.Once
	closed  chan struct{}

	client     string                     // which signaling connection got the credentials
	open       bool                       // without a relay key, so the limits apply
	owner      atomic.Pointer[addressUse] // set before the phone learns about the allocation
	small, big *rate.Limiter
	level      atomic.Int32
}

// WriteTo gets what this phone sends.
func (c *relayConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	to := c.net.at(addr)
	if to == nil || !c.net.limits.pass(c, len(p)) {
		return len(p), nil // lost, like on any network
	}
	select {
	case to.packets <- relayPacket{append([]byte(nil), p...), c.addr}:
	default:
	}
	return len(p), nil
}

// ReadFrom returns what goes to this phone.
func (c *relayConn) ReadFrom(p []byte) (int, net.Addr, error) {
	select {
	case m := <-c.packets:
		return copy(p, m.data), m.from, nil
	case <-c.closed:
		return 0, nil, net.ErrClosed
	}
}

func (c *relayConn) Close() error {
	c.once.Do(func() {
		c.net.mu.Lock()
		delete(c.net.conns, c.addr.Port)
		c.net.mu.Unlock()
		close(c.closed)
	})
	return nil
}

func (c *relayConn) LocalAddr() net.Addr              { return c.addr }
func (c *relayConn) SetDeadline(time.Time) error      { return nil }
func (c *relayConn) SetReadDeadline(time.Time) error  { return nil }
func (c *relayConn) SetWriteDeadline(time.Time) error { return nil }

func addrPrefix(a net.Addr) netip.Prefix {
	ap, err := netip.ParseAddrPort(a.String())
	if err != nil {
		return netip.Prefix{}
	}
	return limitPrefix(ap.Addr())
}

// limitPrefix is what counts as one internet connection: IPv4 /32, IPv6 /64.
func limitPrefix(a netip.Addr) netip.Prefix {
	a = a.Unmap().WithZone("")
	bits := 32
	if a.Is6() {
		bits = 64
	}
	p, _ := a.Prefix(bits)
	return p
}
