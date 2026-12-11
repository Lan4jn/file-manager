package cli

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
)

func TestTrustPinDoesNotSaveUnrecognizedAgentInfo(t *testing.T) {
	var recognized atomic.Bool
	path, pin, _ := agent(t, func(w http.ResponseWriter, _ *http.Request) {
		if recognized.Load() {
			fmt.Fprint(w, `{"controlMode":"online"}`)
		} else {
			fmt.Fprint(w, `{"unexpected":true}`)
		}
	})
	code, out, _ := invoke([]string{"profile", "trust-pin", "--pin", pin, "--config", path, "--json"}, "")
	if code == 0 || out != "" {
		t.Fatalf("unrecognized endpoint was trusted: exit=%d out=%q", code, out)
	}
	recognized.Store(true)
	_, _, errOut := invoke([]string{"info", "--config", path, "--json"}, "")
	if object(t, errOut)["code"] != "pin_required" {
		t.Fatalf("rejected pin was nevertheless saved: %q", errOut)
	}
}

func TestStatusWithCleartextLoopbackHasNoFingerprint(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.Header.Get("Authorization") != "Bearer "+testToken {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		switch r.URL.Path {
		case "/agent/api/info":
			fmt.Fprint(w, `{"controlMode":"online","tlsEnabled":true,"certSha256":"unverified-claim"}`)
		case "/agent/api/health":
			fmt.Fprint(w, `{"healthy":true}`)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(server.Close)
	path := filepath.Join(t.TempDir(), "profiles.json")
	mustRun(t, []string{"profile", "add", "local", "--token-stdin", "--config", path, "--url", server.URL}, testToken)
	code, out, errOut := invoke([]string{"status", "--config", path, "--json"}, "")
	if code != 0 || !strings.Contains(errOut, "明文 HTTP（无 TLS）") || strings.Contains(errOut, "trust-pin") {
		t.Fatalf("cleartext status: exit=%d stderr=%q", code, errOut)
	}
	status := object(t, out)
	if pin, exists := status["tlsFingerprint"]; !exists || pin != nil || status["tlsEnabled"] != false || status["transport"] != "http" || status["healthError"] != nil || status["health"].(map[string]any)["healthy"] != true {
		t.Fatalf("cleartext status: %v", status)
	}
}

func TestTokenStdinRejectsCharacterDeviceInsteadOfEchoingInput(t *testing.T) {
	device, err := os.Open(os.DevNull)
	if err != nil {
		t.Fatal(err)
	}
	defer device.Close()
	info, err := device.Stat()
	if err != nil || info.Mode()&os.ModeCharDevice == 0 {
		t.Skip("platform does not expose its null device as a character device")
	}
	s := session{in: device}
	_, err = s.readToken(true, "")
	if err == nil || !strings.Contains(err.Error(), "重定向") {
		t.Fatalf("expected an instruction to redirect stdin, got %v", err)
	}
}

func TestBadArgumentsDoNotEchoPotentialCredentials(t *testing.T) {
	for _, args := range [][]string{
		{"ping", "--" + testToken, "--json"},
		{"profile", "add", "--token", testToken, "--json"},
		{"datasource", "create", "--data", `{"password":"` + testToken + `"`, "--json"},
		{"datasource", "update", "--datasource-id id", "ignored", "actual", "--file", "-", "--json"},
	} {
		code, out, errOut := invoke(args, `{}`)
		if code != 2 || out != "" || strings.Contains(errOut, testToken) || object(t, errOut)["code"] != "usage_error" {
			t.Fatalf("unexpected error: exit=%d stdout=%q stderr=%q", code, out, errOut)
		}
	}
}

func TestMutationsAcceptBodySourceAndNeverEchoRequestCredentials(t *testing.T) {
	const storageSecret = "storage-secret-fixture"
	received := make(chan string, 3)
	path, pin, _ := agent(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/agent/api/info" {
			fmt.Fprint(w, `{"controlMode":"online"}`)
			return
		}
		if r.Method != http.MethodPost || r.URL.Path != "/agent/api/datasources/test" {
			t.Errorf("unexpected request: %s %s", r.Method, r.URL.Path)
		}
		body, _ := io.ReadAll(r.Body)
		received <- string(body)
		w.WriteHeader(http.StatusBadRequest)
		fmt.Fprintf(w, `{"error":"rejected secret %s"}`, storageSecret)
	})
	mustRun(t, []string{"profile", "trust-pin", "--pin", pin, "--config", path}, "")
	body := `{"config":{"secretKey":"storage-secret-fixture"}}`
	f := filepath.Join(t.TempDir(), "datasource.json")
	if err := os.WriteFile(f, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ flag, value, in string }{
		{"--data", body, ""},
		{"--file", f, ""},
		{"--data", "-", body},
	} {
		code, out, errOut := invoke([]string{"datasource", "test", tc.flag, tc.value, "--config", path, "--json"}, tc.in)
		if code == 0 || out != "" || strings.Contains(errOut, storageSecret) || object(t, errOut)["status"] != float64(400) {
			t.Fatalf("unexpected result: exit=%d stdout=%q stderr=%q", code, out, errOut)
		}
		select {
		case got := <-received:
			if got != body {
				t.Fatal("request JSON did not reach the Agent unchanged")
			}
		default:
			t.Fatal("request did not reach Agent")
		}
	}
}
