// Package installer deploys the project's Agent through already trusted SSH
// hosts and prepares equivalent manual commands for Linux targets.
package installer

import (
	"bytes"
	"context"
	_ "embed"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

//go:embed install-agent.sh
var installScript []byte

const remotePrefix = "/tmp/fm-agent-install."

var remotePath = regexp.MustCompile(`^/tmp/fm-agent-install\.[A-Za-z0-9]{6}$`)

// ErrOpenSSHUnavailable indicates that a required local SSH/SCP binary was
// not found or executable; callers can offer ManualCommand as an alternative.
var ErrOpenSSHUnavailable = errors.New("无法使用本机 OpenSSH；请安装客户端或使用 fmctl agent install-cmd 生成手动安装命令")

// Executor runs a local executable directly (never through a local shell).
// dir, when set, is the working directory; stdout and stderr stay separate.
type Executor interface {
	Run(ctx context.Context, dir, name string, args ...string) (stdout, stderr string, err error)
}

// Installer uses the system ssh and scp unless an Executor is supplied.
type Installer struct{ Executor Executor }

// Install deploys the embedded script to a known SSH host. The progress
// callback receives only fixed messages, never raw output or credentials.
func (i Installer) Install(ctx context.Context, opts Options, log func(string)) (Result, error) {
	o, err := normalizeOptions(opts, false)
	if err != nil {
		return Result{}, err
	}
	login, copyLogin, ok := sshTargets(o.SSH)
	if !ok {
		return Result{}, errors.New("--ssh 必须是主机/IP 或 user@主机/IP，端口请单独指定")
	}
	if err := ctx.Err(); err != nil {
		return Result{}, err
	}
	if o.Jar != "" {
		o.Jar, err = filepath.Abs(o.Jar)
		if err != nil {
			return Result{}, errors.New("无法定位本地 Agent JAR")
		}
		info, err := os.Stat(o.Jar)
		if err != nil || !info.Mode().IsRegular() || info.Size() == 0 {
			return Result{}, errors.New("本地 Agent JAR 不存在、为空或不是普通文件")
		}
	}
	sshBin, err := executable(o.SSHBin, "ssh")
	if err != nil {
		return Result{}, err
	}
	scpBin, err := executable(o.SCPBin, "scp")
	if err != nil {
		return Result{}, err
	}
	runner := i.Executor
	if runner == nil {
		if sshBin, err = exec.LookPath(sshBin); err != nil {
			return Result{}, fmt.Errorf("缺少可执行的 SSH：%w", ErrOpenSSHUnavailable)
		}
		if scpBin, err = exec.LookPath(scpBin); err != nil {
			return Result{}, fmt.Errorf("缺少可执行的 SCP：%w", ErrOpenSSHUnavailable)
		}
		runner = localExecutor{}
	}
	sshBase := []string{"-T", "-p", strconv.Itoa(o.SSHPort), "-o", "ClearAllForwardings=yes", "-o", "PermitLocalCommand=no"}
	scpBase := []string{"-P", strconv.Itoa(o.SSHPort)}
	if o.SSHBin != "" {
		scpBase = append(scpBase, "-S", sshBin)
	}
	common := []string{"-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ControlPath=none", "-o", "ConnectTimeout=10"}
	if o.SSHKey != "" {
		key, err := filepath.Abs(o.SSHKey)
		if err != nil {
			return Result{}, errors.New("无法定位本地 SSH 私钥")
		}
		common = append(common, "-i", key)
	}
	sshBase = append(append(sshBase, common...), "--", login)
	scpBase = append(append(scpBase, common...), "--")

	localDir, err := os.MkdirTemp("", "fm-agent-install-*")
	if err != nil {
		return Result{}, errors.New("无法创建本地临时目录")
	}
	defer os.RemoveAll(localDir)
	if os.WriteFile(filepath.Join(localDir, "install-agent.sh"), installScript, 0600) != nil {
		return Result{}, errors.New("无法保存内嵌安装脚本")
	}

	ssh := func(ctx context.Context, command string) (string, string, error) {
		return runner.Run(ctx, "", sshBin, append(sshBase, command)...)
	}
	scp := func(dir, source, dest string) error {
		// ./ disambiguates colons and leading dashes in paths on all clients,
		// including drive-letter paths on Windows (passed as cwd, not as source).
		_, _, err := runner.Run(ctx, dir, scpBin, append(scpBase, "./"+source, copyLogin+":"+dest)...)
		return err
	}
	progress := func(stage string) {
		if log != nil {
			log(stage)
		}
	}
	progress("通过 SSH 创建私有临时目录")
	stdout, _, runErr := ssh(ctx, "umask 077; mktemp -d "+quote(remotePrefix+"XXXXXX"))
	remoteDir := strings.TrimSuffix(stdout, "\n")
	if remoteDir != stdout {
		remoteDir = strings.TrimSuffix(remoteDir, "\r")
	}
	if !remotePath.MatchString(remoteDir) {
		if runErr != nil {
			return Result{}, phaseError(ctx, "无法通过 SSH 创建远端临时目录；请检查主机密钥、认证和远端权限")
		}
		return Result{}, phaseError(ctx, "SSH 未返回有效的私有临时目录")
	}
	success := false
	cleanup := "rm -rf -- " + quote(remoteDir)
	defer func() {
		if !success {
			progress("清理远端临时安装文件")
			cleanCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 12*time.Second)
			defer cancel()
			if _, _, err := ssh(cleanCtx, cleanup); err != nil {
				progress("未能确认远端临时文件已清理")
			}
		}
	}()
	if runErr != nil || ctx.Err() != nil {
		return Result{}, phaseError(ctx, "远端临时目录创建失败")
	}

	remoteScript := remoteDir + "/install-agent.sh"
	progress("通过 SCP 上传内嵌安装脚本")
	if err := scp(localDir, "install-agent.sh", remoteScript); err != nil {
		return Result{}, phaseError(ctx, "安装脚本上传失败；请检查 SCP 和远端写入权限")
	}
	remoteJar := ""
	if o.Jar != "" {
		remoteJar = remoteDir + "/agent.jar"
		progress("通过 SCP 上传本地 Agent JAR")
		if err := scp(filepath.Dir(o.Jar), filepath.Base(o.Jar), remoteJar); err != nil {
			return Result{}, phaseError(ctx, "Agent JAR 上传失败；请检查本地文件和远端剩余空间")
		}
	}
	command := "trap " + quote(cleanup) + " 0; trap 'exit 129' HUP; trap 'exit 130' INT; trap 'exit 143' TERM; "
	if o.Sudo {
		command += "sudo -n -- "
	}
	command += "bash -- " + quote(remoteScript) + " " + shellArgs(append(o.scriptArgs(remoteJar), "--json-result"))
	progress("执行远端安装脚本，等待 Agent 就绪")
	stdout, stderr, err := ssh(ctx, command)
	if err != nil || ctx.Err() != nil {
		return Result{}, phaseError(ctx, installFailure(stderr))
	}
	r, err := parseResult(stdout, o.Mode)
	if err != nil {
		return Result{}, err
	}
	success = true
	progress("Agent 安装完成")
	return r, nil
}

func sshTargets(target string) (login, scp string, ok bool) {
	user, host, hasUser := strings.Cut(target, "@")
	if hasUser {
		if !sshUser.MatchString(user) {
			return "", "", false
		}
		user += "@"
	} else {
		host, user = user, ""
	}
	host, ipv6, ok := hostAddress(host)
	if !ok {
		return "", "", false
	}
	if ipv6 {
		return user + host, user + "[" + host + "]", true
	}
	return user + host, user + host, true
}

func executable(name, fallback string) (string, error) {
	if name == "" {
		return fallback, nil
	}
	if strings.ContainsRune(name, '/') || strings.ContainsRune(name, filepath.Separator) || filepath.VolumeName(name) != "" {
		abs, err := filepath.Abs(name)
		if err != nil {
			return "", errors.New("无法定位 SSH/SCP 程序")
		}
		return abs, nil
	}
	return name, nil
}

func phaseError(ctx context.Context, message string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	return errors.New(message)
}

func installFailure(stderr string) string {
	// Startup logs can contain token values before the result exists or on
	// failure. Only exact, closed-list diagnostics from the script may escape.
	for line := range strings.SplitSeq(stderr, "\n") {
		switch strings.TrimSuffix(line, "\r") {
		case "错误：需要 Java 17 或更新版本。可通过 --java-bin 指定 Java。":
			return "远端安装失败：需要 Java 17 或更新版本"
		case "错误：管理 systemd 服务需要 root；也可用 --no-systemd 在当前用户下运行":
			return "远端安装失败：systemd 需要 root；可使用 --sudo（须免密）或 --no-systemd"
		case "错误：systemd 不可用；请使用 --no-systemd":
			return "远端安装失败：systemd 不可用，请使用 --no-systemd"
		case "错误：SHA-256 校验失败，未修改安装":
			return "远端安装失败：JAR SHA-256 校验失败，未修改安装"
		case "错误：下载 JAR 失败":
			return "远端安装失败：目标机器无法下载 JAR"
		case "错误：已有 Agent 安装，请使用 --upgrade":
			return "远端安装失败：已有 Agent 安装"
		case "错误：Agent 未就绪；请检查日志，可卸载或用 --upgrade 重试":
			return "远端安装失败：Agent 未就绪，请在目标机检查服务日志（日志可能含凭据）"
		}
	}
	return "远端安装失败；请检查 SSH 权限、免密 sudo 配置或目标机上的 Agent 服务"
}

type localExecutor struct{}

func (localExecutor) Run(ctx context.Context, dir, name string, args ...string) (string, string, error) {
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.Dir = dir
	cmd.WaitDelay = 2 * time.Second
	var stdout, stderr boundedOutput
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	err := cmd.Run()
	if err == nil && stdout.truncated {
		err = errors.New("SSH 标准输出超过限制")
	}
	return stdout.buf.String(), stderr.buf.String(), err
}

type boundedOutput struct {
	buf       bytes.Buffer
	truncated bool
}

func (b *boundedOutput) Write(p []byte) (int, error) {
	const outputLimit = 128 << 10
	n := min(len(p), outputLimit-b.buf.Len())
	b.truncated = b.truncated || n < len(p)
	_, _ = b.buf.Write(p[:n])
	return len(p), nil
}
