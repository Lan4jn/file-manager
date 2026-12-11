//go:build unix

package profile

import (
	"os"
	"syscall"
)

const readConfigFlags = syscall.O_NONBLOCK

func checkDirPermissions(path string, info os.FileInfo, leaf, private bool) error {
	mode := info.Mode()
	uid := os.Geteuid()
	owner := int(info.Sys().(*syscall.Stat_t).Uid)
	if owner != uid && (leaf || owner != 0) {
		return unsafe(path, "directory must be owned by the current user (or root for ancestors)")
	}
	if private {
		if mode&(os.ModePerm|os.ModeSetuid|os.ModeSetgid|os.ModeSticky) != 0o700 {
			return unsafe(path, "private configuration directory must have mode 0700")
		}
		return nil
	}
	// Trusted sticky ancestors such as /tmp cannot have an entry owned
	// by another user removed by an unprivileged caller. Still validate
	// the owner and permissions of each child before descending.
	if mode.Perm()&0o022 != 0 && (leaf || mode&os.ModeSticky == 0) {
		return unsafe(path, "directory cannot be writable by group or other users")
	}
	return nil
}

func checkFilePermissions(path string, info os.FileInfo) error {
	stat := info.Sys().(*syscall.Stat_t)
	if int(stat.Uid) != os.Geteuid() || info.Mode() != 0o600 {
		return unsafe(path, "configuration file must be owned by the current user and have mode 0600")
	}
	if stat.Nlink != 1 {
		return unsafe(path, "configuration file must not be hard linked")
	}
	return nil
}

func setFilePermissions(f *os.File) error { return f.Chmod(0o600) }
