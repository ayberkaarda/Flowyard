// Command flowyard-worker is the polyglot worker of Flowyard (ADR 0012, docs/polyglot-worker.md): it speaks the worker
// API and runs echo, sleep, fail.randomly and collect. "flowyard-worker health" checks a running worker's /healthz.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"flowyard/worker-go/internal/client"
	"flowyard/worker-go/internal/config"
	"flowyard/worker-go/internal/handler"
	"flowyard/worker-go/internal/runner"
	"flowyard/worker-go/internal/telemetry"
)

// version is set at build time (-ldflags "-X main.version=...").
var version = "dev"

func main() {
	if len(os.Args) > 1 && os.Args[1] == "health" {
		os.Exit(health())
	}
	os.Exit(run())
}

func run() int {
	log := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	cfg, err := config.FromOS()
	if err != nil {
		log.Error("invalid configuration", "error", err.Error())
		return runner.ExitConfig
	}
	api, err := client.New(cfg.APIURL, cfg.Credential, cfg.CAFile, "flowyard-worker-go/"+version)
	if err != nil {
		log.Error("invalid configuration", "error", err.Error())
		return runner.ExitConfig
	}
	registry := telemetry.NewRegistry(cfg.Instance)
	r := runner.New(api, handler.Builtins(cfg.RandomSeed), runner.Settings{Instance: cfg.Instance, Version: version,
		Concurrency: cfg.Concurrency, ShutdownGrace: cfg.ShutdownGrace}, telemetry.Worker{R: registry},
		log.With("component", "runner"))
	if cfg.ManagementPort > 0 {
		server := &http.Server{Addr: ":" + strconv.Itoa(cfg.ManagementPort), Handler: registry.Handler(r.Healthy),
			ReadHeaderTimeout: 5 * time.Second}
		go func() {
			if err := server.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
				log.Warn("management port unavailable", "error", err.Error())
			}
		}()
		defer server.Shutdown(context.Background())
	}
	stop := make(chan struct{})
	signals := make(chan os.Signal, 2)
	signal.Notify(signals, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		<-signals
		log.Info("stopping: no new claims; in-flight tasks may finish", "grace", cfg.ShutdownGrace.String())
		close(stop)
		<-signals
		log.Warn("second signal: exiting at once")
		r.Abandon()
		os.Exit(130)
	}()
	log.Info("starting", "version", version, "instance", cfg.Instance, "concurrency", cfg.Concurrency,
		"api", cfg.APIURL.Scheme+"://"+cfg.APIURL.Host)
	code := r.Run(stop)
	if code == runner.ExitHalt {
		// A chaos kill: no release, no deregistration, like kill -9.
		os.Exit(runner.ExitHalt)
	}
	return code
}

// health asks the local management port whether the worker has a session (for container health checks).
func health() int {
	port := os.Getenv("FLOWYARD_MANAGEMENT_PORT")
	if port == "" {
		port = "9466"
	}
	c := &http.Client{Timeout: 3 * time.Second}
	resp, err := c.Get("http://" + net.JoinHostPort("127.0.0.1", port) + "/healthz")
	if err != nil {
		fmt.Fprintln(os.Stderr, "unhealthy:", err)
		return 1
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		fmt.Fprintln(os.Stderr, "unhealthy:", resp.Status)
		return 1
	}
	return 0
}
