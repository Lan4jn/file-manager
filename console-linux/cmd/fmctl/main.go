package main

import (
	"context"
	"io"
	"os"
	"os/signal"
	"syscall"

	"file-manager/console-linux/internal/cli"
	"file-manager/console-linux/internal/gui"
	"file-manager/console-linux/internal/tui"
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	code := run(ctx, os.Args[1:], os.Stdin, os.Stdout, os.Stderr)
	stop()
	os.Exit(code)
}

func run(ctx context.Context, args []string, in io.Reader, out, errOut io.Writer) int {
	return cli.Execute(ctx, args, in, out, errOut, map[string]cli.Mode{
		"tui": func(ctx context.Context, opt cli.Options, args []string, in io.Reader, out, errOut io.Writer) error {
			return tui.Run(ctx, opt.Config, opt.Profile, args, in, out, errOut)
		},
		"gui": func(ctx context.Context, opt cli.Options, args []string, _ io.Reader, out, errOut io.Writer) error {
			return gui.Run(ctx, opt.Config, opt.Profile, args, out, errOut)
		},
	})
}
