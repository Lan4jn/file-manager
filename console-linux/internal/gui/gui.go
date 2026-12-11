package gui

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"flag"
	"fmt"
	"html"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Run serves the embedded console on IPv4 loopback until ctx or Ctrl-C cancels it.
func Run(ctx context.Context, config, selected string, args []string, out, errOut io.Writer) error {
	if out == nil {
		out = io.Discard
	}
	if errOut == nil {
		errOut = io.Discard
	}
	flags := flag.NewFlagSet("gui", flag.ContinueOnError)
	flags.SetOutput(errOut)
	bind := flags.String("bind", "127.0.0.1", "listen address (only 127.0.0.1 is permitted)")
	port := flags.Int("port", 0, "listen port (0 selects an available port)")
	noOpen := flags.Bool("no-open", false, "print the one-time entrance instead of opening a browser")
	if err := flags.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return nil
		}
		return err
	}
	if flags.NArg() != 0 {
		return errors.New("gui: unexpected positional arguments")
	}
	if *bind != "127.0.0.1" {
		return errors.New("gui: --bind must be exactly 127.0.0.1")
	}
	if *port < 0 || *port > 65535 {
		return errors.New("gui: --port must be between 0 and 65535")
	}

	ctx, stop := signal.NotifyContext(ctx, os.Interrupt)
	defer stop()
	if ctx.Err() != nil {
		return nil
	}
	listener, err := (&net.ListenConfig{}).Listen(ctx, "tcp4", net.JoinHostPort(*bind, strconv.Itoa(*port)))
	if err != nil {
		if ctx.Err() != nil {
			return nil
		}
		return fmt.Errorf("gui: listen: %w", err)
	}
	defer listener.Close()
	handler := newConsole(listener.Addr().String(), config, selected)
	entry := handler.origin + entrancePrefix + handler.ticket
	var browserURL string
	var handoffExpiry <-chan time.Time
	if !*noOpen {
		if target, cleanup, err := newBrowserHandoff(entry); err == nil {
			browserURL = target
			handler.onRedeem = cleanup
			defer cleanup()
			timer := time.NewTimer(time.Until(handler.ticketExpires))
			defer timer.Stop()
			handoffExpiry = timer.C
		}
	}
	server := &http.Server{
		Handler:           handler,
		BaseContext:       func(net.Listener) context.Context { return ctx },
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		IdleTimeout:       30 * time.Second,
		MaxHeaderBytes:    32 << 10,
	}
	defer server.Close()
	served := make(chan error, 1)
	go func() { served <- server.Serve(listener) }()

	var browserDone <-chan error
	if browserURL != "" {
		browserDone = openBrowser(browserURL)
	}
	if browserDone == nil {
		if handler.onRedeem != nil {
			handler.onRedeem()
		}
		if !*noOpen {
			fmt.Fprintln(errOut, "gui: could not open a browser; use the one-time entrance below")
		}
		if _, err := fmt.Fprintln(out, entry); err != nil {
			return fmt.Errorf("gui: print the entrance URL: %w", err)
		}
	}

	for {
		select {
		case err := <-served:
			if errors.Is(err, http.ErrServerClosed) {
				return nil
			}
			return fmt.Errorf("gui: serve: %w", err)
		case <-ctx.Done():
			// BaseContext cancels in-flight Agent calls before we wait for handlers.
			stop()
			shutdownConsole(server)
			<-served
			return nil
		case <-handoffExpiry:
			handoffExpiry = nil
			handler.onRedeem()
		case err := <-browserDone:
			browserDone = nil
			if err != nil {
				handler.onRedeem()
				fmt.Fprintln(errOut, "gui: browser launch failed; use the one-time entrance below")
				if _, err := fmt.Fprintln(out, entry); err != nil {
					return fmt.Errorf("gui: print the entrance URL: %w", err)
				}
			}
		}
	}
}

func shutdownConsole(server *http.Server) {
	// The canceled installer may use a separate 12s budget for remote cleanup.
	// Stop promptly when handlers finish, but allow that bounded cleanup time.
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := server.Shutdown(ctx); err != nil {
		server.Close()
	}
}

func randomToken() string {
	var value [32]byte
	rand.Read(value[:])
	return base64.RawURLEncoding.EncodeToString(value[:])
}

func newBrowserHandoff(entry string) (string, func(), error) {
	// Browser command lines can be visible to other users on Linux. Pass
	// a disposable private HTML file rather than the entrance URL itself.
	dir, err := os.MkdirTemp("", "fmctl-browser-")
	if err != nil {
		return "", nil, err
	}
	filename := filepath.Join(dir, "launch.html")
	cleanup := sync.OnceFunc(func() {
		os.Remove(filename)
		os.Remove(dir)
	})
	page := `<!doctype html><meta charset="utf-8"><meta name="referrer" content="no-referrer">` +
		`<meta http-equiv="refresh" content="0;url=` + html.EscapeString(entry) + `"><title>fmctl</title>`
	if err := os.WriteFile(filename, []byte(page), 0600); err != nil {
		cleanup()
		return "", nil, err
	}
	name := filepath.ToSlash(filename)
	if !strings.HasPrefix(name, "/") {
		name = "/" + name
	}
	return (&url.URL{Scheme: "file", Path: name}).String(), cleanup, nil
}

// Start a browser without a shell and reap the launcher without owning the
// user's browser lifecycle (it may hand off to an already-running instance).
func openBrowser(entry string) <-chan error {
	start := func(name string, args ...string) <-chan error {
		cmd := exec.Command(name, args...)
		if err := cmd.Start(); err != nil {
			return nil
		}
		done := make(chan error, 1)
		go func() { done <- cmd.Wait() }()
		return done
	}
	for _, name := range []string{"chromium", "chromium-browser", "google-chrome", "google-chrome-stable", "chrome", "msedge", "microsoft-edge", "microsoft-edge-stable"} {
		if done := start(name, "--app="+entry); done != nil {
			return done
		}
	}
	if runtime.GOOS == "windows" {
		for _, dir := range []string{os.Getenv("LOCALAPPDATA"), os.Getenv("ProgramFiles"), os.Getenv("ProgramFiles(x86)")} {
			if dir == "" {
				continue
			}
			for _, paths := range [][]string{
				{"Google", "Chrome", "Application", "chrome.exe"},
				{"Microsoft", "Edge", "Application", "msedge.exe"},
				{"Chromium", "Application", "chrome.exe"},
			} {
				browser := filepath.Join(append([]string{dir}, paths...)...)
				if done := start(browser, "--app="+entry); done != nil {
					return done
				}
			}
		}
		return start("rundll32.exe", "url.dll,FileProtocolHandler", entry)
	}
	return start("xdg-open", entry)
}
