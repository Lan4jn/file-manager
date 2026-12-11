//go:build linux

package tui

import (
	"context"
	"errors"
	"fmt"
	"os"
	"syscall"
	"testing"
	"time"
	"unsafe"

	"file-manager/console-linux/internal/profile"
)

func linuxPTY(t *testing.T) (*os.File, *os.File) {
	t.Helper()
	master, err := os.OpenFile("/dev/ptmx", os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		t.Skipf("无可用伪终端: %v", err)
	}
	t.Cleanup(func() { _ = master.Close() })
	var unlocked int32
	if err := ioctl(master, syscall.TIOCSPTLCK, unsafe.Pointer(&unlocked)); err != nil {
		t.Fatal(err)
	}
	var number uint32
	if err := ioctl(master, syscall.TIOCGPTN, unsafe.Pointer(&number)); err != nil {
		t.Fatal(err)
	}
	slave, err := os.OpenFile(fmt.Sprintf("/dev/pts/%d", number), os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = slave.Close() })
	return master, slave
}

func TestLinuxTerminalSingleKeyCancellationAndRestore(t *testing.T) {
	t.Setenv("TERM", "xterm")
	master, slave := linuxPTY(t)
	var saved, current syscall.Termios
	if err := ioctl(slave, syscall.TCGETS, unsafe.Pointer(&saved)); err != nil {
		t.Fatal(err)
	}
	tty, err := openTerminal(slave, slave)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = tty.restore() })
	if err := ioctl(slave, syscall.TCGETS, unsafe.Pointer(&current)); err != nil {
		t.Fatal(err)
	}
	if current.Lflag&(syscall.ICANON|syscall.ECHO) != 0 {
		t.Fatal("终端仍处于规范模式或回显状态")
	}
	if _, err := master.Write([]byte("q")); err != nil {
		t.Fatal(err)
	}
	ctx, stop := context.WithTimeout(context.Background(), time.Second)
	defer stop()
	if key, err := tty.read(ctx); err != nil || key != 'q' {
		t.Fatalf("未读到单键: key=%q err=%v", key, err)
	}
	ctx, stop = context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer stop()
	if _, err := tty.read(ctx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("空闲时未响应上下文: %v", err)
	}
	if err := tty.restore(); err != nil {
		t.Fatal(err)
	}
	if err := ioctl(slave, syscall.TCGETS, unsafe.Pointer(&current)); err != nil {
		t.Fatal(err)
	}
	if saved != current {
		t.Fatalf("终端设置未完全恢复: saved=%+v current=%+v", saved, current)
	}
}

func TestLinuxSessionRestoresTerminalOnSignals(t *testing.T) {
	t.Setenv("TERM", "xterm")
	for _, sig := range []syscall.Signal{syscall.SIGTERM, syscall.SIGHUP} {
		t.Run(sig.String(), func(t *testing.T) {
			_, slave := linuxPTY(t)
			var saved, current syscall.Termios
			if err := ioctl(slave, syscall.TCGETS, unsafe.Pointer(&saved)); err != nil {
				t.Fatal(err)
			}
			deadline, stopDeadline := context.WithTimeout(context.Background(), time.Second)
			defer stopDeadline()
			ctx, stop := terminalContext(deadline)
			defer stop()
			d := dependencies{
				store:        profiles{{Name: "主机 A"}},
				openTerminal: openTerminal,
				connect: func(profile.Profile) (endpoint, error) {
					if err := syscall.Kill(os.Getpid(), sig); err != nil {
						return nil, err
					}
					<-ctx.Done()
					return &fixture{info: onlineInfo}, nil
				},
			}
			if err := runWith(ctx, "", nil, slave, slave, slave, d); err != nil {
				t.Fatalf("收到 %v 后未正常退出: %v", sig, err)
			}
			if err := ioctl(slave, syscall.TCGETS, unsafe.Pointer(&current)); err != nil {
				t.Fatal(err)
			}
			if saved != current {
				t.Fatal("信号退出后 termios 未恢复")
			}
		})
	}
}
