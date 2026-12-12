// Package config reads the Go worker's settings from the environment (ADR 0012). Lease, heartbeat, poll and claim
// limits are not settings of the worker: they come from the session the API answers.
package config

import (
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// Config is the worker's configuration.
type Config struct {
	APIURL         *url.URL
	Credential     string
	Instance       string
	Concurrency    int
	ShutdownGrace  time.Duration
	Insecure       bool
	CAFile         string
	RandomSeed     *int64
	ManagementPort int
}

var instancePattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,100}$`)
var tokenPattern = regexp.MustCompile(`^fyw_[a-z0-9][a-z0-9-]{0,39}_[A-Za-z0-9_-]{32,128}$`)

// Getenv reads one variable; tests substitute their own.
type Getenv func(string) string

// Load reads and validates the configuration.
func Load(getenv Getenv, readFile func(string) ([]byte, error), hostname func() (string, error)) (*Config, error) {
	cfg := &Config{Concurrency: 8, ShutdownGrace: 20 * time.Second, ManagementPort: 9466}
	raw := strings.TrimSpace(getenv("FLOWYARD_WORKER_API_URL"))
	if raw == "" {
		return nil, errors.New("FLOWYARD_WORKER_API_URL is required")
	}
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil {
		return nil, errors.New("FLOWYARD_WORKER_API_URL must be an http or https URL without credentials")
	}
	cfg.APIURL = u
	cfg.Insecure = getenv("FLOWYARD_WORKER_API_INSECURE") == "true"
	if u.Scheme == "http" && !cfg.Insecure && !LoopbackLiteral(u.Hostname()) {
		return nil, errors.New("FLOWYARD_WORKER_API_URL uses plain http to a host that is not a loopback " +
			"address; use https (TLS at a reverse proxy) or set FLOWYARD_WORKER_API_INSECURE=true on a private network")
	}
	credential, err := credential(getenv, readFile)
	if err != nil {
		return nil, err
	}
	cfg.Credential = credential
	cfg.Instance = strings.TrimSpace(getenv("FLOWYARD_WORKER_ID"))
	if cfg.Instance == "" {
		host, err := hostname()
		if err != nil || host == "" {
			host = "go-worker"
		}
		cfg.Instance = sanitize(host)
	}
	if !instancePattern.MatchString(cfg.Instance) {
		return nil, fmt.Errorf("FLOWYARD_WORKER_ID must match %s", instancePattern)
	}
	if v := getenv("FLOWYARD_WORKER_CONCURRENCY"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > 1000 {
			return nil, errors.New("FLOWYARD_WORKER_CONCURRENCY must be an integer between 1 and 1000")
		}
		cfg.Concurrency = n
	}
	if v := getenv("FLOWYARD_WORKER_SHUTDOWN_GRACE"); v != "" {
		d, err := time.ParseDuration(v)
		if err != nil || d < 0 {
			return nil, errors.New("FLOWYARD_WORKER_SHUTDOWN_GRACE must be a duration such as 20s")
		}
		cfg.ShutdownGrace = d
	}
	cfg.CAFile = getenv("FLOWYARD_WORKER_API_CA_FILE")
	if v := getenv("FLOWYARD_WORKER_RANDOM_SEED"); v != "" {
		seed, err := strconv.ParseInt(v, 10, 64)
		if err != nil {
			return nil, errors.New("FLOWYARD_WORKER_RANDOM_SEED must be an integer")
		}
		cfg.RandomSeed = &seed
	}
	if v := getenv("FLOWYARD_MANAGEMENT_PORT"); v != "" {
		port, err := strconv.Atoi(v)
		if err != nil || port < -1 || port > 65535 {
			return nil, errors.New("FLOWYARD_MANAGEMENT_PORT must be a port number (-1 disables it)")
		}
		cfg.ManagementPort = port
	}
	return cfg, nil
}

func credential(getenv Getenv, readFile func(string) ([]byte, error)) (string, error) {
	value := getenv("FLOWYARD_WORKER_CREDENTIAL")
	if file := getenv("FLOWYARD_WORKER_CREDENTIAL_FILE"); file != "" {
		if value != "" {
			return "", errors.New("set FLOWYARD_WORKER_CREDENTIAL or FLOWYARD_WORKER_CREDENTIAL_FILE, not both")
		}
		data, err := readFile(file)
		if err != nil {
			return "", errors.New("FLOWYARD_WORKER_CREDENTIAL_FILE could not be read")
		}
		value = strings.TrimSuffix(strings.TrimSuffix(string(data), "\n"), "\r")
	}
	if value == "" {
		return "", errors.New("FLOWYARD_WORKER_CREDENTIAL or FLOWYARD_WORKER_CREDENTIAL_FILE is required")
	}
	if !tokenPattern.MatchString(value) {
		// Never echo the value: it is a secret.
		return "", errors.New("the worker credential must have the form fyw_<name>_<secret>")
	}
	return value, nil
}

// LoopbackLiteral reports whether host is a loopback IP literal (a name that resolves to loopback is not).
func LoopbackLiteral(host string) bool {
	ip := net.ParseIP(strings.Trim(host, "[]"))
	return ip != nil && ip.IsLoopback()
}

func sanitize(host string) string {
	var b strings.Builder
	for _, r := range host {
		if r == '.' || r == '_' || r == '-' || (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') {
			b.WriteRune(r)
		} else {
			b.WriteRune('-')
		}
	}
	s := b.String()
	if len(s) > 100 {
		s = s[:100]
	}
	return s
}

// FromOS loads the configuration from the process environment.
func FromOS() (*Config, error) {
	return Load(os.Getenv, os.ReadFile, os.Hostname)
}
