package profile

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func TestWindowsRejectsJunctionAncestor(t *testing.T) {
	dir, target := t.TempDir(), t.TempDir()
	junction := filepath.Join(dir, "junction")
	if output, err := exec.Command("cmd.exe", "/d", "/c", "mklink", "/J", junction, target).CombinedOutput(); err != nil {
		t.Skipf("directory junctions unavailable: %v (%s)", err, output)
	}
	t.Cleanup(func() { _ = os.Remove(junction) })
	s := Store{Path: filepath.Join(junction, "profiles.json")}
	if _, err := s.List(); !errors.Is(err, ErrUnsafeConfig) {
		t.Fatalf("junction on read: %v", err)
	}
	if err := s.Add(sampleProfile("main")); !errors.Is(err, ErrUnsafeConfig) {
		t.Fatalf("junction on write: %v", err)
	}
	if _, err := os.Lstat(filepath.Join(target, "profiles.json")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("unexpected filesystem change via junction: %v", err)
	}
}
