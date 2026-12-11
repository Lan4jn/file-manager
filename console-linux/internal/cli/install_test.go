package cli

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"file-manager/console-linux/internal/installer"
	"file-manager/console-linux/internal/profile"
)

func TestAgentInstallCommandPrintsCopyableOfflineAndOnlineCommands(t *testing.T) {
	for _, v := range []struct {
		args   []string
		want   string
		asJSON bool
	}{
		{[]string{"--jar", "/target host/Bearer literal's copy.jar", "--no-systemd"}, `bash -- './install-agent.sh' '--mode' 'data' '--jar' '/target host/Bearer literal'\''s copy.jar' '--port' '19091' '--no-systemd'`, false},
		{[]string{"--json", "--script-url", "https://example.test/install.sh", "--url=https://example.test/agent.jar", "--sudo"}, " | sudo bash -s -- ", true},
	} {
		var stdout, stderr bytes.Buffer
		args := append([]string{"agent", "install-cmd"}, v.args...)
		exit := Run(t.Context(), args, strings.NewReader(""), &stdout, &stderr)
		if exit != 0 {
			t.Fatalf("exit=%d, stderr=%s", exit, stderr.String())
		}
		if v.asJSON {
			var body struct {
				Command string `json:"command"`
			}
			if err := json.Unmarshal(stdout.Bytes(), &body); err != nil || !strings.HasPrefix(body.Command, "bash -o pipefail -c 'curl -q -fsSL ") || !strings.Contains(body.Command, v.want) {
				t.Fatalf("invalid command JSON: %s (%v)", stdout.String(), err)
			}
			if !strings.Contains(stderr.String(), "可信 HTTPS") {
				t.Fatal("missing warning about trusted script sources")
			}
		} else if stdout.String() != v.want+"\n" {
			t.Fatalf("offline command modified: %q", stdout.String())
		}
	}
}

type agentFakeExec func(context.Context, string, string, ...string) (string, string, error)

func (f agentFakeExec) Run(ctx context.Context, dir, name string, args ...string) (string, string, error) {
	return f(ctx, dir, name, args...)
}

func TestAgentInstallJSONPreservesPartialRegistrationAndUsesFrozenMainProfile(t *testing.T) {
	const (
		admin = "very-sensitive-admin-aaaaaaaaaaaaa"
		data  = "very-sensitive-data-bbbbbbbbbbbbbbb"
		id    = "new-remote-agent-id"
	)
	requests := 0
	main := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		requests++
		if req.Header.Get("Authorization") != "Bearer frozen-main-token" {
			t.Error("authorization did not use the main profile snapshot")
		}
		if req.URL.Path == "/agent/api/datasources/test" {
			fmt.Fprintf(w, `{"healthy":false,"message":%q}`, data)
		} else {
			fmt.Fprintf(w, `{"id":%q}`, id)
		}
	}))
	defer main.Close()
	store := profile.Store{Path: filepath.Join(t.TempDir(), "private", "profiles.json")}
	p := profile.Profile{Name: "main", URL: main.URL, Token: "frozen-main-token"}
	if err := store.Add(p); err != nil {
		t.Fatal(err)
	}
	var calls int
	deploy := installer.Installer{Executor: agentFakeExec(func(ctx context.Context, _, _ string, _ ...string) (string, string, error) {
		if deadline, ok := ctx.Deadline(); !ok || time.Until(deadline) > 15*time.Minute {
			t.Fatal("installation has no bounded deadline")
		}
		calls++
		switch calls {
		case 1:
			if err := store.Remove(p.Name); err != nil {
				t.Fatal(err)
			}
			return "/tmp/fm-agent-install.ABCD12\n", "", nil
		case 2:
			return "", "", nil
		case 3:
			return fmt.Sprintf(`FM_AGENT_INSTALL_RESULT={"ok":true,"action":"install","mode":"data","endpoint":"http://agent.test:19091","adminToken":%q,"dataToken":%q,"tlsEnabled":false,"installDir":"/opt/agent"}`, admin, data), admin, nil
		default:
			t.Fatal("unexpected ssh command")
			return "", "", nil
		}
	})}
	s := session{options: Options{JSON: true, Profile: p.Name, Config: store.Path}}
	var stdout, stderr bytes.Buffer
	exit := s.runAgent(t.Context(), []string{"install", "--ssh", "host.test", "--url", "https://artifact.test/fm.jar", "--auto-register", "--datasource-name", "archive"}, &stdout, &stderr, deploy)
	var output map[string]any
	if exit == 0 || requests != 2 || json.Unmarshal(stdout.Bytes(), &output) != nil || output["installed"] != true || output["registered"] != false || output["datasourceId"] != id || output["recoveryHint"] == nil {
		t.Fatalf("missing partial install metadata: exit=%d calls=%d, output=%v", exit, requests, output)
	}
	var problem map[string]any
	if json.Unmarshal(stderr.Bytes(), &problem) != nil || problem["code"] != "registration_failed" {
		t.Fatal("expected one structured registration error on stderr")
	}
	for _, secret := range []string{admin, data, p.Token} {
		if strings.Contains(stdout.String()+stderr.String(), secret) {
			t.Fatal("CLI disclosed installer or profile credential")
		}
	}
}

func TestAgentInstallInvalidFlagsFailBeforeSSH(t *testing.T) {
	for _, args := range [][]string{{"--mode", "nope"}, {"--ssh", "-oBad"}, {"--ssh-port", "0"}, {"--port", "99999"}, {"--script-url", "https://example.test/"}, {"--auto-register", "--mode", "data"}} {
		var stdout, stderr bytes.Buffer
		args = append([]string{"--config", t.TempDir() + "/missing.json", "agent", "install", "--url", "https://example.test/agent.jar", "--json"}, args...)
		if exit := Run(t.Context(), args, strings.NewReader(""), &stdout, &stderr); exit == 0 || stdout.Len() != 0 {
			t.Fatalf("invalid install options succeeded: %v", args)
		}
		var failure map[string]any
		if err := json.Unmarshal(stderr.Bytes(), &failure); err != nil || failure["code"] == nil {
			t.Fatalf("expected JSON error: %s", stderr.String())
		}
	}
}
