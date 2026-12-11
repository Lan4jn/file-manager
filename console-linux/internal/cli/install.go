package cli

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"strings"
	"time"

	"file-manager/console-linux/internal/installer"
	"file-manager/console-linux/internal/profile"
)

func (s *session) agent(ctx context.Context, args []string, out, errOut io.Writer) int {
	return s.runAgent(ctx, args, out, errOut, installer.Installer{})
}

func (s *session) runAgent(ctx context.Context, args []string, out, errOut io.Writer, deploy installer.Installer) int {
	if len(args) == 0 || (args[0] != "install" && args[0] != "install-cmd") {
		return s.fail(errOut, usageError("agent 只支持 install 或 install-cmd"))
	}
	manual := args[0] == "install-cmd"
	var o installer.Options
	reg := installer.RegistrationOptions{Config: s.options.Config, Profile: s.options.Profile}
	var autoRegister bool
	fs := flag.NewFlagSet(args[0], flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	fs.StringVar(&o.Mode, "mode", installer.ModeData, "")
	fs.StringVar(&o.Jar, "jar", "", "")
	fs.StringVar(&o.URL, "url", "", "")
	fs.StringVar(&o.SHA256, "sha256", "", "")
	fs.StringVar(&o.RootDir, "root-dir", "", "")
	fs.StringVar(&o.Bind, "bind", "", "")
	fs.IntVar(&o.Port, "port", 19091, "")
	fs.StringVar(&o.EndpointHost, "endpoint-host", "", "")
	fs.StringVar(&o.InstallDir, "install-dir", "", "")
	fs.BoolVar(&o.NoSystemd, "no-systemd", false, "")
	fs.BoolVar(&o.Sudo, "sudo", false, "")
	if manual {
		fs.StringVar(&o.ScriptURL, "script-url", "", "")
	} else {
		fs.StringVar(&o.SSH, "ssh", "", "")
		fs.IntVar(&o.SSHPort, "ssh-port", 22, "")
		fs.StringVar(&o.SSHKey, "ssh-key", "", "")
		fs.StringVar(&o.SSHBin, "ssh-bin", "", "")
		fs.StringVar(&o.SCPBin, "scp-bin", "", "")
		fs.BoolVar(&autoRegister, "auto-register", false, "")
		fs.StringVar(&reg.ProfileName, "profile-name", "", "")
		fs.StringVar(&reg.DatasourceName, "datasource-name", "", "")
	}
	if err := fs.Parse(args[1:]); err != nil || fs.NArg() != 0 {
		// flag errors quote invalid values; they may contain sensitive strings.
		return s.fail(errOut, usageError("Agent 安装参数无效；请查看 fmctl --help"))
	}
	if o.Port < 1 || o.Port > 65535 || !manual && (o.SSHPort < 1 || o.SSHPort > 65535) {
		return s.fail(errOut, usageError("--port 与 --ssh-port 必须介于 1 和 65535"))
	}
	if manual {
		cmd, err := installer.ManualCommand(o)
		if err != nil {
			return s.fail(errOut, usageError(err.Error()))
		}
		if o.ScriptURL != "" {
			fmt.Fprintln(errOut, "仅使用可信脚本地址，优先使用可信 HTTPS；在线脚本将以所选权限运行。")
		}
		if s.options.JSON {
			err = json.NewEncoder(out).Encode(map[string]string{"command": cmd})
		} else {
			_, err = fmt.Fprintln(out, cmd)
		}
		return s.finish(errOut, err)
	}
	if strings.TrimSpace(o.SSH) == "" {
		return s.fail(errOut, usageError("agent install 需要 --ssh；生成手动命令请使用 agent install-cmd"))
	}
	if o.Mode != installer.ModeControl && o.Mode != installer.ModeData {
		return s.fail(errOut, usageError("--mode 只支持 data 或 control"))
	}
	if !autoRegister && (reg.ProfileName != "" || reg.DatasourceName != "") {
		return s.fail(errOut, usageError("--profile-name 和 --datasource-name 仅用于 --auto-register"))
	}
	if autoRegister {
		switch o.Mode {
		case installer.ModeControl:
			if strings.TrimSpace(reg.ProfileName) == "" || reg.DatasourceName != "" {
				return s.fail(errOut, usageError("control 自动回填需要 --profile-name，不支持 --datasource-name"))
			}
		case installer.ModeData:
			if strings.TrimSpace(reg.DatasourceName) == "" || reg.ProfileName != "" {
				return s.fail(errOut, usageError("data 自动回填需要 --datasource-name，不支持 --profile-name"))
			}
			// Snapshot the existing main profile before the install, not after it.
			p, err := s.selectedProfile(profile.Store{Path: reg.Config}, reg.Profile)
			if err != nil {
				return s.fail(errOut, err)
			}
			s.secrets = append(s.secrets, p.Token)
			reg.Target = &p
		}
	}
	var progress func(string)
	if !s.options.JSON {
		progress = func(line string) { fmt.Fprintln(errOut, line) }
	}
	installCtx, cancel := context.WithTimeout(ctx, 15*time.Minute)
	r, err := deploy.Install(installCtx, o, progress)
	cancel()
	if err != nil {
		return s.fail(errOut, err)
	}
	s.secrets = append(s.secrets, r.AdminToken, r.DataToken)
	result := map[string]any{
		"ok": true, "installed": true, "action": r.Action, "mode": r.Mode, "endpoint": r.Endpoint,
		"tlsEnabled": r.TLSEnabled, "certSha256": r.CertSHA256, "version": r.Version,
		"installDir": r.InstallDir, "rootDir": r.RootDir, "serviceName": r.ServiceName,
	}
	if !r.TLSEnabled && r.Mode == installer.ModeData {
		result["warning"] = "明文 HTTP（无 TLS）：仅限隔离可信内网，令牌和数据未加密。"
	}
	if r.Mode == installer.ModeControl {
		result["warning"] = "control 只在目标机器监听回环；从外部使用须配置 SSH 转发或受信代理。"
	}
	const recoveryHint = "凭据保存在目标机安装目录的 data 下：agent.token（data 模式还有 agent-data.token）。请勿公开。"
	if !autoRegister {
		result["recoveryHint"] = recoveryHint
		return s.finish(errOut, s.writeResult(out, result))
	}
	if progress != nil {
		progress("回填 Agent 安装结果")
	}
	registered, regErr := installer.Register(ctx, r, reg)
	result["ok"], result["registered"] = regErr == nil, regErr == nil
	if registered.ProfileName != "" {
		result["profileName"] = registered.ProfileName
	}
	if registered.DatasourceID != "" {
		result["datasourceId"] = registered.DatasourceID
	}
	if regErr != nil {
		result["registrationError"] = regErr.Error()
		result["recoveryHint"] = recoveryHint
	}
	if err = s.writeResult(out, result); err != nil {
		return s.fail(errOut, err)
	}
	if regErr != nil {
		return s.fail(errOut, commandError{"registration_failed", "Agent 已安装但自动回填未完成；请勿重复安装。"})
	}
	return 0
}
