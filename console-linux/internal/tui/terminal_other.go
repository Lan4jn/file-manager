//go:build !linux

package tui

import (
	"context"
	"errors"
	"io"
)

func terminalContext(ctx context.Context) (context.Context, context.CancelFunc) {
	return context.WithCancel(ctx)
}

func openTerminal(io.Reader, io.Writer) (terminal, error) {
	return terminal{}, errors.New("当前平台未启用 TUI；请改用 CLI（fmctl --help）")
}
