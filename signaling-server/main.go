package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
)

func main() {
	cfg := loadConfig()
	h := newHub(&cfg)
	srv := newAPIServer(h, &cfg)

	// Janitor: sweep expired rooms and idle rate-limit buckets once a minute.
	go func() {
		t := time.NewTicker(time.Minute)
		defer t.Stop()
		for range t.C {
			h.sweep()
			srv.createLm.sweep(10 * time.Minute)
			srv.postLm.sweep(10 * time.Minute)
		}
	}()

	httpSrv := &http.Server{
		Addr:              cfg.Listen,
		Handler:           srv.routes(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		// WriteTimeout stays 0: SSE responses are long-lived.
		IdleTimeout: 60 * time.Second,
	}

	go func() {
		log.Printf("remote-help signaling server listening on %s (rooms max %d, idle ttl %s)",
			cfg.Listen, cfg.MaxRooms, cfg.RoomIdleTTL)
		if err := httpSrv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("listen: %v", err)
		}
	}()

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, os.Interrupt, syscall.SIGTERM)
	<-stop
	log.Printf("shutting down")
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := httpSrv.Shutdown(ctx); err != nil {
		log.Printf("shutdown: %v", err)
		os.Exit(1)
	}
}
