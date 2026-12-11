//go:build !linux

package profile

import "os"

func lockConfigDir(_ *os.Root, _ bool) (func(), error) { return func() {}, nil }
