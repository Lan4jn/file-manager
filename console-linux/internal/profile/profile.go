// Package profile stores the console's saved control endpoints and credentials.
package profile

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"file-manager/console-linux/internal/client"
)

const configDir = "file-manager-console"

var (
	ErrNoProfiles     = errors.New("no profiles configured; add a profile first")
	ErrNotFound       = errors.New("profile not found")
	ErrDuplicate      = errors.New("profile name already exists")
	ErrInvalidProfile = errors.New("invalid profile")
	ErrPinAlreadySet  = errors.New("profile pin already set; reset it before replacing it")
	ErrProfileChanged = errors.New("profile changed; verify the current profile again")
	ErrUnsafeConfig   = errors.New("unsafe profile configuration path")
)

// Profile is a saved endpoint, including its bearer token and optional TLS pin.
type Profile struct {
	Name  string `json:"name"`
	URL   string `json:"url"`
	Token string `json:"token"`
	Pin   string `json:"pin"`
}

// DefaultPath uses an absolute XDG_CONFIG_HOME or falls back to ~/.config.
func DefaultPath() (string, error) {
	base := os.Getenv("XDG_CONFIG_HOME")
	if !filepath.IsAbs(base) {
		home, err := os.UserHomeDir()
		if err != nil {
			return "", fmt.Errorf("find profile home directory: %w", err)
		}
		if !filepath.IsAbs(home) {
			return "", errors.New("profile home directory must be absolute")
		}
		base = filepath.Join(home, ".config")
	}
	return filepath.Join(base, configDir, "profiles.json"), nil
}

// Store uses Path if nonempty and DefaultPath otherwise. An override may be
// relative to the working directory. Existing shared parent directories are
// never chmodded; on Unix they must not allow untrusted changes to the store.
type Store struct{ Path string }

// List returns profiles in insertion order. No configuration is an empty list.
func (s Store) List() ([]Profile, error) {
	return s.withConfig(false, nil)
}

// Get returns the named profile, or the first profile for an empty name.
func (s Store) Get(name string) (Profile, error) {
	profiles, err := s.List()
	if err != nil {
		return Profile{}, err
	}
	if len(profiles) == 0 {
		return Profile{}, ErrNoProfiles
	}
	if name == "" {
		return profiles[0], nil
	}
	if i := index(profiles, name); i >= 0 {
		return profiles[i], nil
	}
	return Profile{}, ErrNotFound
}

// Add appends a valid profile unless its name already exists.
func (s Store) Add(p Profile) error {
	p, err := normalize(p)
	if err != nil {
		return err
	}
	_, err = s.withConfig(true, func(profiles []Profile) ([]Profile, error) {
		if index(profiles, p.Name) >= 0 {
			return nil, ErrDuplicate
		}
		return append(profiles, p), nil
	})
	return err
}

// SaveInstalled stores fresh credentials and pin from an authenticated SSH
// installation. The caller must explicitly choose the name to replace.
func (s Store) SaveInstalled(p Profile) error {
	return s.saveInstalled(p, false, nil)
}

// SaveInstalledFor stores installed credentials only if the named profile is
// still the supplied snapshot, or does not exist when expected is nil.
func (s Store) SaveInstalledFor(p Profile, expected *Profile) error {
	if expected == nil {
		return s.saveInstalled(p, true, nil)
	}
	snapshot := *expected
	return s.saveInstalled(p, true, &snapshot)
}

func (s Store) saveInstalled(p Profile, check bool, expected *Profile) error {
	p, err := normalize(p)
	if err != nil {
		return err
	}
	_, err = s.withConfig(expected == nil, func(profiles []Profile) ([]Profile, error) {
		i := index(profiles, p.Name)
		if check {
			if expected == nil && i >= 0 || expected != nil && (i < 0 || profiles[i] != *expected) {
				return nil, ErrProfileChanged
			}
		}
		if i >= 0 {
			profiles[i] = p
			return profiles, nil
		}
		return append(profiles, p), nil
	})
	return err
}

// EditFor changes an existing profile only when it still matches the saved snapshot.
// A different origin requires fresh credentials and never inherits the old TLS pin.
func (s Store) EditFor(expected Profile, rawURL, token string) error {
	origin, err := client.NormalizeURL(rawURL)
	if err != nil {
		return fmt.Errorf("%w: invalid URL", ErrInvalidProfile)
	}
	next := expected
	if origin != expected.URL {
		if token == "" {
			return fmt.Errorf("%w: changing the origin requires a replacement token", ErrInvalidProfile)
		}
		next.Pin = ""
	}
	next.URL = origin
	if token != "" {
		next.Token = token
	}
	next, err = normalize(next)
	if err != nil {
		return err
	}
	_, err = s.withConfig(false, func(profiles []Profile) ([]Profile, error) {
		i, err := match(profiles, expected.Name, &expected)
		if err != nil {
			return nil, err
		}
		if profiles[i] == next {
			return nil, nil
		}
		profiles[i] = next
		return profiles, nil
	})
	return err
}

// Remove deletes the named profile while preserving the order of the others.
func (s Store) Remove(name string) error {
	return s.remove(name, nil)
}

// RemoveFor deletes a profile only if it still matches a snapshot from Get or List.
func (s Store) RemoveFor(expected Profile) error {
	return s.remove(expected.Name, &expected)
}

func (s Store) remove(name string, expected *Profile) error {
	_, err := s.withConfig(false, func(profiles []Profile) ([]Profile, error) {
		i, err := match(profiles, name, expected)
		if err != nil {
			return nil, err
		}
		return slices.Delete(profiles, i, i+1), nil
	})
	return err
}

// SetPin records a TLS pin. Empty input explicitly resets an existing pin;
// changing a nonempty pin requires resetting it first.
func (s Store) SetPin(name, pin string) error {
	return s.setPin(name, pin, nil)
}

// SetPinFor updates the pin only when the full profile still matches a snapshot
// from Get or List. This ties a verified peer pin to the profile that was probed.
func (s Store) SetPinFor(expected Profile, pin string) error {
	return s.setPin(expected.Name, pin, &expected)
}

func (s Store) setPin(name, pin string, expected *Profile) error {
	pin, err := normalizePin(pin)
	if err != nil {
		return err
	}
	_, err = s.withConfig(false, func(profiles []Profile) ([]Profile, error) {
		i, err := match(profiles, name, expected)
		if err != nil {
			return nil, err
		}
		old := profiles[i].Pin
		if old == pin {
			return nil, nil // no change
		}
		if old != "" && pin != "" {
			return nil, ErrPinAlreadySet
		}
		profiles[i].Pin = pin
		return profiles, nil
	})
	return err
}

func match(profiles []Profile, name string, expected *Profile) (int, error) {
	i := index(profiles, name)
	if expected != nil && (i < 0 || profiles[i] != *expected) {
		return -1, ErrProfileChanged
	}
	if i < 0 {
		return -1, ErrNotFound
	}
	return i, nil
}

func index(profiles []Profile, name string) int {
	return slices.IndexFunc(profiles, func(p Profile) bool { return p.Name == name })
}

func normalize(p Profile) (Profile, error) {
	if strings.TrimSpace(p.Name) == "" || !utf8.ValidString(p.Name) || strings.ContainsFunc(p.Name, func(r rune) bool {
		return !unicode.IsPrint(r)
	}) {
		return Profile{}, fmt.Errorf("%w: name must be nonempty printable text", ErrInvalidProfile)
	}
	if p.Token == "" || strings.ContainsFunc(p.Token, func(r rune) bool { return r < '!' || r > '~' }) {
		return Profile{}, fmt.Errorf("%w: token must be nonempty visible ASCII", ErrInvalidProfile)
	}
	url, err := client.NormalizeURL(p.URL)
	if err != nil {
		return Profile{}, fmt.Errorf("%w: invalid URL", ErrInvalidProfile)
	}
	pin, err := normalizePin(p.Pin)
	if err != nil {
		return Profile{}, err
	}
	p.URL, p.Pin = url, pin
	return p, nil
}

func normalizePin(pin string) (string, error) {
	normalized, err := client.FormatPin(pin)
	if err != nil || (pin != "" && normalized == "") {
		return "", fmt.Errorf("%w: invalid TLS pin", ErrInvalidProfile)
	}
	return normalized, nil
}
