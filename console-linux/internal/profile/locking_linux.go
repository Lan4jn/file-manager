package profile

import (
	"fmt"
	"os"
	"syscall"
	"time"
)

// The open directory is stable across atomic config replacements, so all
// console processes using this directory can lock it without a sidecar file.
func lockConfigDir(root *os.Root, exclusive bool) (func(), error) {
	dir, err := root.Open(".")
	if err != nil {
		return nil, err
	}
	mode := syscall.LOCK_SH | syscall.LOCK_NB
	if exclusive {
		mode = syscall.LOCK_EX | syscall.LOCK_NB
	}
	// Another process with read access to an override directory can also
	// flock it. Bound the wait without giving up on ordinary short writes.
	deadline := time.Now().Add(2 * time.Second)
	for {
		err = syscall.Flock(int(dir.Fd()), mode)
		if err == nil {
			return func() { dir.Close() }, nil // close releases flock
		}
		if err != syscall.EWOULDBLOCK && err != syscall.EINTR {
			dir.Close()
			return nil, fmt.Errorf("lock configuration directory %q: %w", root.Name(), err)
		}
		remaining := time.Until(deadline)
		if remaining <= 0 {
			dir.Close()
			return nil, fmt.Errorf("configuration directory %q is busy: %w", root.Name(), syscall.EWOULDBLOCK)
		}
		time.Sleep(min(20*time.Millisecond, remaining))
	}
}
