package installer

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"file-manager/console-linux/internal/profile"
)

func TestRegisterControlSavesExistingProfileFormatAndPin(t *testing.T) {
	store := profile.Store{Path: filepath.Join(t.TempDir(), "private", "profiles.json")}
	result := Result{Mode: ModeControl, Endpoint: "https://127.0.0.1:19091", AdminToken: adminSecret, CertSHA256: strings.Repeat("a1", 32), TLSEnabled: true}
	registered, err := Register(t.Context(), result, RegistrationOptions{Config: store.Path, ProfileName: "remote-control"})
	if err != nil {
		t.Fatal(err)
	}
	p, err := store.Get("remote-control")
	if err != nil {
		t.Fatal(err)
	}
	if registered.ProfileName != p.Name || p.URL != "https://127.0.0.1:19091" || p.Token != adminSecret || p.Pin != strings.Repeat("A1:", 31)+"A1" {
		t.Fatal("control credentials were not persisted via profile.Store")
	}
	result.Endpoint = "https://127.0.0.1:29091"
	result.AdminToken = dataSecret
	result.CertSHA256 = strings.Repeat("b2", 32)
	if _, err := Register(t.Context(), result, RegistrationOptions{Config: store.Path, ProfileName: "remote-control"}); err != nil {
		t.Fatalf("explicit control profile could not be updated: %v", err)
	}
	if got, err := store.Get("remote-control"); err != nil || got.URL != result.Endpoint || got.Token != dataSecret || got.Pin != strings.Repeat("B2:", 31)+"B2" {
		t.Fatal("existing profile was not atomically updated with the new credentials")
	}
}

func TestRegisterControlCASRejectsAnInterveningProfile(t *testing.T) {
	store := profile.Store{Path: filepath.Join(t.TempDir(), "private", "profiles.json")}
	p := profile.Profile{Name: "control", URL: "http://127.0.0.1:9010", Token: adminSecret}
	if err := store.Add(p); err != nil {
		t.Fatal(err)
	}
	r := Result{Mode: ModeControl, Endpoint: "http://127.0.0.1:19091", AdminToken: dataSecret}
	for _, expected := range []*ProfileExpectation{{}, {Profile: &profile.Profile{Name: p.Name, URL: p.URL, Token: "previous-token"}}} {
		o := RegistrationOptions{Config: store.Path, ProfileName: p.Name, ExpectedControl: expected}
		if _, err := Register(t.Context(), r, o); !errors.Is(err, profile.ErrProfileChanged) {
			t.Fatalf("expected control profile conflict: %v", err)
		}
	}
	if got, err := store.Get(p.Name); err != nil || got != p {
		t.Fatal("control backfill overwrote an intervening profile")
	}
}

func TestRegisterDataCreatesViaNamedProfileAndProbesNewID(t *testing.T) {
	for _, variant := range []struct {
		name              string
		snapshot, healthy bool
	}{{"stored", false, true}, {"snapshot", true, true}, {"not healthy", true, false}} {
		t.Run(variant.name, func(t *testing.T) {
			const mainToken = "main-token-cccccccccccccccccccccccc"
			const newID = "remote-agent-123"
			pin := strings.Repeat("A1:", 31) + "A1"
			calls := 0
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls++
				if r.Method != http.MethodPost || r.Header.Get("Authorization") != "Bearer "+mainToken {
					t.Error("did not use saved main node credentials or POST")
				}
				var body map[string]any
				if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
					t.Error(err)
				}
				switch calls {
				case 1:
					if r.URL.Path != "/agent/api/datasources" || body["name"] != "Remote storage" || body["type"] != "REMOTE_AGENT" || body["enabled"] != true || body["readOnly"] != false || body["defaultSource"] != false {
						t.Errorf("invalid datasource create request at %s", r.URL.Path)
					}
					cfg, ok := body["config"].(map[string]any)
					if !ok || cfg["endpoint"] != "https://new-agent.test:19091" || cfg["dataToken"] != dataSecret || cfg["certSha256"] != pin {
						t.Error("invalid remote-agent payload")
					}
					fmt.Fprintf(w, `{"id":%q}`, newID)
				case 2:
					if r.URL.Path != "/agent/api/datasources/test" || len(body) != 1 || body["id"] != newID {
						t.Errorf("probe must use only the new ID at %s", r.URL.Path)
					}
					fmt.Fprintf(w, `{"healthy":%t,"providerType":"remote-agent","message":%q}`, variant.healthy, dataSecret)
				default:
					t.Error("unexpected API call")
				}
			}))
			defer server.Close()
			store := profile.Store{Path: filepath.Join(t.TempDir(), "private", "profiles.json")}
			if err := store.Add(profile.Profile{Name: "first", URL: "http://not-used.test", Token: "another"}); err != nil {
				t.Fatal(err)
			}
			p := profile.Profile{Name: "main", URL: server.URL, Token: mainToken}
			ro := RegistrationOptions{Config: store.Path, Profile: "main", DatasourceName: "Remote storage"}
			if variant.snapshot {
				ro.Target = &p
			} else if err := store.Add(p); err != nil {
				t.Fatal(err)
			}
			got, err := Register(t.Context(), Result{Mode: ModeData, Endpoint: "https://new-agent.test:19091", DataToken: dataSecret, AdminToken: adminSecret, CertSHA256: strings.Repeat("a1", 32), TLSEnabled: true}, ro)
			if (err == nil) != variant.healthy || err != nil && strings.Contains(err.Error(), dataSecret) || got.DatasourceID != newID || calls != 2 {
				t.Fatalf("registration/probe not reported: calls=%d, err=%v", calls, err)
			}
		})
	}
}
