// Package cli dispatches the storage console's command-line and interactive modes.
package cli

import (
	"context"
	"errors"
	"fmt"
	"io"
	"sort"
	"strconv"
	"strings"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
	"file-manager/console-linux/internal/version"
)

// Options contains the global options shared by all console modes.
type Options struct {
	Config, Profile string
	JSON            bool
}

// Mode handles an interactive console command such as gui or tui.
type Mode func(context.Context, Options, []string, io.Reader, io.Writer, io.Writer) error

// Run runs the non-interactive commands.
func Run(ctx context.Context, args []string, in io.Reader, out, errOut io.Writer) int {
	return Execute(ctx, args, in, out, errOut, nil)
}

// Execute dispatches a CLI command or a mode using the same global options.
func Execute(ctx context.Context, args []string, in io.Reader, out, errOut io.Writer, modes map[string]Mode) int {
	opts, args, err := parseGlobals(args)
	s := session{options: opts, in: in}
	if err != nil {
		return s.fail(errOut, err)
	}
	if len(args) == 0 || args[0] == "help" || args[0] == "--help" || args[0] == "-h" {
		return s.finish(errOut, writeHelp(out, modes))
	}
	if mode := modes[args[0]]; mode != nil {
		return s.finish(errOut, mode(ctx, opts, args[1:], in, out, errOut))
	}
	if len(args) == 1 && isGroup(args[0]) || slicesHaveHelp(args) {
		return s.finish(errOut, writeHelp(out, modes))
	}
	if args[0] == "agent" {
		return s.agent(ctx, args[1:], out, errOut)
	}
	result, err := s.run(ctx, args)
	if err != nil {
		return s.fail(errOut, err)
	}
	if !opts.JSON && (args[0] == "version" || args[0] == "--version") {
		_, err = fmt.Fprintln(out, version.Release)
	} else {
		err = s.writeResult(out, result)
	}
	if err == nil && s.cleartext {
		fmt.Fprintln(errOut, "明文 HTTP（无 TLS）：仅限隔离可信内网，令牌和数据未加密。")
	}
	return s.finish(errOut, err)
}

type session struct {
	options   Options
	in        io.Reader
	secrets   []string
	cleartext bool
}

func (s *session) run(ctx context.Context, args []string) (any, error) {
	switch args[0] {
	case "version", "--version":
		if len(args) != 1 {
			return nil, usageError("version 不接受附加参数")
		}
		return map[string]any{"version": version.Release}, nil
	case "profile":
		return s.manageProfile(ctx, args[1:])
	}
	key, rest := args[0], args[1:]
	if isGroup(key) {
		if len(rest) == 0 {
			return nil, usageError("缺少子命令；请查看 --help")
		}
		key, rest = key+" "+rest[0], rest[1:]
	}
	spec, ok := commands[key]
	if !ok {
		return nil, usageError("未知命令；请查看 --help")
	}
	params, err := s.params(spec, rest)
	if err != nil {
		return nil, err
	}
	store := profile.Store{Path: s.options.Config}
	p, err := s.selectedProfile(store, "")
	if err != nil {
		return nil, err
	}
	s.secrets = append(s.secrets, p.Token)
	c, err := client.New(p.URL, p.Token, p.Pin)
	if err != nil {
		return nil, err
	}
	defer c.Close()
	s.cleartext = strings.HasPrefix(p.URL, "http://")
	if key == "status" {
		return s.status(ctx, c, p)
	}
	body, err := c.Call(ctx, spec.op, params)
	if err != nil {
		return nil, err
	}
	return decode(body)
}

func (s *session) selectedProfile(store profile.Store, name string) (profile.Profile, error) {
	if name == "" {
		name = s.options.Profile
	}
	return store.Get(name)
}

func agentInfo(ctx context.Context, c *client.Client) (map[string]any, error) {
	infoRaw, err := c.Call(ctx, "info", client.Params{})
	if err != nil {
		return nil, err
	}
	infoData, err := decode(infoRaw)
	if err != nil {
		return nil, err
	}
	info, ok := infoData.(map[string]any)
	if !ok || info["controlMode"] != "online" && info["controlMode"] != "offline" {
		return nil, errors.New("Agent 返回的身份信息无效")
	}
	return info, nil
}

func (s *session) status(ctx context.Context, c *client.Client, p profile.Profile) (any, error) {
	info, err := agentInfo(ctx, c)
	if err != nil {
		return nil, err
	}
	// A successful authorized HTTPS request was gated by the stored pin.
	// Never substitute the fingerprint declared in the response body.
	info["tlsFingerprint"] = nil
	info["transport"], info["tlsEnabled"] = "http", false
	if strings.HasPrefix(p.URL, "https://") {
		info["transport"], info["tlsEnabled"] = "https", true
		pin, err := client.NormalizePin(p.Pin)
		if err != nil {
			return nil, err
		}
		info["tlsFingerprint"] = pin
	}
	info["health"], info["healthError"] = nil, nil
	health, err := c.Call(ctx, "health", client.Params{})
	if err != nil {
		var api *client.APIError
		if info["controlMode"] == "offline" && errors.As(err, &api) && api.Status == 503 {
			info["healthError"] = map[string]any{"status": api.Status, "message": api.Message}
			return info, nil
		}
		return nil, err
	}
	info["health"], err = decode(health)
	return info, err
}

func parseGlobals(args []string) (Options, []string, error) {
	var opts Options
	rest := make([]string, 0, len(args))
	seen := make(map[string]bool)
	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "--" {
			rest = append(rest, args[i:]...)
			break
		}
		name, val, withValue := strings.Cut(a, "=")
		if name != "--json" && name != "--config" && name != "--profile" {
			rest = append(rest, a)
			continue
		}
		if seen[name] {
			return opts, nil, usageError(name + " 不能重复")
		}
		seen[name] = true
		if name == "--json" {
			opts.JSON = true
			if withValue {
				jsonOutput, err := strconv.ParseBool(val)
				if err != nil {
					return opts, nil, usageError("--json 需要布尔值")
				}
				opts.JSON = jsonOutput
			}
			continue
		}
		if !withValue {
			if i+1 == len(args) || strings.HasPrefix(args[i+1], "--") {
				return opts, nil, usageError(name + " 缺少参数值")
			}
			i++
			val = args[i]
		}
		if strings.TrimSpace(val) == "" {
			return opts, nil, usageError(name + " 缺少参数值")
		}
		if name == "--config" {
			opts.Config = val
		} else {
			opts.Profile = val
		}
	}
	return opts, rest, nil
}

func isGroup(name string) bool {
	switch name {
	case "profile", "agent", "datasource", "zone", "fs", "replica", "replication":
		return true
	}
	return false
}

func slicesHaveHelp(args []string) bool {
	for _, a := range args {
		if a == "--" {
			return false
		}
		if a == "--help" || a == "-h" {
			return true
		}
	}
	return false
}

func writeHelp(w io.Writer, modes map[string]Mode) error {
	_, err := io.WriteString(w, `用法：fmctl [全局选项] 命令 [子命令] [参数]
全局选项（可放在任意位置）：--config 文件  --profile 名称  --json

profile list
profile add [名称 | --name 名称] --url URL (--token-stdin | --token-env 变量名)
profile remove | trust-pin | reset-pin [名称]
  trust-pin --pin 指纹：先通过可信渠道核对 SHA-256 指纹，再显式提供它；省略 --pin 仅报告指纹。
  如已信任指纹但服务器换证，需要先显式执行 reset-pin。
status | ping | info | health | version

agent install --ssh [用户@]主机 (--jar 本地文件 | --url 目标机可访问的URL)
  SSH 默认验证已知主机密钥，支持 --ssh-port 22 --ssh-key 本地私钥
  --ssh-bin ssh --scp-bin scp --sudo（须免密）
  --auto-register（control：--profile-name 名称；data：--profile 主档案 --datasource-name 名称）
agent install-cmd [--script-url 可信HTTPS脚本URL] [--jar 目标机文件 | --url URL] [--sudo]
  离线请在目标机的 install-agent.sh 同目录执行；省略 JAR 来源时查找同目录版本化 JAR。
  安装通用选项：--mode data|control --sha256 摘要 --root-dir 目标机目录 --bind IP
  --port 19091 --endpoint-host 主机 --install-dir 目标机目录 --no-systemd
  安装结果不打印 Token；control 仅监听远端回环，外部访问须用 SSH 转发或受信代理。

datasource list | create | test
 datasource get | update | delete | scan | toggle | default [--id] 数据源ID
zone list | create
 zone update | delete [--id] 文件区ID；delete 默认保留数据，仅 --delete-data 删除数据。
 zone import [--datasource-id] 数据源ID
fs browse [--path 路径]
replica overview
 replica list | bind | tasks | retry-dead | reconcile [--zone-id] 文件区ID
 replica update | unbind | recover [--zone-id] 文件区ID [--replica-id] 副本ID

JSON 请求体：--data '对象' 或 --file 文件，值为 - 时从标准输入读取。
 含凭据的请求请用 --file - 或受保护的文件，避免把凭据放入命令行或 Shell 历史。
 toggle 可用 --enabled=true 或 --enabled=false 代替请求体。
 tasks 可选 --status 状态 --page 0 --size 20。
 recover 可用 --verify-sha256（默认 true）或请求体，另可成对提供
   --expected-datasource-id 与 --expected-physical-name。
`)
	if err != nil || len(modes) == 0 {
		return err
	}
	keys := make([]string, 0, len(modes))
	for name := range modes {
		keys = append(keys, name)
	}
	sort.Strings(keys)
	_, err = fmt.Fprintf(w, "\n交互模式：%s\n", strings.Join(keys, " | "))
	return err
}
