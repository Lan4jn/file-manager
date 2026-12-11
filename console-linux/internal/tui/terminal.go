package tui

import (
	"context"
	"errors"
	"io"
)

var errTerminal = errors.New("TUI 需要支持 ANSI 的交互终端（TTY）；请改用 CLI（fmctl --help）")

const (
	enterScreen = "\x1b[?1049h\x1b[?25l\x1b[?2004h"
	leaveScreen = "\x1b[?2004l\x1b[?25h\x1b[?1049l"
)

type terminal struct {
	read    func(context.Context) (byte, error)
	size    func() (width, height int)
	restore func() error
}

func writeScreen(out io.Writer, s string) error {
	n, err := io.WriteString(out, s)
	if err == nil && n != len(s) {
		return io.ErrShortWrite
	}
	return err
}

func readKey(ctx context.Context, read func(context.Context) (byte, error)) (byte, error) {
	b, err := read(ctx)
	if err != nil || b != '\x1b' {
		return b, err
	}
	prefix, err := read(ctx)
	if err != nil {
		return 0, err
	}
	switch prefix {
	case '[', 'O':
		// CSI/SS3 的最终字节区间，保留少量参数用于辨识方向和括号粘贴。
		var params [8]byte
		n := 0
		for {
			b, err = read(ctx)
			if err != nil {
				return 0, err
			}
			if b >= 0x40 && b <= 0x7e {
				break
			}
			if n < len(params) {
				params[n] = b
				n++
			}
		}
		switch b {
		case 'A':
			return 'k', nil
		case 'B':
			return 'j', nil
		case '~':
			if prefix == '[' && string(params[:n]) == "200" {
				return 0, discardPaste(ctx, read)
			}
		}
	case ']', 'P', 'X', '^', '_':
		// 忽略终端报告的字符串，内容不能当作快捷键或确认。
		var esc bool
		for {
			b, err = read(ctx)
			if err != nil || b == '\a' || esc && b == '\\' {
				return 0, err
			}
			esc = b == '\x1b'
		}
	}
	return 0, nil
}

func discardPaste(ctx context.Context, read func(context.Context) (byte, error)) error {
	const end = "\x1b[201~"
	for i := 0; i < len(end); {
		b, err := read(ctx)
		if err != nil {
			return err
		}
		if b == end[i] {
			i++
		} else if b == end[0] {
			i = 1
		} else {
			i = 0
		}
	}
	return nil
}
