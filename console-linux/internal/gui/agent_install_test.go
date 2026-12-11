package gui

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"file-manager/console-linux/internal/installer"
	"file-manager/console-linux/internal/profile"
)

const manualInstallInput = `{"mode":"data","url":"http://packages.lan/agent.jar","rootDir":"/srv/agent data","bind":"0.0.0.0","port":19092,"endpointHost":"data-node.lan"}`

type fakeAgentInstaller func(context.Context, installer.Options, func(string)) (installer.Result, error)

func (f fakeAgentInstaller) Install(ctx context.Context, opts installer.Options, log func(string)) (installer.Result, error) {
	return f(ctx, opts, log)
}

func installBrowser(t *testing.T) (*console, *browser) {
	t.Helper()
	ts := httptest.NewUnstartedServer(nil)
	config := filepath.Join(t.TempDir(), "profiles.json")
	s := newConsole(ts.Listener.Addr().String(), config, "")
	ts.Config.Handler = s
	ts.Start()
	t.Cleanup(ts.Close)
	b := &browser{t: t, client: ts.Client(), origin: ts.URL, entry: ts.URL + entrancePrefix + s.ticket, config: config}
	b.client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	b.authenticate()
	return s, b
}

func TestAgentInstallResponseOmitsCredentials(t *testing.T) {
	for _, fails := range []bool{false, true} {
		t.Run(fmt.Sprint("install failure ", fails), func(t *testing.T) {
			s, b := installBrowser(t)
			const admin, data = "never-in-browser-admin-token-actual-value", "never-in-browser-data-token-actual-value"
			s.installer = fakeAgentInstaller(func(_ context.Context, opts installer.Options, log func(string)) (installer.Result, error) {
				if opts.SSH != "operator@node.lan" || opts.Mode != "control" || opts.URL != "http://packages.lan/agent.jar" || opts.SSHBin != "" || opts.SCPBin != "" {
					t.Errorf("incorrect installer options: %+v", opts)
				}
				log("通过 SCP 上传内嵌安装脚本")
				log(`{"adminToken":"` + admin + `","dataToken":"` + data + `"}`)
				if fails {
					return installer.Result{}, errors.New("SSH dumped " + admin + " " + data)
				}
				return installer.Result{
					OK: true, Mode: "control", Endpoint: "https://node.lan:19091", AdminToken: admin,
					CertSHA256: strings.Repeat("1", 64), TLSEnabled: true,
				}, nil
			})
			input := `{"ssh":"operator@node.lan","mode":"control","url":"http://packages.lan/agent.jar","autoRegister":true,"profileName":"new-agent"}`
			res, body := b.request(http.MethodPost, "/local-api/agent-install", input, nil)
			var reply struct {
				Installed    bool
				Endpoint     string
				Registration struct{ Status string }
			}
			if res.StatusCode != http.StatusOK || json.Unmarshal([]byte(body), &reply) != nil || reply.Installed == fails || !strings.Contains(body, "通过 SCP 上传内嵌安装脚本") {
				t.Fatalf("installation response: %d %s", res.StatusCode, body)
			}
			for _, secret := range []string{admin, data, `adminToken`, `dataToken`, b.cookie.Value, b.proof, b.csrf} {
				if strings.Contains(body, secret) {
					t.Fatal("installation response disclosed a credential")
				}
			}
			if fails {
				if reply.Registration.Status != "skipped" || reply.Endpoint != "" {
					t.Fatalf("installation failure confused with registration failure: %s", body)
				}
				return
			}
			p, err := s.store.Get("new-agent")
			if reply.Registration.Status != "succeeded" || reply.Endpoint != "https://node.lan:19091" || err != nil || p.Token != admin || p.Pin != strings.Repeat("11:", 31)+"11" {
				t.Fatalf("local control profile wasn't saved with credentials (registration %q, result %q, read error: %v)", reply.Registration.Status, reply.Endpoint, err)
			}
			res, profiles := b.request(http.MethodGet, "/local-api/profiles", "", nil)
			if res.StatusCode != http.StatusOK || !strings.Contains(profiles, `"name":"new-agent"`) || strings.Contains(profiles, admin) {
				t.Fatal("profile list didn't include the new profile safely")
			}
		})
	}
}

func TestAgentControlInstallRequiresExplicitNameAndConfirmedRevision(t *testing.T) {
	s, b := installBrowser(t)
	const oldToken = "existing-control-token-do-not-overwrite"
	const newToken = "new-control-token-on-confirmed-overwrite"
	old := profile.Profile{Name: "existing", URL: "http://existing.lan:19091", Token: oldToken}
	if err := s.store.Add(old); err != nil {
		t.Fatal(err)
	}
	var installs atomic.Int32
	s.installer = fakeAgentInstaller(func(context.Context, installer.Options, func(string)) (installer.Result, error) {
		installs.Add(1)
		return installer.Result{OK: true, Mode: "control", Endpoint: "http://new.lan:19091", AdminToken: newToken}, nil
	})
	const draft = `{"ssh":"operator@node.lan","mode":"control","url":"http://packages.lan/agent.jar","autoRegister":true`
	for _, tc := range []struct {
		fields string
		want   int
	}{
		{"", http.StatusBadRequest},
		{`,"profileName":"existing"`, http.StatusConflict},
		{`,"profileName":"existing","replaceRevision":"stale"`, http.StatusConflict},
	} {
		res, body := b.request(http.MethodPost, "/local-api/agent-install", draft+tc.fields+"}", nil)
		if res.StatusCode != tc.want || installs.Load() != 0 {
			t.Fatalf("unconfirmed profile install: status=%d body=%s installs=%d", res.StatusCode, body, installs.Load())
		}
	}
	res, body := b.request(http.MethodPost, "/local-api/agent-install", draft+fmt.Sprintf(`,"profileName":"existing","replaceRevision":%q}`, s.profileRevision(old)), nil)
	updated, err := s.store.Get(old.Name)
	if res.StatusCode != http.StatusOK || !strings.Contains(body, `"status":"succeeded"`) || installs.Load() != 1 || err != nil || updated.URL != "http://new.lan:19091" || updated.Token != newToken {
		t.Fatalf("confirmed update did not succeed: status=%d body=%s installs=%d err=%v", res.StatusCode, body, installs.Load(), err)
	}
}

func TestAgentControlInstallDoesNotOverwriteProfileCreatedDuringSSH(t *testing.T) {
	s, b := installBrowser(t)
	s.installer = fakeAgentInstaller(func(context.Context, installer.Options, func(string)) (installer.Result, error) {
		if err := s.store.Add(profile.Profile{Name: "concurrent", URL: "http://existing.lan:19091", Token: "keep-existing-token"}); err != nil {
			return installer.Result{}, err
		}
		return installer.Result{OK: true, Mode: "control", Endpoint: "http://new.lan:19091", AdminToken: "new-control-token-that-shall-not-replace"}, nil
	})
	input := `{"ssh":"operator@node.lan","mode":"control","url":"http://packages.lan/agent.jar","autoRegister":true,"profileName":"concurrent"}`
	res, body := b.request(http.MethodPost, "/local-api/agent-install", input, nil)
	saved, err := s.store.Get("concurrent")
	if res.StatusCode != http.StatusOK || !strings.Contains(body, `"installed":true`) || !strings.Contains(body, `"status":"failed"`) || err != nil || saved.URL != "http://existing.lan:19091" {
		t.Fatalf("profile created during SSH must be preserved: status=%d body=%s err=%v", res.StatusCode, body, err)
	}
}

func TestAgentControlInstallDoesNotReuseConfirmationAfterProfileIsEdited(t *testing.T) {
	s, b := installBrowser(t)
	old := profile.Profile{Name: "existing", URL: "http://existing.lan:19091", Token: "existing-control-token"}
	if err := s.store.Add(old); err != nil {
		t.Fatal(err)
	}
	const editedURL = "http://edited.lan:19091"
	s.installer = fakeAgentInstaller(func(context.Context, installer.Options, func(string)) (installer.Result, error) {
		if err := s.store.EditFor(old, editedURL, "edited-control-token"); err != nil {
			return installer.Result{}, err
		}
		return installer.Result{OK: true, Mode: "control", Endpoint: "http://new.lan:19091", AdminToken: "new-control-token-that-shall-not-replace"}, nil
	})
	input := fmt.Sprintf(`{"ssh":"operator@node.lan","mode":"control","url":"http://packages.lan/agent.jar","autoRegister":true,"profileName":"existing","replaceRevision":%q}`, s.profileRevision(old))
	res, body := b.request(http.MethodPost, "/local-api/agent-install", input, nil)
	saved, err := s.store.Get("existing")
	if res.StatusCode != http.StatusOK || !strings.Contains(body, `"installed":true`) || !strings.Contains(body, `"status":"failed"`) || err != nil || saved.URL != editedURL {
		t.Fatalf("confirmed profile edited during SSH must be preserved: status=%d body=%s err=%v", res.StatusCode, body, err)
	}
}

func TestAgentInstallDoesNotPublishCredentialEmbeddedInEndpoint(t *testing.T) {
	s, b := installBrowser(t)
	const token = "actual-credential-that-must-never-display"
	s.installer = fakeAgentInstaller(func(context.Context, installer.Options, func(string)) (installer.Result, error) {
		return installer.Result{OK: true, Mode: "control", Endpoint: "https://" + strings.ToUpper(token) + ".lan:19091", AdminToken: token, CertSHA256: strings.Repeat("1", 64), TLSEnabled: true}, nil
	})
	input := `{"ssh":"operator@node.lan","mode":"control","url":"http://packages.lan/agent.jar","autoRegister":true,"profileName":"unsafe"}`
	res, body := b.request(http.MethodPost, "/local-api/agent-install", input, nil)
	if res.StatusCode != http.StatusOK || !strings.Contains(body, `"installed":true`) || !strings.Contains(body, `"status":"failed"`) || strings.Contains(strings.ToLower(body), token) {
		t.Fatalf("unsafe endpoint should be withheld and not registered (status=%d)", res.StatusCode)
	}
	_, profiles := b.request(http.MethodGet, "/local-api/profiles", "", nil)
	if strings.Contains(profiles, `"name":"unsafe"`) || strings.Contains(strings.ToLower(profiles), token) {
		t.Fatal("unsafe endpoint reached the public profile list")
	}
}

func TestAgentDataInstallRegistersAgainstStartingProfileSnapshot(t *testing.T) {
	s, b := installBrowser(t)
	const mainToken, agentToken = "old-main-token-not-in-browser", "new-data-token-not-in-browser-actual-value"
	var creates, onlineChecks atomic.Int32
	main := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+mainToken {
			t.Error("registration did not use the starting profile token")
		}
		switch r.URL.Path {
		case "/agent/api/info":
			onlineChecks.Add(1)
			fmt.Fprint(w, `{"mainServerOnline":true}`)
		case "/agent/api/ping":
			fmt.Fprint(w, `{"ok":true}`)
		case "/agent/api/datasources":
			var write struct {
				Name   string
				Type   string
				Config struct{ DataToken string }
			}
			if r.Method != http.MethodPost || json.NewDecoder(r.Body).Decode(&write) != nil || write.Name != "storage" || write.Type != "REMOTE_AGENT" || write.Config.DataToken != agentToken {
				t.Error("data Agent was not registered as a remote datasource with its data token")
			}
			creates.Add(1)
			fmt.Fprint(w, `{"id":"registered-storage"}`)
		case "/agent/api/datasources/test":
			http.Error(w, mainToken, http.StatusBadGateway)
		default:
			t.Errorf("unexpected registration call: %s %s", r.Method, r.URL.Path)
			http.NotFound(w, r)
		}
	}))
	defer main.Close()
	p := profile.Profile{Name: "main", URL: main.URL, Token: mainToken}
	if err := s.store.Add(p); err != nil {
		t.Fatal(err)
	}
	s.installer = fakeAgentInstaller(func(_ context.Context, _ installer.Options, _ func(string)) (installer.Result, error) {
		if onlineChecks.Load() != 1 {
			t.Error("current main node was not verified online before SSH installation")
		}
		// The profile changes during the SSH operation; registration must still
		// use the exact URL and credentials resolved at request start.
		if err := s.store.EditFor(p, "http://127.0.0.1:1", "replacement-main-token"); err != nil {
			return installer.Result{}, err
		}
		return installer.Result{OK: true, Mode: "data", Endpoint: "https://node.lan:19091", DataToken: agentToken, CertSHA256: strings.Repeat("1", 64), TLSEnabled: true}, nil
	})
	input := fmt.Sprintf(`{"ssh":"operator@node.lan","mode":"data","url":"http://packages.lan/agent.jar","autoRegister":true,"profile":"main","revision":%q,"datasourceName":"storage"}`, s.profileRevision(p))
	res, body := b.request(http.MethodPost, "/local-api/agent-install", input, nil)
	if res.StatusCode != http.StatusOK || !strings.Contains(body, `"installed":true`) || !strings.Contains(body, `"status":"partial"`) || creates.Load() != 1 {
		t.Fatalf("expected successful install and partial registration on starting main node: %d %s (created %d)", res.StatusCode, body, creates.Load())
	}
	if strings.Contains(body, mainToken) || strings.Contains(body, agentToken) {
		t.Fatal("registration leaked an authentication token")
	}
}

func TestAgentInstallAPIAuthorization(t *testing.T) {
	b := startGUI(t, "")
	paths := []string{"/local-api/agent-install", "/local-api/agent-install-cmd"}
	for _, path := range paths {
		res, body := b.request(http.MethodPost, path, manualInstallInput, nil)
		if res.StatusCode != http.StatusUnauthorized {
			t.Fatalf("%s without credentials: %d %s", path, res.StatusCode, body)
		}
	}
	b.authenticate()
	for _, path := range paths {
		for _, tc := range []struct {
			name string
			edit func(*http.Request)
			want int
		}{
			{"cookie", func(r *http.Request) { r.Header.Del("Cookie") }, http.StatusUnauthorized},
			{"proof", func(r *http.Request) { r.Header.Del("X-FMCTL-Session") }, http.StatusUnauthorized},
			{"CSRF", func(r *http.Request) { r.Header.Del("X-FMCTL-CSRF") }, http.StatusForbidden},
			{"missing Origin", func(r *http.Request) { r.Header.Del("Origin") }, http.StatusForbidden},
			{"incorrect Origin", func(r *http.Request) { r.Header.Set("Origin", "http://127.0.0.1:1") }, http.StatusForbidden},
		} {
			res, body := b.request(http.MethodPost, path, manualInstallInput, tc.edit)
			if res.StatusCode != tc.want {
				t.Errorf("%s without correct %s: %d %s", path, tc.name, res.StatusCode, body)
			}
		}
		res, body := b.request(http.MethodGet, path, "", nil)
		if res.StatusCode != http.StatusMethodNotAllowed || res.Header.Get("Allow") != http.MethodPost {
			t.Errorf("GET %s should be POST-only: %d %s", path, res.StatusCode, body)
		}
	}
}

func TestAgentInstallManualCommand(t *testing.T) {
	b := startGUI(t, "")
	b.authenticate()
	res, body := b.request(http.MethodPost, "/local-api/agent-install-cmd", manualInstallInput, nil)
	var reply struct{ Command string }
	if res.StatusCode != http.StatusOK || json.Unmarshal([]byte(body), &reply) != nil {
		t.Fatalf("manual command: %d %s", res.StatusCode, body)
	}
	for _, want := range []string{"--mode", "data", "http://packages.lan/agent.jar", "/srv/agent data", "19092", "data-node.lan"} {
		if !strings.Contains(reply.Command, want) {
			t.Errorf("command does not contain %q: %s", want, reply.Command)
		}
	}
	for _, secret := range []string{b.cookie.Value, b.csrf, b.proof} {
		if strings.Contains(reply.Command, secret) {
			t.Error("manual command includes a console secret")
		}
	}
}

func TestAgentInstallStrictInput(t *testing.T) {
	b := startGUI(t, "")
	b.authenticate()
	for _, path := range []string{"/local-api/agent-install", "/local-api/agent-install-cmd"} {
		for _, body := range []string{
			`{"SSHBin":"/tmp/bin"}`, `{"scpBin":"/tmp/bin"}`, `{"scriptURL":"http://lan/install.sh"}`,
			`{"AdminToken":"secret"}`, `{} {}`, `null`,
			`{"mode":"control","ssh":"operator@node.lan","url":"https://packages.lan/agent.jar?token=secret"}`,
		} {
			res, response := b.request(http.MethodPost, path, body, nil)
			if res.StatusCode != http.StatusBadRequest || strings.Contains(response, "secret") {
				t.Errorf("%s accepted invalid input or reflected a secret: status=%d response=%s", path, res.StatusCode, response)
			}
		}
	}
}
