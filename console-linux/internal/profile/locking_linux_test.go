package profile

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"
)

func TestLinuxConfigLockReturnsBusy(t *testing.T) {
	dir, err := os.Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer dir.Close()
	if err := syscall.Flock(int(dir.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		t.Fatal(err)
	}
	s := Store{Path: filepath.Join(dir.Name(), "profiles.json")}
	result := make(chan error, 1)
	go func() { result <- s.Add(sampleProfile("main")) }()
	select {
	case err := <-result:
		if !errors.Is(err, syscall.EWOULDBLOCK) || !strings.Contains(err.Error(), "busy") {
			t.Fatalf("contended profile lock should return a busy error: %v", err)
		}
	case <-time.After(5 * time.Second):
		dir.Close() // unblock the writer if the bounded wait regresses
		<-result
		t.Fatal("profile operation remained blocked waiting for the directory lock")
	}
	if _, err := os.Lstat(s.Path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("profile should not be written while the directory is locked: %v", err)
	}
}

func TestLinuxConcurrentProcessesKeepAllUpdates(t *testing.T) {
	const childPath = "TEST_PROFILE_SUBPROCESS_PATH"
	const childName = "TEST_PROFILE_SUBPROCESS_NAME"
	if path := os.Getenv(childPath); path != "" {
		if err := (Store{Path: path}).Add(sampleProfile(os.Getenv(childName))); err != nil {
			t.Fatal(err)
		}
		return
	}

	s := Store{Path: filepath.Join(t.TempDir(), "profiles.json")}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	const writers = 8
	var wg sync.WaitGroup
	for n := range writers {
		wg.Go(func() {
			cmd := exec.Command(exe, "-test.run=^TestLinuxConcurrentProcessesKeepAllUpdates$")
			cmd.Env = append(cmd.Environ(), childPath+"="+s.Path, childName+"=profile-"+strconv.Itoa(n))
			if output, err := cmd.CombinedOutput(); err != nil {
				t.Errorf("profile writer %d: %v\n%s", n, err, output)
			}
		})
	}
	wg.Wait()
	if profiles, err := s.List(); err != nil || len(profiles) != writers {
		t.Fatalf("lost cross-process update: got %d profiles, %v", len(profiles), err)
	}
}
