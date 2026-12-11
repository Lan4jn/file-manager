package profile

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

const (
	pinA = "AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA"
	pinB = "BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB:BB"
)

func TestDefaultPath(t *testing.T) {
	configHome, home := t.TempDir(), t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	for _, tt := range []struct{ xdg, base string }{
		{configHome, configHome},
		{"", filepath.Join(home, ".config")},
		{"relative-xdg", filepath.Join(home, ".config")},
	} {
		t.Setenv("XDG_CONFIG_HOME", tt.xdg)
		want := filepath.Join(tt.base, "file-manager-console", "profiles.json")
		got, err := DefaultPath()
		if err != nil || got != want {
			t.Fatalf("DefaultPath with XDG_CONFIG_HOME=%q: got %q, %v; want %q", tt.xdg, got, err, want)
		}
	}
}

func TestSaveInstalledReplacesProfileInPlace(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	first := Profile{Name: "install-node", URL: "https://old.test:19091", Token: "previous-test-token", Pin: pinA}
	other := sampleProfile("another-node")
	for _, p := range []Profile{first, other} {
		if err := s.SaveInstalled(p); err != nil {
			t.Fatal(err)
		}
	}
	replacement := Profile{Name: first.Name, URL: "http://127.0.0.1:19091", Token: "fresh-test-token"}
	if err := s.SaveInstalled(replacement); err != nil {
		t.Fatal(err)
	}
	got, err := s.List()
	if err != nil || len(got) != 2 || got[0] != replacement || got[1] != other {
		t.Fatal("installation should replace only the explicitly named profile with its new credentials and pin")
	}
}

func TestSaveInstalledForHonorsAbsenceAndFullSnapshot(t *testing.T) {
	path := filepath.Join(t.TempDir(), "profiles.json")
	gui, other := Store{Path: path}, Store{Path: path}
	first := Profile{Name: "remote", URL: "https://old.test", Token: "first-test-token", Pin: pinA}
	newInstall := Profile{Name: first.Name, URL: "https://new.test", Token: "install-test-token", Pin: pinB}
	if err := gui.SaveInstalledFor(first, nil); err != nil {
		t.Fatal(err)
	}
	if err := gui.SaveInstalledFor(newInstall, nil); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("absence guard accepted another writer's profile: %v", err)
	}
	otherVersion := first
	otherVersion.Token = "other-process-test-token"
	if err := other.SaveInstalled(otherVersion); err != nil {
		t.Fatal(err)
	}
	if err := gui.SaveInstalledFor(newInstall, &first); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("stale snapshot overwrote another writer's profile: %v", err)
	}
	if got, err := gui.Get(first.Name); err != nil || got != otherVersion {
		t.Fatal("failed CAS changed the current profile")
	}
	if err := gui.SaveInstalledFor(newInstall, &otherVersion); err != nil {
		t.Fatal(err)
	}
	if got, err := other.Get(first.Name); err != nil || got != newInstall {
		t.Fatal("matching snapshot did not persist the new credentials")
	}
}

func TestStoreLifecycle(t *testing.T) {
	xdg := t.TempDir()
	t.Setenv("XDG_CONFIG_HOME", xdg)
	s := Store{}
	if list, err := s.List(); err != nil || len(list) != 0 {
		t.Fatalf("initial List: %#v, %v", list, err)
	}
	if _, err := s.Get(""); !errors.Is(err, ErrNoProfiles) {
		t.Fatalf("Get on empty store: %v", err)
	}
	if entries, err := os.ReadDir(xdg); err != nil || len(entries) != 0 {
		t.Fatalf("reading a missing store should not create anything: %v, %v", entries, err)
	}

	first := Profile{Name: "主要连接", URL: "https://example.test", Token: "test-token"}
	second := sampleProfile("second")
	for _, p := range []Profile{first, second} {
		if err := s.Add(p); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.Add(first); !errors.Is(err, ErrDuplicate) {
		t.Fatalf("duplicate Add: %v", err)
	}
	if p, err := s.Get(""); err != nil || p != first {
		t.Fatalf("first profile: %#v, %v", p, err)
	}
	if p, err := s.Get("second"); err != nil || p != second {
		t.Fatalf("named profile: %#v, %v", p, err)
	}
	file := filepath.Join(xdg, "file-manager-console", "profiles.json")
	data := fileContents(t, file)
	for _, key := range []string{`"name"`, `"url"`, `"token"`, `"pin"`} {
		if !strings.Contains(data, key) {
			t.Errorf("missing lowercase JSON field %s", key)
		}
	}
	if err := s.Remove(first.Name); err != nil {
		t.Fatal(err)
	}
	if p, err := s.Get(""); err != nil || p != second {
		t.Fatalf("first profile after removal: %#v, %v", p, err)
	}
	if _, err := s.Get(first.Name); !errors.Is(err, ErrNotFound) {
		t.Fatalf("Get removed profile: %v", err)
	}
	if err := s.Remove(first.Name); !errors.Is(err, ErrNotFound) {
		t.Fatalf("Remove missing profile: %v", err)
	}
	if err := s.Remove(second.Name); err != nil {
		t.Fatal(err)
	}
	if data := strings.TrimSpace(fileContents(t, file)); data != `[]` {
		t.Fatalf("empty store should remain a JSON array, got %q", data)
	}
}

func TestStoreNormalizesURLAndPin(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	p := sampleProfile("main")
	p.URL = "https://example.test/"
	p.Pin = strings.ReplaceAll(strings.ToLower(pinA), ":", "")
	if err := s.Add(p); err != nil {
		t.Fatal(err)
	}
	data := fileContents(t, s.Path)
	if !strings.Contains(data, `"pin": "`+pinA+`"`) {
		t.Fatalf("stored pin is not in uppercase colon format: %q", data)
	}
	got, err := s.Get("main")
	if err != nil || got.URL != "https://example.test" || got.Pin != pinA {
		t.Fatalf("normalized profile: %#v, %v", got, err)
	}
}

func TestSetPinRequiresExplicitReset(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	if err := s.Add(sampleProfile("main")); err != nil {
		t.Fatal(err)
	}
	if err := s.SetPin("other", pinA); !errors.Is(err, ErrNotFound) {
		t.Fatalf("missing profile: %v", err)
	}
	if err := s.SetPin("main", "not-a-pin"); err == nil {
		t.Fatal("invalid pin accepted")
	}
	for _, pin := range []string{pinA, strings.ToUpper(pinA)} {
		if err := s.SetPin("main", pin); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.SetPin("main", pinB); !errors.Is(err, ErrPinAlreadySet) {
		t.Fatalf("replacing a pin without resetting it: %v", err)
	}
	if p, err := s.Get("main"); err != nil || p.Pin != pinA {
		t.Fatalf("old pin was not preserved: %#v, %v", p, err)
	}
	if err := s.SetPin("main", ""); err != nil {
		t.Fatal(err)
	}
	if p, err := s.Get("main"); err != nil || p.Pin != "" {
		t.Fatalf("pin was not reset: %#v, %v", p, err)
	}
	if err := s.SetPin("main", pinB); err != nil {
		t.Fatal(err)
	}
}

func TestSetPinForRejectsReplacedProfiles(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	old := sampleProfile("main")
	if err := s.Add(old); err != nil {
		t.Fatal(err)
	}
	if err := s.Remove(old.Name); err != nil {
		t.Fatal(err)
	}
	if err := s.SetPinFor(old, pinA); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("pin update with deleted profile: %v", err)
	}
	newProfile := old
	newProfile.URL = "https://replacement.test"
	if err := s.Add(newProfile); err != nil {
		t.Fatal(err)
	}
	if err := s.SetPinFor(old, pinA); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("pin update with stale URL: %v", err)
	}
	wrongToken := newProfile
	wrongToken.Token = "different-token"
	if err := s.SetPinFor(wrongToken, pinA); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("pin update with stale token: %v", err)
	}
	if err := s.SetPinFor(newProfile, pinB); err != nil {
		t.Fatalf("pin update with matching profile: %v", err)
	}
	if err := s.SetPinFor(newProfile, pinA); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("pin update with stale pin: %v", err)
	}
	if p, err := s.Get(newProfile.Name); err != nil || p.Pin != pinB {
		t.Fatalf("new profile pin was not preserved: %#v, %v", p, err)
	}
}

func TestRemoveForRejectsStaleProfile(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	old := sampleProfile("main")
	if err := s.RemoveFor(old); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("remove with absent profile: %v", err)
	}
	current := old
	current.Token = "replacement-token"
	if err := s.Add(current); err != nil {
		t.Fatal(err)
	}
	if err := s.RemoveFor(old); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("remove with stale token: %v", err)
	}
	if err := s.SetPin(current.Name, pinA); err != nil {
		t.Fatal(err)
	}
	if err := s.RemoveFor(current); !errors.Is(err, ErrProfileChanged) {
		t.Fatalf("remove with stale pin: %v", err)
	}
	current.Pin = pinA
	if p, err := s.Get(current.Name); err != nil || p != current {
		t.Fatalf("current profile was not preserved: %#v, %v", p, err)
	}
	if err := s.RemoveFor(current); err != nil {
		t.Fatalf("remove with current snapshot: %v", err)
	}
	if profiles, err := s.List(); err != nil || len(profiles) != 0 {
		t.Fatalf("matching profile was not removed: %d left, %v", len(profiles), err)
	}
}

func TestConcurrentUpdatesDoNotLoseProfiles(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	var wg sync.WaitGroup
	for _, name := range []string{"one", "two", "three", "four"} {
		wg.Go(func() {
			if err := s.Add(sampleProfile(name)); err != nil {
				t.Error(err)
			}
		})
	}
	wg.Wait()
	if list, err := s.List(); err != nil || len(list) != 4 {
		t.Fatalf("lost a concurrent update: got %d profiles, %v", len(list), err)
	}
}

func TestStoreRejectsUnsafeFieldsWithoutWriting(t *testing.T) {
	for _, tt := range []struct{ field, value string }{
		{"name", ""}, {"name", " "}, {"name", "x\r\ny"}, {"name", "x\x1b[2Jy"},
		{"name", "x\u202ey"}, {"name", "x\u2028y"}, {"name", "x\xffy"},
		{"token", ""}, {"token", "x y"}, {"token", "x\x7fy"}, {"token", "x\ny"}, {"token", "xéy"},
		{"url", "ftp://example.test"}, {"pin", "bad-pin"},
	} {
		t.Run(tt.field+"/"+tt.value, func(t *testing.T) {
			s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
			p := sampleProfile("main")
			switch tt.field {
			case "name":
				p.Name = tt.value
			case "token":
				p.Token = tt.value
			case "url":
				p.URL = tt.value
			case "pin":
				p.Pin = tt.value
			}
			if err := s.Add(p); err == nil {
				t.Fatal("invalid profile accepted")
			}
			if _, err := os.Lstat(s.Path); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("a config was written despite invalid input: %v", err)
			}
		})
	}
}

func TestDoesNotRewriteInvalidExistingConfig(t *testing.T) {
	for label, data := range map[string]string{
		"malformed":   `[{`,
		"unrelated":   `{"application":"another-program"}`,
		"null":        `null`,
		"null entry":  `[null]`,
		"unsafe name": `[{"name":"bad\u001b[2J","url":"https://example.test","token":"token","pin":""}]`,
		"duplicate":   `[{"name":"same","url":"https://example.test","token":"token"},{"name":"same","url":"https://example.test","token":"token"}]`,
	} {
		t.Run(label, func(t *testing.T) {
			s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
			if err := os.WriteFile(s.Path, []byte(data), 0o600); err != nil {
				t.Fatal(err)
			}
			if _, err := s.List(); err == nil {
				t.Fatal("invalid config was read")
			}
			if err := s.Add(sampleProfile("main")); err == nil {
				t.Fatal("invalid config was accepted on Add")
			}
			if got := fileContents(t, s.Path); got != data {
				t.Fatalf("existing config was overwritten: got %q, want %q", got, data)
			}
		})
	}
}

func TestStoreRejectsSymlinkFile(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "target.json")
	s := Store{Path: filepath.Join(dir, "profiles.json")}
	if err := os.WriteFile(target, []byte("[]"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("target.json", s.Path); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
	if _, err := s.List(); err == nil {
		t.Fatal("symlink accepted on read")
	}
	if err := s.Add(sampleProfile("main")); err == nil {
		t.Fatal("symlink accepted on write")
	}
	if got := fileContents(t, target); got != `[]` {
		t.Fatalf("symlink target changed: %q", got)
	}
	if info, err := os.Lstat(s.Path); err != nil || info.Mode()&os.ModeSymlink == 0 {
		t.Fatalf("original symlink was removed: %v, %v", info, err)
	}
	if err := os.Remove(target); err != nil {
		t.Fatal(err)
	}
	if _, err := s.List(); err == nil {
		t.Fatal("dangling symlink treated as absent config")
	}
	if err := s.Add(sampleProfile("main")); err == nil {
		t.Fatal("dangling symlink treated as absent config on Add")
	}
}

func TestStoreRejectsSymlinkAncestor(t *testing.T) {
	dir, target := t.TempDir(), t.TempDir()
	alias := filepath.Join(dir, "alias")
	if err := os.Symlink(target, alias); err != nil {
		t.Skipf("directory symlinks unavailable: %v", err)
	}
	s := Store{Path: filepath.Join(alias, "subdir", "profiles.json")}
	if _, err := s.List(); err == nil {
		t.Fatal("symlink ancestor accepted on read")
	}
	if err := s.Add(sampleProfile("main")); err == nil {
		t.Fatal("symlink ancestor accepted on write")
	}
	if _, err := os.Lstat(filepath.Join(target, "subdir")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("unexpected filesystem change via symlink: %v", err)
	}
}

func sampleProfile(name string) Profile {
	return Profile{Name: name, URL: "https://example.test", Token: "local-test-token"}
}

func fileContents(t *testing.T, path string) string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

func TestLANHTTPProfileRoundTrip(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	want := Profile{Name: "lan", URL: "http://agent.intranet", Token: "fixture-token"}
	input := want
	input.URL = "HTTP://Agent.Intranet:80/"
	if err := s.Add(input); err != nil {
		t.Fatal(err)
	}
	if got, err := s.Get("lan"); err != nil || got != want {
		t.Fatalf("unexpected profile or storage error: %v", err)
	}
}
