package installer

import (
	"errors"
	"net/netip"
	"net/url"
	"path"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"file-manager/console-linux/internal/client"
)

const (
	ModeData    = "data"
	ModeControl = "control"
)

// Options describes an installation. Jar is a local file for Install and a
// path on the target machine for ManualCommand; URL is fetched on the target.
// Ports of zero select defaults (22 and 19091). Sudo for SSH is noninteractive.
type Options struct {
	SSH, SSHKey, SSHBin, SCPBin           string
	SSHPort                               int
	Sudo                                  bool
	Mode, Jar, URL, SHA256, RootDir, Bind string
	Port                                  int
	EndpointHost, InstallDir              string
	NoSystemd                             bool
	ScriptURL                             string
}

// ManualCommand builds a POSIX-shell command to run on the target. Offline,
// run next to install-agent.sh. Online, use only a trusted script URL; the
// downloaded script runs with the selected user's privileges.
func ManualCommand(opts Options) (string, error) {
	o, err := normalizeOptions(opts, true)
	if err != nil {
		return "", err
	}
	runner := "bash"
	if o.Sudo {
		runner = "sudo bash"
	}
	args := shellArgs(o.scriptArgs(o.Jar))
	if o.ScriptURL == "" {
		return runner + " -- './install-agent.sh' " + args, nil
	}
	pipeline := "curl -q -fsSL --globoff --proto =https --proto-redir =https -- " + quote(o.ScriptURL) + " | " + runner + " -s -- " + args
	// Start a separate Bash so the pipeline reports curl failures without
	// changing settings in the caller's shell (which need not be Bash).
	return "bash -o pipefail -c " + quote(pipeline), nil
}

func normalizeOptions(o Options, manual bool) (Options, error) {
	if o.Mode == "" {
		o.Mode = ModeData
	}
	if o.Mode != ModeData && o.Mode != ModeControl {
		return o, errors.New("--mode 只支持 data 或 control")
	}
	if o.Port == 0 {
		o.Port = 19091
	}
	if o.Port < 1 || o.Port > 65535 {
		return o, errors.New("--port 必须介于 1 和 65535")
	}
	if o.SSHPort == 0 {
		o.SSHPort = 22
	}
	if o.SSHPort < 1 || o.SSHPort > 65535 {
		return o, errors.New("--ssh-port 必须介于 1 和 65535")
	}
	if o.Jar != "" && o.URL != "" {
		return o, errors.New("--jar 与 --url 只能选择一个")
	}
	if o.Jar == "" && o.URL == "" && (!manual || o.ScriptURL != "") {
		return o, errors.New("请指定 --jar 或 --url")
	}
	if !manual && o.ScriptURL != "" {
		return o, errors.New("--script-url 仅用于生成手动安装命令")
	}
	if o.URL != "" && !validDownloadURL(o.URL) {
		return o, errors.New("JAR 下载地址必须为不含用户信息或片段的绝对 HTTP(S) URL")
	}
	if o.ScriptURL != "" && (!strings.HasPrefix(strings.ToLower(o.ScriptURL), "https://") || !validDownloadURL(o.ScriptURL)) {
		return o, errors.New("--script-url 必须为不含用户信息或片段的绝对 HTTPS URL")
	}
	if o.SHA256 != "" && !hexDigest.MatchString(o.SHA256) {
		return o, errors.New("--sha256 必须为 64 位十六进制摘要")
	}
	for _, s := range []string{o.Jar, o.RootDir, o.InstallDir, o.SSHKey, o.SSHBin, o.SCPBin} {
		if !printable(s) {
			return o, errors.New("文件路径与程序名不得包含控制字符或无效 UTF-8")
		}
	}
	if o.RootDir != "" {
		if o.Mode == ModeControl {
			return o, errors.New("control 模式不支持 --root-dir")
		}
		if !path.IsAbs(o.RootDir) {
			return o, errors.New("--root-dir 必须为目标机绝对路径")
		}
	}
	if strings.HasPrefix(o.InstallDir, "--") {
		o.InstallDir = "./" + o.InstallDir
	}
	if manual && strings.HasPrefix(o.Jar, "--") {
		o.Jar = "./" + o.Jar
	}
	if o.Bind != "" {
		ip, err := netip.ParseAddr(o.Bind)
		if err != nil || ip.Zone() != "" {
			return o, errors.New("--bind 必须为 IPv4 或 IPv6 地址")
		}
		if o.Mode == ModeControl && o.Bind != "::1" && !(ip.Is4() && ip.IsLoopback()) {
			return o, errors.New("control 模式只允许监听回环地址")
		}
	}
	if o.EndpointHost != "" {
		if _, _, ok := hostAddress(o.EndpointHost); !ok {
			return o, errors.New("--endpoint-host 必须为主机名或 IP，不包含协议、路径或端口")
		}
	}
	return o, nil
}

var hexDigest = regexp.MustCompile(`^[0-9A-Fa-f]{64}$`)
var sshUser = regexp.MustCompile(`^[A-Za-z0-9_][A-Za-z0-9_.-]*$`)

// hostAddress accepts a hostname or IP (only IPv6 may use brackets), never a
// URI, zone identifier, port, shell metacharacter or OpenSSH option.
func hostAddress(s string) (host string, ipv6, ok bool) {
	bracketed := strings.HasPrefix(s, "[") && strings.HasSuffix(s, "]")
	host = s
	if bracketed {
		host = s[1 : len(s)-1]
	}
	if ip, err := netip.ParseAddr(host); err == nil && ip.Zone() == "" && (!bracketed || ip.Is6()) {
		return ip.String(), ip.Is6(), true
	}
	if strings.ContainsAny(host, ":[]/") || bracketed {
		return "", false, false
	}
	if _, err := client.NormalizeURL("http://" + host); err != nil || strings.TrimSpace(host) != host {
		return "", false, false
	}
	return host, false, true
}

func validDownloadURL(raw string) bool {
	if !printable(raw) || strings.ContainsFunc(raw, unicode.IsSpace) || strings.ContainsAny(raw, "#\\") {
		return false
	}
	u, err := url.Parse(raw)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || u.Host == "" {
		return false
	}
	_, err = client.NormalizeURL(u.Scheme + "://" + u.Host)
	return err == nil
}

func printable(s string) bool {
	return utf8.ValidString(s) && !strings.ContainsFunc(s, func(r rune) bool {
		return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) || r == '\u2028' || r == '\u2029'
	})
}

func (o Options) scriptArgs(jar string) []string {
	args := []string{"--mode", o.Mode}
	for _, p := range [][2]string{{"--jar", jar}, {"--url", o.URL}, {"--sha256", o.SHA256}, {"--root-dir", o.RootDir}, {"--bind", o.Bind}, {"--port", strconv.Itoa(o.Port)}, {"--endpoint-host", o.EndpointHost}, {"--install-dir", o.InstallDir}} {
		if p[1] != "" {
			args = append(args, p[0], p[1])
		}
	}
	if o.NoSystemd {
		args = append(args, "--no-systemd")
	}
	return args
}

func quote(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

func shellArgs(args []string) string {
	var b strings.Builder
	for i, arg := range args {
		if i != 0 {
			b.WriteByte(' ')
		}
		b.WriteString(quote(arg))
	}
	return b.String()
}
