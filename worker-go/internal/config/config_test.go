package config

import (
	"errors"
	"strings"
	"testing"
)

const token = "fyw_pool_0123456789abcdefghijklmnopqrstuvwxyzABCDEFG"

func env(m map[string]string) Getenv { return func(k string) string { return m[k] } }

func noFile(string) ([]byte, error) { return nil, errors.New("no file") }
func host() (string, error)         { return "box.local", nil }

func TestDefaultsAndDerivedInstance(t *testing.T) {
	cfg, err := Load(env(map[string]string{"FLOWYARD_WORKER_API_URL": "https://flowyard.example:8443",
		"FLOWYARD_WORKER_CREDENTIAL": token}), noFile, host)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Concurrency != 8 || cfg.ManagementPort != 9466 || cfg.Instance != "box.local" {
		t.Fatalf("unexpected defaults %+v", cfg)
	}
}

func TestPlainHTTPOnlyToLoopbackLiteralsOrWithTheOptIn(t *testing.T) {
	for url, ok := range map[string]bool{
		"http://127.0.0.1:8082": true, "http://[::1]:8082": true, "http://localhost:8082": false,
		"http://api:8082": false, "https://api:8082": true} {
		_, err := Load(env(map[string]string{"FLOWYARD_WORKER_API_URL": url, "FLOWYARD_WORKER_CREDENTIAL": token}),
			noFile, host)
		if (err == nil) != ok {
			t.Errorf("%s: err %v, want ok=%v", url, err, ok)
		}
	}
	_, err := Load(env(map[string]string{"FLOWYARD_WORKER_API_URL": "http://api:8082",
		"FLOWYARD_WORKER_CREDENTIAL": token, "FLOWYARD_WORKER_API_INSECURE": "true"}), noFile, host)
	if err != nil {
		t.Fatalf("the opt-in must allow plain http: %v", err)
	}
}

func TestCredentialFileIsTrimmedAndBadCredentialsAreNeverEchoed(t *testing.T) {
	read := func(string) ([]byte, error) { return []byte(token + "\n"), nil }
	cfg, err := Load(env(map[string]string{"FLOWYARD_WORKER_API_URL": "https://a",
		"FLOWYARD_WORKER_CREDENTIAL_FILE": "/run/secret"}), read, host)
	if err != nil || cfg.Credential != token {
		t.Fatalf("credential file: %v", err)
	}
	secret := "not-a-token-but-secret-value"
	_, err = Load(env(map[string]string{"FLOWYARD_WORKER_API_URL": "https://a",
		"FLOWYARD_WORKER_CREDENTIAL": secret}), noFile, host)
	if err == nil || strings.Contains(err.Error(), secret) {
		t.Fatalf("a malformed credential must be refused without echoing it: %v", err)
	}
	_, err = Load(env(map[string]string{"FLOWYARD_WORKER_API_URL": "https://a", "FLOWYARD_WORKER_CREDENTIAL": token,
		"FLOWYARD_WORKER_CREDENTIAL_FILE": "/x"}), noFile, host)
	if err == nil {
		t.Fatal("both credential sources set must be refused")
	}
}

func TestInvalidValues(t *testing.T) {
	for k, v := range map[string]string{"FLOWYARD_WORKER_CONCURRENCY": "0", "FLOWYARD_WORKER_ID": "a b",
		"FLOWYARD_WORKER_SHUTDOWN_GRACE": "soon", "FLOWYARD_MANAGEMENT_PORT": "70000"} {
		_, err := Load(env(map[string]string{"FLOWYARD_WORKER_API_URL": "https://a", "FLOWYARD_WORKER_CREDENTIAL": token,
			k: v}), noFile, host)
		if err == nil {
			t.Errorf("%s=%s must be refused", k, v)
		}
	}
	if _, err := Load(env(map[string]string{}), noFile, host); err == nil {
		t.Error("a missing URL must be refused")
	}
}
