package installer

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"
)

const (
	installPrefix = "FM_AGENT_INSTALL_RESULT="
	adminSecret   = "Admin-secret-aaaaaaaaaaaaaaaaaaaaaa"
	dataSecret    = "Data-secret-bbbbbbbbbbbbbbbbbbbbbbb"
	remoteTemp    = "/tmp/fm-agent-install.Ab12xy"
	installJSON   = `{"ok":true,"action":"install","mode":"data","endpoint":"http://host:19091","adminToken":"` + adminSecret + `","dataToken":"` + dataSecret + `","tlsEnabled":false,"certSha256":"","version":"2.0-beta-build162","installDir":"/opt/agent","rootDir":"/srv/storage","serviceName":"file-manager-agent"}`
)

type fakeExec func(context.Context, string, string, ...string) (string, string, error)

func (f fakeExec) Run(ctx context.Context, dir, name string, args ...string) (string, string, error) {
	return f(ctx, dir, name, args...)
}

func TestEmbeddedScriptMatchesTrueSource(t *testing.T) {
	// Go runs tests from console-linux/internal/installer: three parents to the repo root.
	source, err := os.ReadFile("../../../scripts/install-agent.sh")
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(source, installScript) {
		t.Fatal("installer copy is not byte-for-byte identical to scripts/install-agent.sh")
	}
}

func TestSSHInstallUploadsLiteralLocalPathsAndKeepsCredentialsOutOfLog(t *testing.T) {
	jar := filepath.Join(t.TempDir(), "-file with space.jar")
	if err := os.WriteFile(jar, []byte("jar-bytes"), 0600); err != nil {
		t.Fatal(err)
	}
	calls := 0
	i := Installer{Executor: fakeExec(func(_ context.Context, dir, name string, args ...string) (string, string, error) {
		calls++
		if slices.Contains(args, "StrictHostKeyChecking=no") || !slices.Contains(args, "StrictHostKeyChecking=yes") {
			t.Fatalf("host key verification not enforced: %v", args)
		}
		if !slices.Contains(args, "ControlPath=none") {
			t.Fatalf("existing SSH control socket could bypass the new host-key handshake: %v", args)
		}
		if !slices.Contains(args, "2222") || !slices.Contains(args, "--") {
			t.Fatalf("missing option boundary or port: %v", args)
		}
		last := args[len(args)-1]
		switch calls {
		case 1:
			if name != "my-ssh" || args[len(args)-2] != "ops@host.example" || !strings.Contains(last, "mktemp -d") {
				t.Fatalf("mktemp: %q %v", name, args)
			}
			return remoteTemp + "\r\n", "", nil
		case 2, 3:
			if name != "my-scp" || !slices.Contains(args, "-P") || !slices.Contains(args, "-i") {
				t.Fatalf("scp: %q %v", name, args)
			}
			j := slices.Index(args, "-S")
			if j < 0 || j+1 >= len(args) || args[j+1] != "my-ssh" {
				t.Fatalf("SCP did not use the supplied SSH backend: %v", args)
			}
			src := args[len(args)-2]
			if !strings.HasPrefix(src, "./") || dir == "" {
				t.Fatalf("unsafe SCP source %q with dir %q", src, dir)
			}
			payload, err := os.ReadFile(filepath.Join(dir, src))
			if err != nil {
				t.Fatal(err)
			}
			if calls == 2 && (!bytes.Equal(payload, installScript) || last != "ops@host.example:"+remoteTemp+"/install-agent.sh") {
				t.Fatalf("unexpected script destination: %q", last)
			}
			if calls == 3 && (string(payload) != "jar-bytes" || last != "ops@host.example:"+remoteTemp+"/agent.jar") {
				t.Fatalf("unexpected JAR destination: %q", last)
			}
		case 4:
			for _, part := range []string{"trap ", "sudo -n -- bash", "'--json-result'", `'/srv/it'\''s $(printf nope)'`, remoteTemp + "/agent.jar"} {
				if !strings.Contains(last, part) {
					t.Errorf("install command omitted %q: %s", part, last)
				}
			}
			return "stray " + dataSecret + "\n" + installPrefix + installJSON + "\n", "Admin Token: " + adminSecret + "\n", nil
		default:
			t.Fatal("successful install did not leave cleanup to remote trap")
		}
		return "", "", nil
	})}
	var log []string
	got, err := i.Install(t.Context(), Options{SSH: "ops@host.example", SSHPort: 2222, SSHKey: "key with space", SSHBin: "my-ssh", SCPBin: "my-scp", Sudo: true, Jar: jar, RootDir: "/srv/it's $(printf nope)"}, func(s string) { log = append(log, s) })
	if err != nil {
		t.Fatal(err)
	}
	if calls != 4 || got.DataToken != dataSecret || got.AdminToken != adminSecret || got.RootDir != "/srv/storage" || got.Version != "2.0-beta-build162" {
		t.Fatalf("result not populated or wrong number of commands: calls=%d", calls)
	}
	if s := strings.Join(log, "\n"); len(log) < 3 || strings.Contains(s, dataSecret) || strings.Contains(s, adminSecret) || strings.Contains(s, installPrefix) {
		t.Fatal("unsafe or missing progress")
	}
}

func TestSSHRejectsOptionAndShellInjectionBeforeExecution(t *testing.T) {
	for _, target := range []string{"-oProxyCommand=echo", "name@-host", "ops@host;id", "ops@host -p 23", "ops@host:22", "host\n-oBad", "ssh://ops@host", "host/other", "a@@host"} {
		t.Run(target, func(t *testing.T) {
			i := Installer{Executor: fakeExec(func(context.Context, string, string, ...string) (string, string, error) {
				t.Fatal("unsafe SSH destination was passed to an executable")
				return "", "", nil
			})}
			if _, err := i.Install(t.Context(), Options{SSH: target, URL: "https://example.test/agent.jar"}, nil); err == nil {
				t.Fatal("accepted unsafe target")
			}
		})
	}
}

func TestSSHRejectsUntrustedTemporaryPath(t *testing.T) {
	for _, path := range []string{"/tmp/other.Ab12xy", "/tmp/fm-agent-install.Ab12xy;id", "/tmp/fm-agent-install.Ab12xy\n/tmp/other", "/tmp/fm-agent-install.Ab12/xyZ9", " " + remoteTemp, remoteTemp + "\n\n"} {
		t.Run(path, func(t *testing.T) {
			calls := 0
			i := Installer{Executor: fakeExec(func(context.Context, string, string, ...string) (string, string, error) {
				calls++
				return path, "", nil
			})}
			if _, err := i.Install(t.Context(), Options{SSH: "host", URL: "https://example.test/agent.jar"}, nil); err == nil || calls != 1 {
				t.Fatalf("unsafe directory used: %d calls, %v", calls, err)
			}
		})
	}
}

func TestSSHCleanupUsesIndependentContextAndHidesFailedOutput(t *testing.T) {
	for _, failStep := range []string{"upload", "install"} {
		t.Run(failStep, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			calls := 0
			cleaned := false
			var log string
			i := Installer{Executor: fakeExec(func(ctx context.Context, _ string, _ string, args ...string) (string, string, error) {
				calls++
				switch {
				case calls == 1:
					return remoteTemp + "\n", "", nil
				case calls == 2 && failStep == "upload", calls == 3 && failStep == "install":
					cancel()
					return installPrefix + installJSON, "auth " + adminSecret, errors.New(dataSecret)
				case strings.HasPrefix(args[len(args)-1], "rm -rf -- "):
					cleaned = true
					if ctx.Err() != nil {
						t.Fatal("cleanup inherited cancellation")
					}
					if _, ok := ctx.Deadline(); !ok {
						t.Fatal("cleanup had no deadline")
					}
					if args[len(args)-1] != "rm -rf -- '"+remoteTemp+"'" {
						t.Fatal("cleanup did not target the validated directory")
					}
				}
				return "", "", nil
			})}
			got, err := i.Install(ctx, Options{SSH: "ops@[2001:db8::1]", URL: "https://example.test/agent.jar"}, func(s string) { log += s })
			if !errors.Is(err, context.Canceled) || !cleaned || got.AdminToken != "" || strings.Contains(log+err.Error(), adminSecret) || strings.Contains(log+err.Error(), dataSecret) {
				t.Fatal("cancellation did not safely clean up")
			}
		})
	}
}

func TestParseResultRejectsMalformedDuplicateAndIncompleteData(t *testing.T) {
	for _, parts := range []string{"noise only", installPrefix + "{", installPrefix + installJSON + "\n" + installPrefix + installJSON, installPrefix + strings.Replace(installJSON, `"dataToken":"`+dataSecret+`"`, `"dataToken":""`, 1), installPrefix + strings.Replace(installJSON, `"ok":true`, `"ok":false`, 1), installPrefix + strings.Replace(installJSON, "http://host:19091", "http://user@host:19091", 1), installPrefix + strings.Replace(installJSON, `"action":"install"`, `"action":"uninstall"`, 1)} {
		if _, err := parseResult(parts, "data"); err == nil || strings.Contains(err.Error(), adminSecret) || strings.Contains(err.Error(), dataSecret) {
			t.Fatal("invalid result accepted or error disclosed credentials")
		}
	}
	for _, field := range []string{"version", "installDir", "rootDir", "serviceName"} {
		re := regexp.MustCompile(`"` + field + `":"[^"\n]*"`)
		if _, err := parseResult(installPrefix+re.ReplaceAllString(installJSON, `"`+field+`":"`+dataSecret+`"`), "data"); err == nil {
			t.Errorf("accepted a credential in display field %s", field)
		}
	}
	if r, err := parseResult("stray\r\n"+installPrefix+installJSON+"\r\n", "data"); err != nil || !r.OK {
		t.Fatalf("structured stdout not parsed: %v", err)
	}
}

func TestManualCommandOnlineAndOfflineJARPaths(t *testing.T) {
	got, err := ManualCommand(Options{Jar: "/remote host/we're.jar", InstallDir: "/opt/x; echo danger", NoSystemd: true})
	if err != nil {
		t.Fatal(err)
	}
	want := `bash -- './install-agent.sh' '--mode' 'data' '--jar' '/remote host/we'\''re.jar' '--port' '19091' '--install-dir' '/opt/x; echo danger' '--no-systemd'`
	if got != want {
		t.Fatalf("offline command:\n got %s\nwant %s", got, want)
	}
	got, err = ManualCommand(Options{ScriptURL: "https://trusted.example/install.sh?query=[x]", URL: "https://trusted.example/agent.jar", Sudo: true})
	if err != nil || !strings.HasPrefix(got, "bash -o pipefail -c 'curl -q -fsSL ") {
		t.Fatalf("online command does not isolate pipeline failures: %s (%v)", got, err)
	}
	if !strings.Contains(got, "--proto =https --proto-redir =https ") {
		t.Fatalf("HTTPS download does not enforce HTTPS redirects: %s", got)
	}
	if !strings.Contains(got, `-- '\''https://trusted.example/install.sh?query=[x]'\'' | sudo bash -s -- `) || !strings.Contains(got, `'\''--url'\'' '\''https://trusted.example/agent.jar'\''`) {
		t.Fatalf("online command did not preserve its curl pipeline or quoted arguments: %s", got)
	}
	if _, err = ManualCommand(Options{ScriptURL: "http://intranet.example/install.sh", Jar: "./agent.jar"}); err == nil {
		t.Fatal("accepted an HTTP installer script")
	}
	if _, err = ManualCommand(Options{ScriptURL: "https://trusted.example/install.sh", URL: "http://intranet.example/agent.jar"}); err != nil {
		t.Fatalf("trusted internal HTTP JAR no longer works: %v", err)
	}
	if _, err = ManualCommand(Options{ScriptURL: "https://user:secret@example.test/install.sh", Jar: "./agent.jar"}); err == nil {
		t.Fatal("accepted URL credentials")
	}
	if _, err = ManualCommand(Options{ScriptURL: "https://example.test/install.sh"}); err == nil {
		t.Fatal("accepted online script without JAR source")
	}
	if _, err = ManualCommand(Options{Mode: "control", Bind: "0.0.0.0", Jar: "./agent.jar"}); err == nil {
		t.Fatal("accepted control nonloopback binding")
	}
}

func TestInstallRequiresLocalSCPBeforeRunningSSH(t *testing.T) {
	// The test executable is an available, harmless path, not a real SSH client.
	self, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	_, err = (Installer{}).Install(t.Context(), Options{
		SSH: "host.invalid", SSHBin: self, SCPBin: filepath.Join(t.TempDir(), "missing-scp"),
		URL: "https://example.test/agent.jar",
	}, nil)
	if err == nil || !strings.Contains(err.Error(), "SCP") || !strings.Contains(err.Error(), "fmctl agent install-cmd") {
		t.Fatalf("missing SCP not diagnosed in preflight: %v", err)
	}
}

func TestInstallValidatesExplicitJARBeforeSSH(t *testing.T) {
	calls := 0
	i := Installer{Executor: fakeExec(func(context.Context, string, string, ...string) (string, string, error) { calls++; return "", "", nil })}
	for _, path := range []string{filepath.Join(t.TempDir(), "missing.jar"), t.TempDir()} {
		if _, err := i.Install(t.Context(), Options{SSH: "host", Jar: path}, nil); err == nil || calls != 0 {
			t.Fatalf("invalid local JAR proceeded to SSH: %v", err)
		}
	}
}
