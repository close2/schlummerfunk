package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"
	"time"
)

const (
	cloudLifetime = 24 * time.Hour
	cloudTick     = time.Minute
	cloudCheck    = 5 * time.Minute // how often the usage is asked for
	cloudUnknown  = 6 * time.Hour   // without an answer for so long the relay is off
)

// CloudflareConfig is for the relay that Cloudflare sells. It takes over where the own relay ends.
type CloudflareConfig struct {
	KeyID, Token              string
	ForAll                    bool // not only with a relay key
	Always                    bool // in addition to the own relay
	MonthlyBytes              int64
	VideoKbit                 int
	AccountID, AnalyticsToken string
	turnURL, graphURL         string // other ones in tests
}

func (c CloudflareConfig) Enabled() bool { return c.KeyID != "" }

// Cloudflare holds one set of credentials that all phones share. Nobody can limit single phones there:
// whoever has the credentials can use them for anything until they expire, are revoked, or the month is used up.
type Cloudflare struct {
	cfg    CloudflareConfig
	client *http.Client

	current atomic.Pointer[iceServer] // nil: nothing to give away
	month   atomic.Int64
	errors  atomic.Uint64

	// Used by Run only.
	made      time.Time
	retry     time.Time
	checked   time.Time
	known     time.Time
	over      bool
	issued    map[string]time.Time // user names that are still valid
	lastError string
}

func NewCloudflare(cfg CloudflareConfig) *Cloudflare {
	return &Cloudflare{cfg: cfg, client: &http.Client{Timeout: 20 * time.Second}, issued: map[string]time.Time{}}
}

// Server is what phones get, or nil.
func (c *Cloudflare) Server() *iceServer {
	if c == nil {
		return nil
	}
	return c.current.Load()
}

func (c *Cloudflare) Run(ctx context.Context) {
	t := time.NewTicker(cloudTick)
	defer t.Stop()
	for {
		c.step(ctx, time.Now())
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

func (c *Cloudflare) step(ctx context.Context, now time.Time) {
	for user, end := range c.issued {
		if now.After(end) {
			delete(c.issued, user)
		}
	}
	allowed := c.budget(ctx, now)
	if !allowed {
		c.current.Store(nil)
		c.made = time.Time{}
		if c.over {
			c.revokeAll(ctx)
		}
		return
	}
	age := now.Sub(c.made)
	if c.current.Load() != nil && age > cloudLifetime*9/10 {
		c.current.Store(nil)
	}
	if age < cloudLifetime/2 || now.Before(c.retry) {
		return
	}
	s, err := c.credentials(ctx)
	if err != nil {
		c.retry = now.Add(2 * time.Minute)
		c.failed("credentials", err)
		return
	}
	c.lastError = ""
	c.made = now
	c.issued[s.Username] = now.Add(cloudLifetime)
	c.current.Store(s)
}

// budget says whether the month has something left. Without an answer from Cloudflare that is unknown, and then the answer is no.
func (c *Cloudflare) budget(ctx context.Context, now time.Time) bool {
	if c.cfg.MonthlyBytes == 0 {
		return true
	}
	if now.Sub(c.checked) >= cloudCheck {
		c.checked = now
		used, err := c.usage(ctx, now)
		if err != nil {
			c.failed("usage", err)
		} else {
			c.known = now
			c.month.Store(used)
			over := used >= c.cfg.MonthlyBytes
			if over != c.over {
				slog.Info("relay of Cloudflare", "used_up", over, "month_gb", used/1e9)
			}
			c.over = over
		}
	}
	return !c.over && now.Sub(c.known) < cloudUnknown // it is zero at the start
}

type statusError int

func (e statusError) Error() string { return fmt.Sprintf("status %d", int(e)) }

func (c *Cloudflare) revokeAll(ctx context.Context) {
	for user := range c.issued {
		err := c.call(ctx, http.MethodPost, c.cfg.turnURL+"/"+url.PathEscape(c.cfg.KeyID)+"/credentials/"+url.PathEscape(user)+"/revoke", c.cfg.Token, nil, nil)
		if err != nil && !errors.Is(err, statusError(http.StatusNotFound)) {
			c.failed("revoke", err)
			return // again in a minute
		}
		delete(c.issued, user)
	}
}

// failed logs an error once, not every minute.
func (c *Cloudflare) failed(what string, err error) {
	c.errors.Add(1)
	if text := what + ": " + err.Error(); text != c.lastError {
		c.lastError = text
		slog.Error("relay of Cloudflare", "err", text)
	}
}

func (c *Cloudflare) credentials(ctx context.Context) (*iceServer, error) {
	var answer struct {
		IceServers []iceServer `json:"iceServers"`
	}
	err := c.call(ctx, http.MethodPost, c.cfg.turnURL+"/"+url.PathEscape(c.cfg.KeyID)+"/credentials/generate-ice-servers", c.cfg.Token,
		map[string]int{"ttl": int(cloudLifetime.Seconds())}, &answer)
	if err != nil {
		return nil, err
	}
	for _, s := range answer.IceServers {
		if s.Username == "" || s.Credential == "" {
			continue
		}
		// STUN comes from this server. Phones use at most eight addresses.
		urls := s.URLs[:0]
		for _, u := range s.URLs {
			if strings.HasPrefix(u, "turn") && !strings.Contains(u, ":53?") && len(urls) < 6 {
				urls = append(urls, u)
			}
		}
		if len(urls) > 0 {
			return &iceServer{URLs: urls, Username: s.Username, Credential: s.Credential}, nil
		}
	}
	return nil, errors.New("the answer has no TURN server")
}

const usageQuery = `query($account:string!,$from:Date!,$to:Date!){viewer{accounts(filter:{accountTag:$account}){` +
	`callsTurnUsageAdaptiveGroups(limit:1000,filter:{date_geq:$from,date_leq:$to}){dimensions{keyId}sum{egressBytes}}}}}`

// usage is what Cloudflare has sent for this key since the month began. It is what they charge for.
func (c *Cloudflare) usage(ctx context.Context, now time.Time) (int64, error) {
	now = now.UTC()
	var answer struct {
		Data struct {
			Viewer struct {
				Accounts []struct {
					Groups []struct {
						Dimensions struct {
							KeyID string `json:"keyId"`
						} `json:"dimensions"`
						Sum struct {
							EgressBytes int64 `json:"egressBytes"`
						} `json:"sum"`
					} `json:"callsTurnUsageAdaptiveGroups"`
				} `json:"accounts"`
			} `json:"viewer"`
		} `json:"data"`
		Errors []struct {
			Message string `json:"message"`
		} `json:"errors"`
	}
	err := c.call(ctx, http.MethodPost, c.cfg.graphURL, c.cfg.AnalyticsToken, map[string]any{"query": usageQuery, "variables": map[string]string{
		"account": c.cfg.AccountID, "from": now.Format("2006-01") + "-01", "to": now.Format("2006-01-02")}}, &answer)
	switch {
	case err != nil:
		return 0, err
	case len(answer.Errors) > 0:
		return 0, errors.New(answer.Errors[0].Message)
	case len(answer.Data.Viewer.Accounts) != 1:
		return 0, errors.New("SF_CLOUDFLARE_ACCOUNT_ID is unknown or the token may not see it")
	}
	var sum int64
	for _, g := range answer.Data.Viewer.Accounts[0].Groups {
		if g.Dimensions.KeyID == c.cfg.KeyID {
			sum += g.Sum.EgressBytes
		}
	}
	return sum, nil
}

func (c *Cloudflare) call(ctx context.Context, method, address, token string, body, answer any) error {
	var in io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		in = bytes.NewReader(b)
	}
	r, err := http.NewRequestWithContext(ctx, method, address, in)
	if err != nil {
		return err
	}
	r.Header.Set("Authorization", "Bearer "+token)
	r.Header.Set("Content-Type", "application/json")
	res, err := c.client.Do(r)
	if err != nil {
		var u *url.Error
		if errors.As(err, &u) {
			err = u.Err // the address contains the key id
		}
		return err
	}
	defer res.Body.Close()
	if res.StatusCode/100 != 2 {
		return statusError(res.StatusCode)
	}
	if answer == nil {
		return nil
	}
	return json.NewDecoder(io.LimitReader(res.Body, 1<<20)).Decode(answer)
}
