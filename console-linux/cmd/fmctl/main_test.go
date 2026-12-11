package main

import (
	"bytes"
	"context"
	"strings"
	"testing"
)

func TestEntrypointVersion(t *testing.T) {
	var stdout, stderr bytes.Buffer
	code := run(context.Background(), []string{"version"}, strings.NewReader(""), &stdout, &stderr)
	if code != 0 || stdout.String() != "2.0-beta-build162\n" || stderr.Len() != 0 {
		t.Fatalf("version: exit=%d stdout=%q stderr=%q", code, &stdout, &stderr)
	}
}

func TestEntrypointTUIWithoutTTY(t *testing.T) {
	var stdout, stderr bytes.Buffer
	code := run(context.Background(), []string{"tui"}, strings.NewReader(""), &stdout, &stderr)
	if code == 0 || !strings.Contains(stderr.String(), "CLI") || stdout.Len() != 0 {
		t.Fatalf("tui: exit=%d stdout=%q stderr=%q", code, &stdout, &stderr)
	}
}

func TestEntrypointRefusesNonLoopbackGUI(t *testing.T) {
	var stdout, stderr bytes.Buffer
	code := run(context.Background(), []string{"gui", "--no-open", "--bind", "0.0.0.0"}, strings.NewReader(""), &stdout, &stderr)
	if code == 0 || !strings.Contains(stderr.String(), "127.0.0.1") || stdout.Len() != 0 {
		t.Fatalf("gui: exit=%d stdout=%q stderr=%q", code, &stdout, &stderr)
	}
}
