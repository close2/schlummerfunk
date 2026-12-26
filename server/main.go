// Command schlummerfunk-server helps two phones find each other (signaling and STUN)
// and optionally relays their encrypted traffic (TURN).
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
)

var version = "dev"

func main() {
	showVersion := flag.Bool("version", false, "print the version")
	check := flag.Bool("check-config", false, "check the configuration and exit")
	flag.Parse()
	if *showVersion {
		fmt.Println(version)
		return
	}
	if err := run(*check); err != nil {
		slog.Error("stopped", "err", err)
		os.Exit(1)
	}
}

func handler(hub *Hub) http.Handler {
	mux := http.NewServeMux()
	mux.Handle("GET /v1/ws", hub)
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "ok\n") })
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, _ *http.Request) {
		io.WriteString(w, "schlummerfunk server\nhttps://github.com/close2/schlummerfunk\n")
	})
	if hub.cfg.Watch {
		mux.Handle("GET /watch/", watchPage()) // "/watch" is redirected to it
	}
	return mux
}

func metrics(hub *Hub, ice *IceService) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /metrics", func(w http.ResponseWriter, _ *http.Request) {
		conns, topics := hub.counts()
		w.Header().Set("Content-Type", "text/plain; version=0.0.4")
		fmt.Fprintf(w, "# TYPE schlummerfunk_connections gauge\nschlummerfunk_connections %d\n", conns)
		fmt.Fprintf(w, "# TYPE schlummerfunk_topics gauge\nschlummerfunk_topics %d\n", topics)
		fmt.Fprintf(w, "# TYPE schlummerfunk_messages_total counter\nschlummerfunk_messages_total %d\n", hub.messages.Load())
		fmt.Fprintf(w, "# TYPE schlummerfunk_rejected_connections_total counter\nschlummerfunk_rejected_connections_total %d\n", hub.rejected.Load())
		fmt.Fprintf(w, "# TYPE schlummerfunk_relay_allocations gauge\nschlummerfunk_relay_allocations %d\n", ice.allocs.Load())
		fmt.Fprintf(w, "# TYPE schlummerfunk_relay_errors_total counter\nschlummerfunk_relay_errors_total %d\n", ice.errors.Load())
		use := ice.limits.used()
		fmt.Fprintf(w, "# TYPE schlummerfunk_relay_bytes_total counter\nschlummerfunk_relay_bytes_total %d\n", ice.limits.sent.Load())
		fmt.Fprintf(w, "# TYPE schlummerfunk_relay_month_bytes gauge\nschlummerfunk_relay_month_bytes %d\n", use.MonthBytes)
		fmt.Fprintf(w, "# TYPE schlummerfunk_relay_day_bytes gauge\nschlummerfunk_relay_day_bytes %d\n", use.DayBytes)
		fmt.Fprintf(w, "# TYPE schlummerfunk_relay_dropped_packets_total counter\nschlummerfunk_relay_dropped_packets_total %d\n", ice.limits.dropped.Load())
		fmt.Fprintf(w, "# HELP schlummerfunk_relay_level For phones without a key: 0 full, 1 small picture, 2 sound only, 3 off.\n# TYPE schlummerfunk_relay_level gauge\nschlummerfunk_relay_level %d\n", ice.limits.level.Load())
		if c := ice.cloud; c != nil {
			fmt.Fprintf(w, "# TYPE schlummerfunk_cloudflare_available gauge\nschlummerfunk_cloudflare_available %d\n", map[bool]int{true: 1}[c.Server() != nil])
			fmt.Fprintf(w, "# TYPE schlummerfunk_cloudflare_month_bytes gauge\nschlummerfunk_cloudflare_month_bytes %d\n", c.month.Load())
			fmt.Fprintf(w, "# TYPE schlummerfunk_cloudflare_errors_total counter\nschlummerfunk_cloudflare_errors_total %d\n", c.errors.Load())
		}
	})
	return mux
}

func run(checkOnly bool) error {
	cfg, err := LoadConfig(os.Getenv)
	if err != nil {
		return err
	}
	if checkOnly {
		fmt.Println("configuration ok, relay enabled:", cfg.RelayEnabled())
		fmt.Println("relay:", cfg.RelaySummary())
		fmt.Println("relay of Cloudflare:", cfg.CloudflareSummary())
		return nil
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	ice, err := StartIce(cfg)
	if err != nil {
		return err
	}
	defer ice.Close()
	hub := NewHub(cfg, ice.Servers)
	if cfg.Cloudflare.Enabled() {
		cloud := NewCloudflare(cfg.Cloudflare)
		hub.cloud = cloud.Server
		ice.cloud = cloud
		go cloud.Run(ctx)
	}
	hub.RelayLevel(ice.limits.level.Load(), nil) // before the first phone asks
	go ice.Watch(ctx, hub)

	errs := make(chan error, 2)
	serve := func(addr string, h http.Handler) *http.Server {
		s := &http.Server{Addr: addr, Handler: h, ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 2 * time.Minute,
			MaxHeaderBytes: 16 << 10, ErrorLog: log.New(io.Discard, "", 0)} // its messages contain IP addresses
		go func() {
			if err := s.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
				errs <- err
			}
		}()
		return s
	}
	public := serve(cfg.Listen, handler(hub))
	defer public.Close()
	if cfg.MetricsListen != "" {
		defer serve(cfg.MetricsListen, metrics(hub, ice)).Close()
	}
	slog.Info("started", "version", version, "listen", cfg.Listen, "stun", cfg.StunListen, "relay", cfg.RelayEnabled(), "relay_limits", cfg.RelaySummary(), "cloudflare", cfg.CloudflareSummary())

	select {
	case err := <-errs:
		return err
	case <-ctx.Done():
		slog.Info("shutting down")
		return nil
	}
}
