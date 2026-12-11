package gui

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/installer"
	"file-manager/console-linux/internal/profile"
)

type agentInstaller interface {
	Install(context.Context, installer.Options, func(string)) (installer.Result, error)
}

// This is the public API allowlist, not installer.Options: no executable or
// installation script overrides, even if more installer fields are added.
type agentInstallRequest struct {
	SSH             string `json:"ssh"`
	SSHPort         int    `json:"sshPort"`
	SSHKey          string `json:"sshKey"`
	Sudo            bool   `json:"sudo"`
	Mode            string `json:"mode"`
	Jar             string `json:"jar"`
	URL             string `json:"url"`
	SHA256          string `json:"sha256"`
	RootDir         string `json:"rootDir"`
	Bind            string `json:"bind"`
	Port            int    `json:"port"`
	EndpointHost    string `json:"endpointHost"`
	InstallDir      string `json:"installDir"`
	NoSystemd       bool   `json:"noSystemd"`
	AutoRegister    bool   `json:"autoRegister"`
	Profile         string `json:"profile"`
	Revision        string `json:"revision"`
	ReplaceRevision string `json:"replaceRevision"`
	ProfileName     string `json:"profileName"`
	DatasourceName  string `json:"datasourceName"`
}

func (r agentInstallRequest) options() installer.Options {
	return installer.Options{
		SSH: strings.TrimSpace(r.SSH), SSHPort: r.SSHPort, SSHKey: strings.TrimSpace(r.SSHKey), Sudo: r.Sudo,
		Mode: r.Mode, Jar: strings.TrimSpace(r.Jar), URL: strings.TrimSpace(r.URL), SHA256: strings.TrimSpace(r.SHA256),
		RootDir: strings.TrimSpace(r.RootDir), Bind: strings.TrimSpace(r.Bind), Port: r.Port,
		EndpointHost: strings.TrimSpace(r.EndpointHost), InstallDir: strings.TrimSpace(r.InstallDir), NoSystemd: r.NoSystemd,
	}
}

type installRegistration struct {
	Status  string `json:"status"`
	Message string `json:"message"`
}

type agentInstallView struct {
	Installed    bool                `json:"installed"`
	Message      string              `json:"message"`
	Endpoint     string              `json:"endpoint,omitempty"`
	Registration installRegistration `json:"registration"`
	Logs         []string            `json:"logs"`
}

func (s *console) serveAgentInstall(w http.ResponseWriter, r *http.Request, manual bool) {
	var req agentInstallRequest
	if !readJSON(w, r, &req) {
		return
	}
	opts := req.options()
	if opts.Mode != installer.ModeData && opts.Mode != installer.ModeControl {
		writeError(w, http.StatusBadRequest, "invalid_install_options", "请选择 data 或 control 安装模式。")
		return
	}
	if (opts.Jar == "") == (opts.URL == "") {
		writeError(w, http.StatusBadRequest, "invalid_install_options", "请选择 JAR 文件路径或内网 JAR 下载 URL，不能同时提供。")
		return
	}
	// Package URLs can be echoed in a command. Only accept URLs without
	// credential-bearing components, including query strings.
	if opts.URL != "" {
		u, err := url.Parse(opts.URL)
		if err != nil || u.User != nil || strings.ContainsAny(opts.URL, "?#") {
			writeError(w, http.StatusBadRequest, "invalid_install_options", "JAR 下载 URL 不得包含用户名、密码、查询参数或片段。")
			return
		}
	}
	command, err := installer.ManualCommand(opts) // validates common installer arguments without I/O
	if err != nil {
		// ManualCommand only returns fixed validation messages.
		writeError(w, http.StatusBadRequest, "invalid_install_options", err.Error())
		return
	}
	if manual {
		if installHasSecret(command, s.session, s.proof, s.csrf) {
			writeError(w, http.StatusBadRequest, "invalid_install_options", "命令参数含有本机控制台凭据，已阻止生成。")
			return
		}
		writeJSON(w, http.StatusOK, struct {
			Command string `json:"command"`
		}{command})
		return
	}
	if opts.SSH == "" {
		writeError(w, http.StatusBadRequest, "invalid_install_options", "请填写 SSH 目标。")
		return
	}
	var controlExpectation *installer.ProfileExpectation
	if req.AutoRegister && opts.Mode == installer.ModeControl {
		name := strings.TrimSpace(req.ProfileName)
		if name == "" {
			writeError(w, http.StatusBadRequest, "invalid_install_options", "请填写 control 回填的主机档案名称。")
			return
		}
		controlExpectation, err = s.controlInstallExpectation(name, req.ReplaceRevision)
		if errors.Is(err, profile.ErrProfileChanged) {
			writeError(w, http.StatusConflict, "install_profile_confirmation_required", "同名档案未经确认或档案已变化，未开始安装。请刷新主机档案并确认更新。")
			return
		}
		if err != nil {
			writeError(w, http.StatusInternalServerError, "profile_store", "无法读取本机主机档案，未开始安装。")
			return
		}
	}
	s.runAgentInstall(w, r, req, opts, controlExpectation)
}

// No revision authorizes creation only; a revision authorizes replacing
// only the identical profile the user confirmed. Register applies this
// expectation atomically after the SSH operation.
func (s *console) controlInstallExpectation(name, revision string) (*installer.ProfileExpectation, error) {
	p, err := s.store.Get(name)
	if errors.Is(err, profile.ErrNotFound) || errors.Is(err, profile.ErrNoProfiles) {
		if revision != "" {
			return nil, profile.ErrProfileChanged
		}
		return &installer.ProfileExpectation{}, nil
	}
	if err != nil {
		return nil, err
	}
	if revision == "" || !secureEqual(revision, s.profileRevision(p)) {
		return nil, profile.ErrProfileChanged
	}
	return &installer.ProfileExpectation{Profile: &p}, nil
}

func (s *console) runAgentInstall(w http.ResponseWriter, r *http.Request, req agentInstallRequest, opts installer.Options, controlExpectation *installer.ProfileExpectation) {
	reg := installer.RegistrationOptions{
		Config: s.store.Path, ProfileName: strings.TrimSpace(req.ProfileName), DatasourceName: strings.TrimSpace(req.DatasourceName),
		ExpectedControl: controlExpectation,
	}
	if req.AutoRegister && opts.Mode == installer.ModeData && req.Profile != "" {
		// The page sends the connected profile's revision. Resolve the exact
		// snapshot before starting SSH and do not read it again at registration.
		s.profilesMu.Lock()
		target, err := s.profileForRevision(req.Profile, req.Revision)
		s.profilesMu.Unlock()
		if err == nil && agentInstallMainIsOnline(r.Context(), target) {
			reg.Target = &target
		}
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Minute)
	defer cancel()
	view := agentInstallView{Registration: installRegistration{"skipped", ""}, Logs: []string{"开始远程安装。"}}
	impl := s.installer
	if impl == nil {
		impl = installer.Installer{}
	}
	result, err := impl.Install(ctx, opts, func(line string) {
		// Never expose raw remote output, even if a future installer sends it
		// to this callback. Only fixed progress messages can reach the page.
		switch line {
		case "通过 SSH 创建私有临时目录", "通过 SCP 上传内嵌安装脚本", "通过 SCP 上传本地 Agent JAR",
			"执行远端安装脚本，等待 Agent 就绪", "清理远端临时安装文件", "未能确认远端临时文件已清理", "Agent 安装完成":
			view.Logs = append(view.Logs, line)
		}
	})
	if err != nil || !result.OK || result.Mode != opts.Mode {
		view.Message = "安装未成功。请根据进度检查 SSH 指纹和认证、安装包及远端服务；重试前请核对目标主机状态。"
		switch {
		case errors.Is(err, installer.ErrOpenSSHUnavailable):
			view.Message = "本机缺少 OpenSSH 的 ssh 或 scp。请安装 OpenSSH 客户端，或选择「生成手动命令」。"
		case errors.Is(err, context.DeadlineExceeded):
			view.Message = "等待安装结果超时。请先核对目标主机状态，不要直接重试。"
		}
		if req.AutoRegister {
			view.Registration.Message = "安装未确认成功，未进行自动回填。"
		}
		writeJSON(w, http.StatusOK, view)
		return
	}

	view.Installed, view.Message = true, "Agent 安装成功。"
	secrets := []string{result.AdminToken, result.DataToken, s.session, s.proof, s.csrf}
	if reg.Target != nil {
		secrets = append(secrets, reg.Target.Token)
	}
	if endpoint, err := client.NormalizeURL(result.Endpoint); err == nil && !installHasSecret(endpoint, secrets...) {
		view.Endpoint = endpoint
	}
	if req.AutoRegister {
		if view.Endpoint == "" {
			view.Registration = installRegistration{"failed", "回填失败：安装结果未提供可安全显示的 Agent 地址。"}
		} else {
			view.Registration = registerInstalledAgent(ctx, reg, opts, result)
			if opts.Mode == installer.ModeControl && view.Registration.Status == "succeeded" {
				u, _ := url.Parse(view.Endpoint) // The displayed endpoint was already validated.
				if host := u.Hostname(); host == "localhost" || net.ParseIP(host).IsLoopback() {
					view.Registration.Message += " 此地址是回环地址；连接前请配置 SSH 端口转发或可信代理。"
				}
			}
		}
		view.Logs = append(view.Logs, view.Registration.Message)
	} else {
		view.Registration.Message = "未启用自动回填。"
	}
	writeJSON(w, http.StatusOK, view)
}

func registerInstalledAgent(ctx context.Context, reg installer.RegistrationOptions, opts installer.Options, result installer.Result) installRegistration {
	if opts.Mode == installer.ModeControl {
		_, err := installer.Register(ctx, result, reg)
		switch {
		case errors.Is(err, profile.ErrProfileChanged):
			return installRegistration{"failed", "回填未执行：同名主机档案在安装期间发生变化，已保留现有档案。"}
		case err != nil:
			return installRegistration{"failed", "回填失败：无法保存本机主机档案。请检查档案文件与权限。"}
		default:
			return installRegistration{"succeeded", "已保存到本机主机档案。"}
		}
	}
	if reg.Target == nil {
		return installRegistration{"failed", "回填失败：安装开始时没有可用的在线主节点档案。"}
	}
	if reg.DatasourceName == "" {
		reg.DatasourceName = opts.SSH
		if _, host, found := strings.Cut(opts.SSH, "@"); found {
			reg.DatasourceName = host
		}
	}
	outcome, err := installer.Register(ctx, result, reg)
	if outcome.DatasourceID != "" && err != nil {
		return installRegistration{"partial", "已创建远程数据源，但连通性测试未通过。请检查 Agent 地址和网络后重测。"}
	}
	if err != nil {
		return installRegistration{"failed", "回填失败：主节点未确认创建远程数据源。请先检查数据源列表，避免重复创建。"}
	}
	return installRegistration{"succeeded", "已注册为主节点的数据源，连通性测试通过。"}
}

func agentInstallMainIsOnline(ctx context.Context, target profile.Profile) bool {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	c, err := client.New(target.URL, target.Token, target.Pin)
	if err != nil {
		return false
	}
	defer c.Close()
	body, err := c.Info(ctx)
	var info struct{ MainServerOnline bool }
	return err == nil && json.Unmarshal(body, &info) == nil && info.MainServerOnline
}

func installHasSecret(text string, secrets ...string) bool {
	text = strings.ToLower(text)
	for _, secret := range secrets {
		if secret != "" && strings.Contains(text, strings.ToLower(secret)) {
			return true
		}
	}
	return false
}
