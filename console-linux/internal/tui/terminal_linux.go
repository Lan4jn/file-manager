//go:build linux

package tui

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/signal"
	"runtime"
	"syscall"
	"time"
	"unsafe"
)

func terminalContext(ctx context.Context) (context.Context, context.CancelFunc) {
	// 挂断 SSH、Ctrl-C、Ctrl-\ 或 Ctrl-Z 走正常退出路径，不挂起改过终端的进程。
	return signal.NotifyContext(ctx, os.Interrupt, syscall.SIGTERM, syscall.SIGHUP, syscall.SIGQUIT,
		syscall.SIGTSTP, syscall.SIGTTIN, syscall.SIGTTOU)
}

func openTerminal(in io.Reader, out io.Writer) (terminal, error) {
	input, inOK := in.(*os.File)
	output, outOK := out.(*os.File)
	if !inOK || !outOK || input == nil || output == nil || os.Getenv("TERM") == "dumb" {
		return terminal{}, errTerminal
	}
	var saved, outputMode syscall.Termios
	if ioctl(input, syscall.TCGETS, unsafe.Pointer(&saved)) != nil || ioctl(output, syscall.TCGETS, unsafe.Pointer(&outputMode)) != nil {
		return terminal{}, errTerminal
	}
	mode := saved
	mode.Lflag &^= syscall.ICANON | syscall.ECHO | syscall.ECHONL | syscall.IEXTEN
	mode.Iflag &^= syscall.BRKINT | syscall.ICRNL | syscall.INLCR | syscall.IGNCR | syscall.ISTRIP | syscall.IXON
	mode.Cc[syscall.VMIN], mode.Cc[syscall.VTIME] = 1, 0
	if err := ioctl(input, syscall.TCSETS, unsafe.Pointer(&mode)); err != nil {
		return terminal{}, fmt.Errorf("无法启用终端单键模式（请改用 CLI）: %w", err)
	}
	return terminal{
		read: func(ctx context.Context) (byte, error) { return ttyByte(ctx, input) },
		size: func() (int, int) {
			var size struct{ rows, cols, x, y uint16 }
			_ = ioctl(output, syscall.TIOCGWINSZ, unsafe.Pointer(&size))
			return int(size.cols), int(size.rows)
		},
		restore: func() error { return ioctl(input, syscall.TCSETS, unsafe.Pointer(&saved)) },
	}, nil
}

func ioctl(file *os.File, request uintptr, arg unsafe.Pointer) error {
	for {
		_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, file.Fd(), request, uintptr(arg))
		runtime.KeepAlive(file)
		if errno == syscall.EINTR {
			continue
		}
		if errno != 0 {
			return errno
		}
		return nil
	}
}

func ttyByte(ctx context.Context, file *os.File) (byte, error) {
	// ppoll 不修改 fd 状态；100ms 周期检查上下文，无需遗留阻塞读 goroutine。
	fd := file.Fd()
	defer runtime.KeepAlive(file)
	for ctx.Err() == nil {
		p := struct {
			fd              int32
			events, revents int16
		}{fd: int32(fd), events: 0x0001} // POLLIN
		timeout := syscall.NsecToTimespec(int64(100 * time.Millisecond))
		count, _, errno := syscall.Syscall6(syscall.SYS_PPOLL, uintptr(unsafe.Pointer(&p)), 1,
			uintptr(unsafe.Pointer(&timeout)), 0, 0, 0)
		if errno == syscall.EINTR {
			continue
		}
		if errno != 0 {
			return 0, errno
		}
		if count == 0 {
			continue
		}
		var b [1]byte
		n, err := syscall.Read(int(fd), b[:])
		if errors.Is(err, syscall.EINTR) || errors.Is(err, syscall.EAGAIN) {
			continue
		}
		if err != nil {
			return 0, err
		}
		if n == 0 {
			return 0, io.EOF
		}
		return b[0], nil
	}
	return 0, ctx.Err()
}
