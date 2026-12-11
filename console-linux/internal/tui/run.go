package tui

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
)

type endpoint interface {
	Call(context.Context, string, client.Params) (json.RawMessage, error)
	Close()
}

type profileStore interface {
	List() ([]profile.Profile, error)
	Get(string) (profile.Profile, error)
}

type dependencies struct {
	store        profileStore
	openTerminal func(io.Reader, io.Writer) (terminal, error)
	connect      func(profile.Profile) (endpoint, error)
}

// Run 启动交互式管理台。非 TTY 或不支持的系统会返回含 CLI 指引的错误，
// 由命令入口统一写入 stderr。
func Run(ctx context.Context, config, selected string, args []string, in io.Reader, out, errOut io.Writer) error {
	ctx, stop := terminalContext(ctx)
	defer stop()
	return runWith(ctx, selected, args, in, out, errOut, dependencies{
		store:        profile.Store{Path: config},
		openTerminal: openTerminal,
		connect: func(p profile.Profile) (endpoint, error) {
			return client.New(p.URL, p.Token, p.Pin)
		},
	})
}

func runWith(ctx context.Context, selected string, args []string, in io.Reader, out, _ io.Writer, d dependencies) (result error) {
	if len(args) > 0 {
		if len(args) == 1 && (args[0] == "-h" || args[0] == "--help" || args[0] == "help") {
			return writeScreen(out, "用法: fmctl [--config 路径] [--profile 名称] tui\n需要交互终端；管道和重定向请使用 CLI（fmctl --help）。\n")
		}
		return errors.New("tui 不接受额外参数，请参阅 fmctl tui --help")
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	t, err := d.openTerminal(in, out)
	if err != nil {
		return err
	}
	defer func() {
		if err := t.restore(); err != nil {
			result = errors.Join(result, fmt.Errorf("恢复终端模式失败: %w", err))
		}
	}()

	hosts, err := d.store.List()
	if err != nil {
		return errors.New(plain(err.Error()))
	}
	if len(hosts) == 0 {
		return errors.New("未配置主机，请先使用 CLI 添加配置（fmctl profile add --help）")
	}
	p := hosts[0]
	if selected != "" {
		p, err = d.store.Get(selected)
		if err != nil {
			return errors.New(plain(err.Error()))
		}
	}

	s := session{ctx: ctx, connect: d.connect, profiles: hosts}
	defer func() {
		if s.client != nil {
			s.client.Close()
		}
	}()
	// 即使 enterScreen 只写出一部分，也要尝试退出备用屏幕和恢复光标。
	defer func() {
		if err := writeScreen(out, leaveScreen); err != nil {
			result = errors.Join(result, fmt.Errorf("恢复终端画面失败: %w", err))
		}
	}()
	if err := writeScreen(out, enterScreen); err != nil {
		return err
	}
	s.open(p)
	for ctx.Err() == nil {
		w, h := t.size()
		frame := "\x1b[H\x1b[J" + strings.ReplaceAll(render(s.m, w, h), "\n", "\r\n")
		if err := writeScreen(out, frame); err != nil {
			return err
		}
		key, err := readKey(ctx, t.read)
		if errors.Is(err, io.EOF) || errors.Is(ctx.Err(), context.Canceled) {
			return nil
		}
		if err != nil {
			return err
		}
		if key == 'q' || key == 3 || key == 4 {
			return nil
		}
		s.key(key)
	}
	if errors.Is(ctx.Err(), context.Canceled) {
		return nil
	}
	return ctx.Err()
}
