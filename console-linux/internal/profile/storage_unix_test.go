//go:build unix

package profile

import (
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func TestPOSIXPrivateStorePermissions(t *testing.T) {
	xdg := t.TempDir()
	t.Setenv("XDG_CONFIG_HOME", xdg)
	if err := os.Chmod(xdg, 0o755); err != nil {
		t.Fatal(err)
	}
	s := Store{}
	if err := s.Add(sampleProfile("main")); err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(xdg, "file-manager-console")
	checkMode(t, xdg, 0o755)
	checkMode(t, dir, 0o700)
	checkMode(t, filepath.Join(dir, "profiles.json"), 0o600)
}

func TestPOSIXRelativeOverridePreservesCommonDirectories(t *testing.T) {
	base := t.TempDir()
	if err := os.Chmod(base, 0o755); err != nil {
		t.Fatal(err)
	}
	t.Chdir(base)
	if err := os.Mkdir("shared-config", 0o755); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{"profiles.json", "shared-config/profiles.json", "shared-config/private/nested/profiles.json"} {
		if err := (Store{Path: path}).Add(sampleProfile("main")); err != nil {
			t.Fatalf("relative override %q: %v", path, err)
		}
		checkMode(t, path, 0o600)
	}
	checkMode(t, ".", 0o755)
	checkMode(t, "shared-config", 0o755)
	checkMode(t, "shared-config/private", 0o700)
	checkMode(t, "shared-config/private/nested", 0o700)
}

func TestPOSIXRejectsUnsafeStoreWithoutChangingExistingPaths(t *testing.T) {
	for _, tt := range []struct {
		name                        string
		dirMode, fileMode           os.FileMode
		defaultPath, unsafeAncestor bool
	}{
		{"readable token file", 0o700, 0o644, false, false},
		{"writable token file", 0o700, 0o620, false, false},
		{"nonprivate default app dir", 0o755, 0o600, true, false},
		{"writable override parent", 0o777, 0o600, false, false},
		{"writable ancestor", 0o700, 0o600, false, true},
	} {
		t.Run(tt.name, func(t *testing.T) {
			xdg := t.TempDir()
			dir := filepath.Join(xdg, "file-manager-console")
			if err := os.Mkdir(dir, 0o700); err != nil {
				t.Fatal(err)
			}
			if err := os.Chmod(dir, tt.dirMode); err != nil {
				t.Fatal(err)
			}
			if tt.unsafeAncestor {
				if err := os.Chmod(xdg, 0o777); err != nil {
					t.Fatal(err)
				}
			}
			path := filepath.Join(dir, "profiles.json")
			if err := os.WriteFile(path, []byte("[]"), 0o600); err != nil {
				t.Fatal(err)
			}
			if err := os.Chmod(path, tt.fileMode); err != nil {
				t.Fatal(err)
			}
			s := Store{Path: path}
			if tt.defaultPath {
				t.Setenv("XDG_CONFIG_HOME", xdg)
				s.Path = ""
			}
			if _, err := s.List(); err == nil {
				t.Fatal("unsafe path was read")
			}
			if err := s.Add(sampleProfile("main")); err == nil {
				t.Fatal("unsafe path was written")
			}
			if got := fileContents(t, path); got != `[]` {
				t.Fatalf("original content was overwritten: %q", got)
			}
			checkMode(t, path, tt.fileMode)
			checkMode(t, dir, tt.dirMode)
			if tt.unsafeAncestor {
				checkMode(t, xdg, 0o777)
			}
		})
	}
}

func TestPOSIXRejectsHardLinkedConfig(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "target.json")
	s := Store{Path: filepath.Join(dir, "profiles.json")}
	if err := os.WriteFile(target, []byte("[]"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Link(target, s.Path); err != nil {
		t.Fatal(err)
	}
	if _, err := s.List(); err == nil {
		t.Fatal("hard-linked config was read")
	}
	if err := s.Add(sampleProfile("main")); err == nil {
		t.Fatal("hard-linked config was written")
	}
	a, err := os.Stat(target)
	if err != nil {
		t.Fatal(err)
	}
	b, err := os.Stat(s.Path)
	if err != nil || !os.SameFile(a, b) {
		t.Fatalf("original hard link changed: %v, %v", b, err)
	}
}

func TestPOSIXRejectsFIFO(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	if err := syscall.Mkfifo(s.Path, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := s.List(); err == nil {
		t.Fatal("FIFO was read")
	}
	if err := s.Add(sampleProfile("main")); err == nil {
		t.Fatal("FIFO was replaced")
	}
	if info, err := os.Lstat(s.Path); err != nil || info.Mode()&os.ModeNamedPipe == 0 {
		t.Fatalf("FIFO was not preserved: %v, %v", info, err)
	}
}

func TestPOSIXUpdatesUsingSameDirectoryAtomicReplacement(t *testing.T) {
	dir := t.TempDir()
	s := Store{Path: filepath.Join(dir, "profiles.json")}
	if err := s.Add(sampleProfile("main")); err != nil {
		t.Fatal(err)
	}
	old, err := os.Open(s.Path)
	if err != nil {
		t.Fatal(err)
	}
	defer old.Close()
	if err := s.SetPin("main", pinA); err != nil {
		t.Fatal(err)
	}
	a, err := old.Stat()
	if err != nil {
		t.Fatal(err)
	}
	b, err := os.Stat(s.Path)
	if err != nil || os.SameFile(a, b) {
		t.Fatalf("config was not atomically replaced: %v, %v", b, err)
	}
	entries, err := os.ReadDir(dir)
	if err != nil || len(entries) != 1 || entries[0].Name() != "profiles.json" {
		t.Fatalf("temporary files remain: %v, %v", entries, err)
	}
	checkMode(t, s.Path, 0o600)
}

func checkMode(t *testing.T, path string, want os.FileMode) {
	t.Helper()
	if info, err := os.Stat(path); err != nil {
		t.Fatal(err)
	} else if info.Mode().Perm() != want {
		t.Fatalf("%q mode = %o; want %o", path, info.Mode().Perm(), want)
	}
}
