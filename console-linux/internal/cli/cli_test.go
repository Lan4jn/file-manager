package cli

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
)

const testToken = "private-bearer-fixture"

func invoke(args []string, input string) (int, string, string) {
	var out, errOut bytes.Buffer
	code := Run(context.Background(), args, strings.NewReader(input), &out, &errOut)
	return code, out.String(), errOut.String()
}

func mustRun(t *testing.T, args []string, input string) string {
	t.Helper()
	code, out, errOut := invoke(args, input)
	if code != 0 || errOut != "" || strings.Contains(out, testToken) {
		t.Fatalf("%v: exit=%d stdout=%q stderr=%q", args, code, out, errOut)
	}
	return out
}

func object(t *testing.T, raw string) map[string]any {
	t.Helper()
	var result map[string]any
	if err := json.Unmarshal([]byte(raw), &result); err != nil || result == nil {
		t.Fatalf("expected JSON object, got %q: %v", raw, err)
	}
	return result
}

func agent(t *testing.T, handler http.HandlerFunc) (string, string, string) {
	t.Helper()
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.Header.Get("Authorization") != "Bearer "+testToken {
			w.WriteHeader(http.StatusUnauthorized)
			fmt.Fprint(w, `{"error":"Unauthorized"}`)
			return
		}
		handler(w, r)
	}))
	server.Config.ErrorLog = log.New(io.Discard, "", 0)
	server.StartTLS()
	t.Cleanup(server.Close)
	path := filepath.Join(t.TempDir(), "profiles.json")
	mustRun(t, []string{"profile", "add", "local", "--token-stdin", "--config", path, "--url", server.URL}, testToken+"\r\n")
	digest := sha256.Sum256(server.Certificate().Raw)
	return path, hex.EncodeToString(digest[:]), server.URL
}

func TestExecuteDispatchesModeAndGlobalOptionsAnywhere(t *testing.T) {
	ctx := context.Background()
	var out, errOut bytes.Buffer
	calls := 0
	modes := map[string]Mode{"gui": func(got context.Context, opts Options, args []string, in io.Reader, out, errOut io.Writer) error {
		calls++
		if got != ctx || opts != (Options{Config: "custom.json", Profile: "home", JSON: true}) || strings.Join(args, " ") != "--listen 127.0.0.1:0" {
			t.Errorf("context/options/args incorrect: %+v %q", opts, args)
		}
		_, err := io.Copy(out, in)
		return err
	}}
	code := Execute(ctx, []string{"--config=custom.json", "gui", "--listen", "127.0.0.1:0", "--json", "--profile", "home"}, strings.NewReader("input"), &out, &errOut, modes)
	if code != 0 || calls != 1 || out.String() != "input" || errOut.Len() != 0 {
		t.Fatalf("exit=%d calls=%d stdout=%q stderr=%q", code, calls, out.String(), errOut.String())
	}
}

func TestVersionDoesNotRequireProfile(t *testing.T) {
	got := mustRun(t, []string{"--profile", "missing", "version", "--config", filepath.Join(t.TempDir(), "missing.json"), "--json"}, "")
	if object(t, got)["version"] != "2.0-beta-build162" {
		t.Fatalf("unexpected version: %s", got)
	}
}

func TestTrustPinRequiresMatchingManualPinAndExplicitReset(t *testing.T) {
	var calls atomic.Int32
	path, pin, _ := agent(t, func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		fmt.Fprint(w, `{"version":"fixture","hostName":"localhost","controlMode":"offline"}`)
	})
	prefix := []string{"--config", path, "profile", "--profile=local", "trust-pin", "--json"}
	assertPinErr := func(args []string, expectedCode string) {
		t.Helper()
		code, out, errOut := invoke(args, "")
		if code == 0 || out != "" || strings.Contains(errOut, testToken) {
			t.Fatalf("exit=%d stdout=%q stderr=%q", code, out, errOut)
		}
		fields := object(t, errOut)
		if fields["code"] != expectedCode || fields["actual"] != pin {
			t.Fatalf("unexpected fingerprint diagnostic: %v", fields)
		}
	}
	assertPinErr(prefix, "pin_required")
	wrongPin := strings.Repeat("f", 64)
	assertPinErr(append(append([]string{}, prefix...), "--pin", wrongPin), "pin_mismatch")
	if calls.Load() != 0 {
		t.Fatalf("untrusted TLS received HTTP requests: %d", calls.Load())
	}
	mustRun(t, append(append([]string{}, prefix...), "--pin", pin), "")
	if calls.Load() != 1 {
		t.Fatalf("trust did not verify credentials via Agent: %d", calls.Load())
	}
	code, out, errOut := invoke(append(append([]string{}, prefix...), "--pin", wrongPin), "")
	if code == 0 || out != "" || !strings.Contains(errOut, "reset-pin") || calls.Load() != 1 {
		t.Fatalf("replacement was not stopped: exit=%d out=%q err=%q requests=%d", code, out, errOut, calls.Load())
	}
	mustRun(t, []string{"profile", "reset-pin", "local", "--config", path}, "")
	assertPinErr(prefix, "pin_required")
}

func TestProfileTokenFromEnvNeverPrinted(t *testing.T) {
	t.Setenv("CONSOLE_FIXTURE_TOKEN", testToken)
	path := filepath.Join(t.TempDir(), "profiles.json")
	mustRun(t, []string{"profile", "add", "--name", "env", "--url", "https://example.invalid", "--token-env=CONSOLE_FIXTURE_TOKEN", "--config", path, "--json"}, "")
	out := mustRun(t, []string{"profile", "list", "--config", path, "--json"}, "")
	var rows []map[string]any
	if err := json.Unmarshal([]byte(out), &rows); err != nil || len(rows) != 1 || rows[0]["name"] != "env" {
		t.Fatalf("profile list: %q (%v)", out, err)
	}
	if _, ok := rows[0]["token"]; ok {
		t.Fatal("profile list exposed a credential field")
	}
	mustRun(t, []string{"profile", "remove", "env", "--config", path}, "")
	if got := strings.TrimSpace(mustRun(t, []string{"profile", "list", "--config", path, "--json"}, "")); got != "[]" {
		t.Fatalf("removed profile still visible: %q", got)
	}
}

func TestStatusOffline503IsSuccessfulButStorage503Fails(t *testing.T) {
	var online atomic.Bool
	path, pin, _ := agent(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/agent/api/info":
			mode := "offline"
			if online.Load() {
				mode = "online"
			}
			fmt.Fprintf(w, `{"version":"fixture","hostName":"localhost","mainServerOnline":%t,"controlMode":%q,"tlsEnabled":true,"certSha256":"unverified-claim"}`, online.Load(), mode)
		case "/agent/api/health", "/agent/api/zones":
			w.WriteHeader(http.StatusServiceUnavailable)
			fmt.Fprintf(w, `{"error":"offline %s\u001b[31m"}`, testToken)
		default:
			t.Errorf("unexpected route %s", r.URL.Path)
			http.NotFound(w, r)
		}
	})
	mustRun(t, []string{"profile", "trust-pin", "local", "--pin", pin, "--config", path}, "")
	out := object(t, mustRun(t, []string{"status", "--config", path, "--profile", "local", "--json"}, ""))
	healthErr, _ := out["healthError"].(map[string]any)
	if out["info"] != nil || out["controlMode"] != "offline" || out["tlsFingerprint"] != pin || out["health"] != nil || healthErr["status"] != float64(503) {
		t.Fatalf("unexpected status: %+v", out)
	}
	for _, command := range [][]string{{"zone", "list"}, {"status"}} {
		online.Store(true)
		args := append(append([]string{}, command...), "--config", path, "--json")
		code, _, errOut := invoke(args, "")
		if code == 0 || strings.Contains(errOut, testToken) || object(t, errOut)["status"] != float64(503) {
			t.Fatalf("%v: exit=%d stderr=%q", command, code, errOut)
		}
	}
}

func TestStorageRequestsKeepZoneDataAndAcceptBodyOnStdin(t *testing.T) {
	type request struct{ method, path, query, body string }
	requests := make(chan request, 4)
	path, pin, _ := agent(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/agent/api/info" {
			fmt.Fprint(w, `{"version":"fixture","hostName":"localhost","controlMode":"online"}`)
			return
		}
		body, _ := io.ReadAll(r.Body)
		requests <- request{r.Method, r.URL.Path, r.URL.RawQuery, strings.TrimSpace(string(body))}
		fmt.Fprint(w, `{"ok":true,"deleted":true}`)
	})
	mustRun(t, []string{"profile", "trust-pin", "local", "--pin", pin, "--config", path}, "")
	for _, tc := range []struct {
		args []string
		in   string
		want request
	}{
		{[]string{"zone", "delete", "docs"}, "", request{"DELETE", "/agent/api/zones/docs", "keepPhysicalData=true", ""}},
		{[]string{"zone", "delete", "docs", "--delete-data"}, "", request{"DELETE", "/agent/api/zones/docs", "keepPhysicalData=false", ""}},
		{[]string{"zone", "import", "disk", "--file=-"}, `{"zoneNames":["bucket"]}`, request{"POST", "/agent/api/datasources/disk/import-zones", "", `{"zoneNames":["bucket"]}`}},
		{[]string{"datasource", "toggle", "--id", "disk", "--enabled=false"}, "", request{"POST", "/agent/api/datasources/disk/toggle", "", `{"enabled":false}`}},
	} {
		args := append(tc.args, "--profile=local", "--config", path)
		mustRun(t, args, tc.in)
		select {
		case got := <-requests:
			if got != tc.want {
				t.Fatalf("request=%+v want=%+v", got, tc.want)
			}
		default:
			t.Fatal("no Agent request received")
		}
	}
}

func TestStorageOutputRedactsCredentialsAndTerminalControls(t *testing.T) {
	path, pin, _ := agent(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/agent/api/info" {
			fmt.Fprint(w, `{"version":"fixture","hostName":"localhost","controlMode":"online"}`)
			return
		}
		fmt.Fprintf(w, `[{"id":"d1","name":"disk\u001b[31m\u009b0m\u202e\trow","description":"echo %s","config":{"endpoint":"visible","access_key":"sensitive-access","secretKey":"sensitive-secret","nested":[{"Authorization":"sensitive-auth"}]}}]`, testToken)
	})
	mustRun(t, []string{"profile", "trust-pin", "local", "--pin", pin, "--config", path}, "")
	for _, extra := range [][]string{nil, {"--json"}} {
		out := mustRun(t, append([]string{"datasource", "list", "--config", path}, extra...), "")
		for _, forbidden := range []string{"sensitive-", "\x1b", "\u009b", "\u202e", `\u001b`, `\u009b`, `\u202e`, "[31m"} {
			if strings.Contains(out, forbidden) {
				t.Fatalf("unsafe output (%q): %q", forbidden, out)
			}
		}
		if !strings.Contains(out, "d1") || !strings.Contains(out, "disk") || !strings.Contains(out, "visible") {
			t.Fatalf("lost useful fields: %q", out)
		}
	}
}
