//go:build unix

package cli

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestDefaultConfigurationRequiresPrivateDirectory(t *testing.T) {
	root := t.TempDir()
	t.Setenv("XDG_CONFIG_HOME", root)
	dir := filepath.Join(root, "file-manager-console")
	if err := os.Mkdir(dir, 0o750); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(dir, 0o750); err != nil {
		t.Fatal(err)
	}
	code, out, errOut := invoke([]string{"profile", "list", "--json"}, "")
	if code == 0 || out != "" || !strings.Contains(errOut, "0700") {
		t.Fatalf("default profile directory not protected: exit=%d out=%q err=%q", code, out, errOut)
	}
	// A deliberate override of a trusted, non-writable directory need not be 0700.
	mustRun(t, []string{"profile", "list", "--config", filepath.Join(dir, "profiles.json"), "--json"}, "")
}
