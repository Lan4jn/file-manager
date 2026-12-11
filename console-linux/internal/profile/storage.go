package profile

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sync"
	"unicode/utf8"
)

const maxConfigSize = 4 << 20

// Serialize read-modify-write operations across Store values in this process.
var storeMu sync.Mutex

func (s Store) withConfig(create bool, update func([]Profile) ([]Profile, error)) ([]Profile, error) {
	storeMu.Lock()
	defer storeMu.Unlock()
	path := s.Path
	if path == "" {
		var err error
		path, err = DefaultPath()
		if err != nil {
			return nil, err
		}
	}
	path, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	dir, name := filepath.Split(path)
	dir = filepath.Clean(dir)
	if name == "" {
		return nil, unsafe(path, "expected a configuration file")
	}
	root, err := openConfigDir(dir, create, true, s.Path == "")
	if errors.Is(err, os.ErrNotExist) && !create {
		profiles := []Profile{}
		if update != nil {
			return update(profiles)
		}
		return profiles, nil
	}
	if err != nil {
		return nil, err
	}
	defer root.Close()

	unlock, err := lockConfigDir(root, update != nil)
	if err != nil {
		return nil, err
	}
	defer unlock()
	profiles, before, err := readConfig(root, name)
	if err != nil || update == nil {
		return profiles, err
	}
	profiles, err = update(profiles)
	if err != nil || profiles == nil {
		return profiles, err
	}
	return profiles, saveConfig(root, name, profiles, before)
}

// Descend using directory handles; never traverse a symlink or chmod an
// existing directory. An existing override parent needn't be private, but
// neither it nor an untrusted ancestor can be allowed to replace its entries.
func openConfigDir(path string, create, leaf, private bool) (*os.Root, error) {
	parent, name := filepath.Dir(path), filepath.Base(path)
	if parent == path {
		root, err := os.OpenRoot(path)
		if err != nil {
			return nil, err
		}
		if err := checkOpenedDir(root, nil, leaf, private); err != nil {
			root.Close()
			return nil, err
		}
		return root, nil
	}

	parentRoot, err := openConfigDir(parent, create, false, false)
	if err != nil {
		return nil, err
	}
	defer parentRoot.Close()
	info, err := parentRoot.Lstat(name)
	if errors.Is(err, os.ErrNotExist) && create {
		mkdirErr := parentRoot.Mkdir(name, 0o700)
		if mkdirErr != nil && !errors.Is(mkdirErr, os.ErrExist) {
			return nil, mkdirErr
		}
		private = private || mkdirErr == nil
		info, err = parentRoot.Lstat(name)
	}
	if err != nil {
		return nil, err
	}
	if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return nil, unsafe(path, "expected a real directory (not a symlink)")
	}
	if err := checkDirPermissions(path, info, leaf, private); err != nil {
		return nil, err
	}
	root, err := parentRoot.OpenRoot(name)
	if err != nil {
		return nil, err
	}
	if err := checkOpenedDir(root, info, leaf, private); err != nil {
		root.Close()
		return nil, err
	}
	return root, nil
}

func checkOpenedDir(root *os.Root, expected os.FileInfo, leaf, private bool) error {
	info, err := root.Lstat(".")
	if err != nil {
		return err
	}
	if expected != nil && !os.SameFile(expected, info) {
		return unsafe(root.Name(), "directory changed while opening it")
	}
	return checkDirPermissions(root.Name(), info, leaf, private)
}

func readConfig(root *os.Root, name string) ([]Profile, os.FileInfo, error) {
	path := filepath.Join(root.Name(), name)
	before, err := root.Lstat(name)
	if errors.Is(err, os.ErrNotExist) {
		return []Profile{}, nil, nil
	}
	if err != nil {
		return nil, nil, err
	}
	if err := checkConfigFile(path, before); err != nil {
		return nil, nil, err
	}
	f, err := root.OpenFile(name, os.O_RDONLY|readConfigFlags, 0)
	if err != nil {
		return nil, nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, nil, err
	}
	if !os.SameFile(before, info) {
		return nil, nil, unsafe(path, "file changed while opening it")
	}
	if err := checkConfigFile(path, info); err != nil {
		return nil, nil, err
	}
	data, err := io.ReadAll(io.LimitReader(f, maxConfigSize+1))
	if err != nil {
		return nil, nil, err
	}
	if len(data) > maxConfigSize {
		return nil, nil, fmt.Errorf("profile configuration %q is too large (limit %d bytes)", path, maxConfigSize)
	}
	var profiles []Profile
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if !utf8.Valid(data) || dec.Decode(&profiles) != nil || profiles == nil || !errors.Is(dec.Decode(new(json.RawMessage)), io.EOF) {
		// Do not include JSON values in errors: the file contains credentials.
		return nil, nil, fmt.Errorf("invalid profile configuration %q: expected a JSON array of profiles", path)
	}
	seen := make(map[string]struct{}, len(profiles))
	for i, p := range profiles {
		normalized, err := normalize(p)
		if err != nil {
			return nil, nil, fmt.Errorf("profile configuration %q, entry %d: %w", path, i+1, err)
		}
		if _, exists := seen[normalized.Name]; exists {
			return nil, nil, fmt.Errorf("profile configuration %q, entry %d: %w", path, i+1, ErrDuplicate)
		}
		seen[normalized.Name] = struct{}{}
		profiles[i] = normalized
	}
	return profiles, info, nil
}

func checkConfigFile(path string, info os.FileInfo) error {
	if !info.Mode().IsRegular() {
		return unsafe(path, "expected a regular file (not a symlink)")
	}
	return checkFilePermissions(path, info)
}

func saveConfig(root *os.Root, name string, profiles []Profile, before os.FileInfo) error {
	data, err := json.MarshalIndent(profiles, "", "  ")
	if err != nil {
		return err
	}
	if len(data)+1 > maxConfigSize {
		return fmt.Errorf("profile configuration exceeds %d bytes", maxConfigSize)
	}
	tempName := ".profiles-" + rand.Text() + ".tmp"
	f, err := root.OpenFile(tempName, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	defer root.Remove(tempName)
	defer f.Close()
	if err := setFilePermissions(f); err != nil {
		return err
	}
	if _, err := f.Write(append(data, '\n')); err != nil {
		return err
	}
	if err := f.Sync(); err != nil {
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}

	// Do not replace a new, swapped, or newly unsafe file encountered since
	// reading the old configuration.
	path := filepath.Join(root.Name(), name)
	current, err := root.Lstat(name)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if current != nil {
		if err := checkConfigFile(path, current); err != nil {
			return err
		}
		if before == nil || !os.SameFile(before, current) || before.Size() != current.Size() || !before.ModTime().Equal(current.ModTime()) {
			return unsafe(path, "file changed before saving it")
		}
	} else if before != nil {
		return unsafe(path, "file disappeared before saving it")
	}
	return root.Rename(tempName, name)
}

func unsafe(path, reason string) error {
	return fmt.Errorf("%w %q: %s", ErrUnsafeConfig, path, reason)
}
