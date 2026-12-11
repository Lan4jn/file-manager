package gui

import (
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"file-manager/console-linux/internal/profile"
)

type entryWriter chan string

func (w entryWriter) Write(p []byte) (int, error) {
	w <- string(p)
	return len(p), nil
}

type browser struct {
	t      *testing.T
	client *http.Client
	entry  string
	origin string
	config string
	cookie *http.Cookie
	proof  string
	csrf   string
}

func startGUI(t *testing.T, selected string) *browser {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	out := make(entryWriter, 4)
	done := make(chan error, 1)
	config := filepath.Join(t.TempDir(), "profiles.json")
	go func() { done <- Run(ctx, config, selected, []string{"--no-open"}, out, io.Discard) }()
	var addr string
	t.Cleanup(func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Error(err)
			}
		case <-time.After(5 * time.Second):
			t.Error("GUI did not stop after context cancellation")
		}
		select {
		case extra := <-out:
			t.Errorf("--no-open printed another line: %q", extra)
		default:
		}
		if addr != "" {
			if c, err := net.DialTimeout("tcp4", addr, time.Second); err == nil {
				c.Close()
				t.Errorf("listener still accepts connections after GUI shutdown: %s", addr)
			}
		}
	})
	var entry string
	select {
	case s := <-out:
		entry = strings.TrimSpace(s)
	case <-time.After(2 * time.Second):
		t.Fatal("--no-open did not print an entrance URL")
	}
	u, err := url.Parse(entry)
	if err != nil || u.Scheme != "http" || u.Hostname() != "127.0.0.1" || u.Port() == "" {
		t.Fatalf("not a loopback entrance URL: %q (%v)", entry, err)
	}
	addr = u.Host
	b := &browser{t: t, entry: entry, origin: u.Scheme + "://" + u.Host, config: config,
		client: &http.Client{Timeout: 3 * time.Second, Transport: &http.Transport{},
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}
	t.Cleanup(b.client.CloseIdleConnections)
	return b
}

func (b *browser) request(method, target, body string, edit func(*http.Request)) (*http.Response, string) {
	b.t.Helper()
	if strings.HasPrefix(target, "/") {
		target = b.origin + target
	}
	r, err := http.NewRequest(method, target, strings.NewReader(body))
	if err != nil {
		b.t.Fatal(err)
	}
	if b.cookie != nil {
		r.AddCookie(b.cookie)
	}
	if b.proof != "" {
		r.Header.Set("X-FMCTL-Session", b.proof)
	}
	if method == http.MethodPost {
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Origin", b.origin)
		r.Header.Set("X-FMCTL-CSRF", b.csrf)
	}
	if edit != nil {
		edit(r)
	}
	res, err := b.client.Do(r)
	if err != nil {
		b.t.Fatal(err)
	}
	defer res.Body.Close()
	data, err := io.ReadAll(res.Body)
	if err != nil {
		b.t.Fatal(err)
	}
	return res, string(data)
}

func (b *browser) authenticate() {
	b.t.Helper()
	res, body := b.request("GET", b.entry, "", nil)
	location := res.Header.Get("Location")
	if res.StatusCode != http.StatusSeeOther || !strings.HasPrefix(location, "/") || len(res.Cookies()) != 1 {
		b.t.Fatalf("entry: status=%d headers=%v body=%q", res.StatusCode, res.Header, body)
	}
	b.cookie = res.Cookies()[0]
	b.proof, _ = strings.CutPrefix(location, "/#session=")
	if location == "/" {
		b.proof = ""
	}
	res, body = b.request("GET", "/local-api/profiles", "", nil)
	var data struct{ CSRF string }
	if res.StatusCode != http.StatusOK || json.Unmarshal([]byte(body), &data) != nil || data.CSRF == "" {
		b.t.Fatalf("profiles: status=%d body=%s", res.StatusCode, body)
	}
	b.csrf = data.CSRF
}

func TestGUIShutdownWaitsForDeferredRemoteCleanup(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	entered := make(chan struct{})
	ts := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(entered)
		<-r.Context().Done()
		// Like the installer's cleanup, this work deliberately has a separate
		// budget after cancellation, and outlives the former 2s shutdown limit.
		<-time.After(2200 * time.Millisecond)
		w.WriteHeader(http.StatusNoContent)
	}))
	ts.Config.BaseContext = func(net.Listener) context.Context { return ctx }
	ts.Start()
	defer func() { cancel(); ts.Close() }()
	client := ts.Client()
	client.Timeout = 6 * time.Second
	done := make(chan error, 1)
	go func() {
		res, err := client.Get(ts.URL)
		if err == nil {
			res.Body.Close()
			if res.StatusCode != http.StatusNoContent {
				err = fmt.Errorf("unexpected response status: %d", res.StatusCode)
			}
		}
		done <- err
	}()
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("test request never entered the HTTP handler")
	}
	cancel()
	shutdownConsole(ts.Config)
	if err := <-done; err != nil {
		t.Fatalf("console interrupted a canceled request before its cleanup finished: %v", err)
	}
}

func TestGUIShellShowsLocalConsoleVersionWithoutAgent(t *testing.T) {
	b := startGUI(t, "")
	for _, path := range []string{"/", "/index.html"} {
		res, page := b.request(http.MethodGet, path, "", nil)
		if res.StatusCode != http.StatusOK || !strings.Contains(page, `>控制台版本 2.0-beta-build162</span>`) {
			t.Errorf("GET %s: status=%d, missing local console version in title bar", path, res.StatusCode)
		}
	}
}

func TestOneTimeEntranceAndSession(t *testing.T) {
	b := startGUI(t, "")
	u, _ := url.Parse(b.entry)
	ticket := strings.TrimPrefix(u.Path, "/_enter/")
	res, shell := b.request("GET", "/", "", nil)
	if res.StatusCode != http.StatusOK || !strings.Contains(shell, `console.js`) {
		t.Fatalf("non-secret page shell must load before a Strict cookie is eligible: %d", res.StatusCode)
	}
	for _, path := range []string{"/local-api/profiles", "/local-api/profile", "/local-api/call", "/local-api/unknown"} {
		res, _ := b.request("GET", path, "", nil)
		if res.StatusCode != http.StatusUnauthorized {
			t.Errorf("unauthenticated GET %s: %d", path, res.StatusCode)
		}
	}
	b.authenticate()
	if !b.cookie.HttpOnly || b.cookie.SameSite != http.SameSiteStrictMode || b.cookie.Domain != "" || b.cookie.Path != "/" {
		t.Fatalf("incorrect session cookie attributes: %v", b.cookie)
	}
	tokens := map[string]bool{}
	for _, token := range []string{ticket, b.cookie.Value, b.proof, b.csrf} {
		data, err := base64.RawURLEncoding.DecodeString(token)
		if err != nil || len(data) < 32 || tokens[token] {
			t.Fatal("expected four independent tokens with at least 256 bits of space each")
		}
		tokens[token] = true
	}
	res, _ = b.request("GET", b.entry, "", nil)
	if res.StatusCode == http.StatusSeeOther || len(res.Cookies()) != 0 {
		t.Fatal("entry token replay issued a session")
	}
	res, _ = b.request("GET", "/", "", nil)
	if res.StatusCode != http.StatusOK || !strings.Contains(res.Header.Get("Content-Security-Policy"), "frame-ancestors 'none'") ||
		res.Header.Get("Referrer-Policy") != "no-referrer" || !strings.Contains(res.Header.Get("Cache-Control"), "no-store") {
		t.Fatalf("authenticated page: status=%d headers=%v", res.StatusCode, res.Header)
	}
	res, _ = b.request("GET", "/local-api/profiles", "", func(r *http.Request) {
		r.AddCookie(&http.Cookie{Name: b.cookie.Name, Value: b.cookie.Value})
	})
	if res.StatusCode == http.StatusOK {
		t.Fatal("ambiguous session cookie accepted")
	}
}

func TestExpiredEntranceCannotStartSession(t *testing.T) {
	s := newConsole("127.0.0.1:17645", "", "")
	r := httptest.NewRequest(http.MethodGet, s.origin+entrancePrefix+s.ticket, nil)
	s.ticketExpires = time.Now().Add(-time.Second)
	w := httptest.NewRecorder()
	s.ServeHTTP(w, r)
	res := w.Result()
	defer res.Body.Close()
	if res.StatusCode != http.StatusUnauthorized || len(res.Cookies()) != 0 || res.Header.Get("Location") != "" {
		t.Fatalf("expired entrance activated a session: %d", res.StatusCode)
	}
}

func TestProfileAPIRequiresIndependentSessionProof(t *testing.T) {
	b := startGUI(t, "")
	b.authenticate()
	for _, edit := range []func(*http.Request){
		func(r *http.Request) { r.Header.Del("X-FMCTL-Session") },
		func(r *http.Request) { r.Header.Set("X-FMCTL-Session", b.cookie.Value) },
		func(r *http.Request) { r.Header.Add("X-FMCTL-Session", b.proof) },
	} {
		res, body := b.request("GET", "/local-api/profiles", "", edit)
		if res.StatusCode != http.StatusUnauthorized || strings.Contains(body, `"csrf"`) {
			t.Fatalf("profiles accessible without exact session proof: %d %s", res.StatusCode, body)
		}
	}
	res, body := b.request("GET", "/", "", func(r *http.Request) { r.Header.Del("X-FMCTL-Session") })
	if res.StatusCode != http.StatusOK || b.proof == "" || strings.Contains(body, b.proof) {
		t.Fatal("session proof missing or exposed by the cookie-only page")
	}
}

func TestMutationsRequireExactHostOriginAndCSRF(t *testing.T) {
	b := startGUI(t, "")
	b.authenticate()
	for _, path := range []string{"/local-api/profile", "/local-api/call"} {
		for _, tc := range []struct {
			name string
			edit func(*http.Request)
		}{
			{"wrong host", func(r *http.Request) { r.Host = "example.invalid" }},
			{"missing Origin", func(r *http.Request) { r.Header.Del("Origin") }},
			{"wrong Origin", func(r *http.Request) { r.Header.Set("Origin", b.origin+".invalid") }},
			{"Origin trailing slash", func(r *http.Request) { r.Header.Set("Origin", b.origin+"/") }},
			{"duplicate Origin", func(r *http.Request) { r.Header.Add("Origin", b.origin) }},
			{"wrong CSRF", func(r *http.Request) { r.Header.Set("X-FMCTL-CSRF", b.cookie.Value) }},
			{"duplicate CSRF", func(r *http.Request) { r.Header.Add("X-FMCTL-CSRF", b.csrf) }},
			{"missing session", func(r *http.Request) { r.Header.Del("Cookie") }},
		} {
			t.Run(path+"/"+tc.name, func(t *testing.T) {
				res, body := b.request("POST", path, `{}`, tc.edit)
				if res.StatusCode != http.StatusForbidden && res.StatusCode != http.StatusUnauthorized {
					t.Fatalf("got %d: %s", res.StatusCode, body)
				}
				if !json.Valid([]byte(body)) || !strings.Contains(res.Header.Get("Cache-Control"), "no-store") {
					t.Fatalf("unsafe error response: headers=%v body=%s", res.Header, body)
				}
			})
		}
		res, _ := b.request("POST", path, `{"ignored":"`+strings.Repeat("a", 2<<20)+`"}`, nil)
		if res.StatusCode != http.StatusRequestEntityTooLarge {
			t.Errorf("oversized %s body: %d", path, res.StatusCode)
		}
	}
	res, _ := b.request("GET", "/local-api/profiles", "", func(r *http.Request) {
		r.Header.Set("Origin", "http://localhost")
	})
	if res.StatusCode != http.StatusForbidden || res.Header.Get("Access-Control-Allow-Origin") != "" {
		t.Fatalf("cross-origin API read: status=%d, headers=%v", res.StatusCode, res.Header)
	}
}

func TestTrustPinProbesRealTLSAndCallKeepsUpstreamJSON(t *testing.T) {
	const token = "private-Agent-token-9769"
	const reply = "{\n  \"ok\": true, \"other\": 42\n}"
	var calls atomic.Int32
	var invalidAuth atomic.Bool
	var replyMode atomic.Int32
	agent := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Header.Get("Authorization") != "Bearer "+token || r.URL.Path != "/agent/api/ping" || r.Method != http.MethodGet {
			invalidAuth.Store(true)
		}
		w.Header().Set("Content-Type", "application/json")
		switch replyMode.Load() {
		case 1:
			w.WriteHeader(http.StatusForbidden)
			fmt.Fprintf(w, `{"error":"Agent refused %s"}`, token)
		case 2:
			// JSON unescaping must not bypass the response's token check.
			io.WriteString(w, `{"someKey":"\u0070rivate-Agent-token-9769"}`)
		default:
			io.WriteString(w, reply)
		}
	}))
	defer agent.Close()
	pinBytes := sha256.Sum256(agent.Certificate().Raw)
	pin := hex.EncodeToString(pinBytes[:])
	wrong := strings.Repeat("f", 64)
	b := startGUI(t, "agent")
	b.authenticate()
	post := func(route, payload string, status int) string {
		t.Helper()
		var req map[string]json.RawMessage
		if err := json.Unmarshal([]byte(payload), &req); err != nil {
			t.Fatal(err)
		}
		if string(req["action"]) != `"add"` {
			req["revision"], _ = json.Marshal(b.revision("agent"))
			data, _ := json.Marshal(req)
			payload = string(data)
		}
		res, body := b.request("POST", route, payload, nil)
		if res.StatusCode != status || strings.Contains(body, token) {
			t.Fatalf("%s: got %d want %d; body=%s", route, res.StatusCode, status, body)
		}
		return body
	}
	body := post("/local-api/profile", fmt.Sprintf(`{"action":"add","name":"agent","url":%q,"token":%q}`, agent.URL, token), http.StatusOK)
	if !strings.Contains(body, `"selected":"agent"`) || strings.Contains(body, `"token"`) {
		t.Fatalf("bad profile payload: %s", body)
	}
	const call = `{"profile":"agent","op":"ping","params":{}}`
	if body := post("/local-api/call", call, http.StatusConflict); !strings.Contains(body, `"code":"pin_required"`) {
		t.Fatalf("wrong unpinned error: %s", body)
	}
	if body := post("/local-api/profile", fmt.Sprintf(`{"action":"trust-pin","name":"agent","pin":%q}`, wrong), http.StatusConflict); !strings.Contains(body, `"code":"pin_mismatch"`) || !strings.Contains(strings.ToLower(body), pin) {
		t.Fatalf("wrong mismatch error: %s", body)
	}
	post("/local-api/call", call, http.StatusConflict)
	post("/local-api/profile", fmt.Sprintf(`{"action":"trust-pin","name":"agent","pin":%q}`, pin), http.StatusOK)
	if calls.Load() != 0 {
		t.Fatal("certificate probe sent an HTTP request to the Agent")
	}
	if got := post("/local-api/call", call, http.StatusOK); got != reply || calls.Load() != 1 || invalidAuth.Load() {
		t.Fatalf("raw call or Agent auth not preserved: %q calls=%d invalid=%v", got, calls.Load(), invalidAuth.Load())
	}
	post("/local-api/call", `{"profile":"agent","op":"https://example.invalid","params":{}}`, http.StatusBadRequest)
	if calls.Load() != 1 {
		t.Fatal("unknown operation reached the Agent")
	}
	replyMode.Store(1)
	body = post("/local-api/call", call, http.StatusForbidden)
	if !strings.Contains(body, `"status":403`) {
		t.Fatalf("Agent status omitted: %s", body)
	}
	replyMode.Store(2)
	post("/local-api/call", call, http.StatusBadGateway)
	post("/local-api/profile", `{"action":"reset-pin","name":"agent"}`, http.StatusOK)
	agent.Close()
	post("/local-api/profile", fmt.Sprintf(`{"action":"trust-pin","name":"agent","pin":%q}`, pin), http.StatusBadGateway)
	res, data := b.request("GET", "/local-api/profiles", "", nil)
	if res.StatusCode != http.StatusOK || !strings.Contains(data, `"pin":""`) {
		t.Fatalf("failed probe persisted a pin: status=%d body=%s", res.StatusCode, data)
	}
}

func TestTrustPinNeverSendsPlaintextRequest(t *testing.T) {
	var calls atomic.Int32
	agent := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { calls.Add(1) }))
	defer agent.Close()
	b := startGUI(t, "")
	b.authenticate()
	store := profile.Store{Path: b.config}
	if err := store.Add(profile.Profile{Name: "lab", URL: agent.URL, Token: "plaintext-profile-test-secret"}); err != nil {
		t.Fatal(err)
	}
	res, body := b.request("POST", "/local-api/profile", fmt.Sprintf(`{"action":"trust-pin","name":"lab","revision":%q,"pin":%q}`, b.revision("lab"), strings.Repeat("a", 64)), nil)
	if res.StatusCode != http.StatusBadRequest || calls.Load() != 0 {
		t.Fatalf("plaintext trust status=%d requests=%d body=%s", res.StatusCode, calls.Load(), body)
	}
}

func TestTrustPinRejectsProfileReplacedDuringTLSHandshake(t *testing.T) {
	b := startGUI(t, "")
	b.authenticate()
	store := profile.Store{Path: b.config}
	replacement := profile.Profile{Name: "lab", URL: "https://127.0.0.1:19091", Token: "replacement-profile-token"}
	agent := httptest.NewUnstartedServer(http.NotFoundHandler())
	agent.TLS = &tls.Config{GetConfigForClient: func(*tls.ClientHelloInfo) (*tls.Config, error) {
		if err := store.Remove("lab"); err != nil {
			return nil, err
		}
		return nil, store.Add(replacement)
	}}
	agent.StartTLS()
	defer agent.Close()
	if err := store.Add(profile.Profile{Name: "lab", URL: agent.URL, Token: "original-profile-token"}); err != nil {
		t.Fatal(err)
	}
	pin := sha256.Sum256(agent.Certificate().Raw)
	res, body := b.request("POST", "/local-api/profile", fmt.Sprintf(`{"action":"trust-pin","name":"lab","revision":%q,"pin":%q}`, b.revision("lab"), hex.EncodeToString(pin[:])), nil)
	if res.StatusCode != http.StatusConflict || !strings.Contains(body, `"code":"profile_changed"`) {
		t.Fatalf("replaced profile was not detected: status=%d body=%s", res.StatusCode, body)
	}
	if current, err := store.Get("lab"); err != nil || current != replacement {
		t.Fatal("the replacement profile or its pin was modified")
	}
}

func TestConcurrentProfileAddsAreNotLost(t *testing.T) {
	b := startGUI(t, "")
	b.authenticate()
	const n = 12
	var wg sync.WaitGroup
	for i := range n {
		wg.Go(func() {
			body := fmt.Sprintf(`{"action":"add","name":"host-%d","url":"https://127.0.0.1:19091","token":"distinct-secret-%d"}`, i, i)
			if res, data := b.request("POST", "/local-api/profile", body, nil); res.StatusCode != http.StatusOK {
				t.Errorf("add %d: %d %s", i, res.StatusCode, data)
			}
		})
	}
	wg.Wait()
	res, data := b.request("GET", "/local-api/profiles", "", nil)
	var result struct{ Profiles []struct{ Name string } }
	if res.StatusCode != http.StatusOK || json.Unmarshal([]byte(data), &result) != nil || len(result.Profiles) != n {
		t.Fatalf("profile changes lost: %d %s", res.StatusCode, data)
	}
}

func (b *browser) revision(name string) string {
	b.t.Helper()
	res, body := b.request("GET", "/local-api/profiles", "", nil)
	var result struct {
		Profiles []struct{ Name, Revision string }
	}
	if res.StatusCode == http.StatusOK && json.Unmarshal([]byte(body), &result) == nil {
		for _, p := range result.Profiles {
			if p.Name == name && p.Revision != "" {
				return p.Revision
			}
		}
	}
	b.t.Fatalf("missing revision for %q: status=%d body=%s", name, res.StatusCode, body)
	return ""
}

func TestStaleProfileRevisionCannotCallAnotherAgent(t *testing.T) {
	var calls atomic.Int32
	agent := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		io.WriteString(w, `{"ok":true}`)
	}))
	defer agent.Close()
	b := startGUI(t, "")
	b.authenticate()
	store := profile.Store{Path: b.config}
	original := profile.Profile{Name: "lab", URL: agent.URL, Token: "original-private-profile-token"}
	if err := store.Add(original); err != nil {
		t.Fatal(err)
	}
	old := b.revision("lab")
	if err := store.Remove("lab"); err != nil {
		t.Fatal(err)
	}
	original.Token = "replacement-private-profile-token"
	if err := store.Add(original); err != nil {
		t.Fatal(err)
	}
	fresh := b.revision("lab")
	if old == fresh {
		t.Fatal("revision did not change when only the secret changed")
	}
	for _, rev := range []string{"", old} {
		for _, req := range []struct{ route, payload string }{
			{"/local-api/call", fmt.Sprintf(`{"profile":"lab","revision":%q,"op":"ping"}`, rev)},
			{"/local-api/profile", fmt.Sprintf(`{"action":"remove","name":"lab","revision":%q}`, rev)},
		} {
			res, body := b.request("POST", req.route, req.payload, nil)
			if res.StatusCode != http.StatusConflict || !strings.Contains(body, `"code":"profile_changed"`) {
				t.Fatalf("stale revision accepted for %s: %d %s", req.route, res.StatusCode, body)
			}
		}
	}
	res, body := b.request("POST", "/local-api/call", fmt.Sprintf(`{"profile":"lab","revision":%q,"op":"ping"}`, fresh), nil)
	if res.StatusCode != http.StatusOK || calls.Load() != 1 {
		t.Fatalf("expected only the fresh revision to reach the Agent: %d calls=%d body=%s", res.StatusCode, calls.Load(), body)
	}
}

func TestBrowserHandoffKeepsTicketOutOfLauncherTarget(t *testing.T) {
	const ticket = "test-ticket-only-in-private-file"
	s := newConsole("127.0.0.1:17645", "", "")
	s.ticket = ticket
	entry := s.origin + entrancePrefix + ticket
	fileURL, cleanup, err := newBrowserHandoff(entry)
	if err != nil {
		t.Fatal(err)
	}
	defer cleanup()
	u, err := url.Parse(fileURL)
	if err != nil || u.Scheme != "file" || strings.Contains(fileURL, ticket) {
		t.Fatalf("launcher target is not a secret-free file URL: %q", fileURL)
	}
	path := u.Path
	if runtime.GOOS == "windows" {
		path = strings.TrimPrefix(path, "/")
	}
	path = filepath.FromSlash(path)
	data, err := os.ReadFile(path)
	if err != nil || !strings.Contains(string(data), "http://127.0.0.1:17645/_enter/"+ticket) {
		t.Fatalf("private file lacks browser entrance: %v", err)
	}
	if runtime.GOOS != "windows" {
		for name, want := range map[string]os.FileMode{path: 0600, filepath.Dir(path): 0700} {
			info, err := os.Stat(name)
			if err != nil || info.Mode().Perm() != want {
				t.Fatalf("handoff mode is not %04o: %v", want, err)
			}
		}
	}
	s.onRedeem = cleanup
	w := httptest.NewRecorder()
	s.ServeHTTP(w, httptest.NewRequest(http.MethodGet, entry, nil))
	if w.Code != http.StatusSeeOther {
		t.Fatalf("handoff entrance status = %d", w.Code)
	}
	if _, err := os.Stat(filepath.Dir(path)); !os.IsNotExist(err) {
		t.Fatalf("browser handoff was not removed on redemption: %v", err)
	}
	cleanup()
}

func TestBindRejectsAnythingButExactLoopback(t *testing.T) {
	for _, value := range []string{"localhost", "0.0.0.0", "127.0.0.2", "::1", "127.0.0.1:0", "127.0.0.1 "} {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		err := Run(ctx, "", "", []string{"--no-open", "--bind", value}, io.Discard, io.Discard)
		cancel()
		if err == nil || !strings.Contains(err.Error(), "127.0.0.1") {
			t.Errorf("--bind %q should explain exact bind restriction; got %v", value, err)
		}
	}
}

func TestGUIAddAndEditLANHTTPProfile(t *testing.T) {
	b := startGUI(t, "")
	b.authenticate()
	modify := func(data map[string]string, status int) publicProfile {
		t.Helper()
		raw, _ := json.Marshal(data)
		response, body := b.request("POST", "/local-api/profile", string(raw), nil)
		if response.StatusCode != status {
			t.Fatalf("status=%d want=%d body=%s", response.StatusCode, status, body)
		}
		if status != 200 {
			return publicProfile{}
		}
		var got profileList
		if json.Unmarshal([]byte(body), &got) != nil || len(got.Profiles) != 1 || strings.Contains(body, "fixture-token") {
			t.Fatalf("unexpected profile response: %s", body)
		}
		return got.Profiles[0]
	}
	original := modify(map[string]string{"action": "add", "name": "lan", "url": "http://agent.intranet", "token": "fixture-token"}, 200)
	if original.URL != "http://agent.intranet" || original.Pin != "" {
		t.Fatalf("unexpected profile: %+v", original)
	}
	fields := map[string]string{"action": "edit", "name": "lan", "url": "http://192.168.10.20:19091", "revision": original.Revision}
	modify(fields, 400)
	fields["token"] = "new-fixture-token"
	updated := modify(fields, 200)
	if updated.URL != fields["url"] || updated.Pin != "" || updated.Revision == original.Revision {
		t.Fatalf("unexpected edit: %+v", updated)
	}
	modify(fields, 409)
	s := profile.Store{Path: b.config}
	if stored, err := s.Get("lan"); err != nil || stored.Token != fields["token"] {
		t.Fatalf("replacement token not saved: %v", err)
	}
}
