package cli

import (
	"bufio"
	"context"
	"errors"
	"io"
	"os"
	"strings"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
)

func (s *session) manageProfile(ctx context.Context, args []string) (any, error) {
	if len(args) == 0 {
		return nil, usageError("缺少 profile 子命令")
	}
	action := args[0]
	values, booleans := "", ""
	switch action {
	case "list":
	case "add":
		values, booleans = "name url token-env", "token-stdin"
	case "remove", "reset-pin":
		values = "name"
	case "trust-pin":
		values = "name pin"
	default:
		return nil, usageError("未知 profile 子命令；请查看 --help")
	}
	a, err := parseArgs(args[1:], values, booleans)
	if err != nil {
		return nil, err
	}
	name := ""
	if action != "list" {
		name, err = a.operand("name", "", false)
		if err != nil {
			return nil, err
		}
		if name != "" && s.options.Profile != "" && name != s.options.Profile {
			return nil, usageError("档案名称与 --profile 不一致")
		}
	}
	if len(a.words) != 0 {
		return nil, usageError("profile 命令参数过多；请查看 --help")
	}
	store := profile.Store{Path: s.options.Config}
	if action == "list" {
		list, err := store.List()
		if err != nil {
			return nil, err
		}
		rows := make([]any, 0, len(list))
		for _, p := range list {
			s.secrets = append(s.secrets, p.Token)
			rows = append(rows, map[string]any{"name": p.Name, "url": p.URL, "pin": p.Pin})
		}
		return rows, nil
	}
	if action == "add" {
		if name == "" {
			name = s.options.Profile
		}
		if strings.TrimSpace(name) == "" || a.flags["url"] == "" {
			return nil, usageError("缺少档案名称或 --url")
		}
		token, err := s.readToken(a.flags["token-stdin"] == "true", a.flags["token-env"])
		if err != nil {
			return nil, err
		}
		s.secrets = append(s.secrets, token)
		if err := store.Add(profile.Profile{Name: name, URL: a.flags["url"], Token: token}); err != nil {
			return nil, err
		}
		return map[string]any{"name": name, "added": true}, nil
	}
	p, err := s.selectedProfile(store, name)
	if err != nil {
		return nil, err
	}
	s.secrets = append(s.secrets, p.Token)
	switch action {
	case "remove":
		return map[string]any{"name": p.Name, "removed": true}, store.Remove(p.Name)
	case "reset-pin":
		return map[string]any{"name": p.Name, "reset": true}, store.SetPin(p.Name, "")
	case "trust-pin":
		return trustPin(ctx, store, p, a.flags["pin"])
	}
	return nil, usageError("未知 profile 子命令")
}

func trustPin(ctx context.Context, store profile.Store, p profile.Profile, supplied string) (any, error) {
	if !strings.HasPrefix(p.URL, "https://") {
		return nil, commandError{code: "tls_not_available", message: "该档案使用明文 HTTP，无 TLS 指纹可供信任"}
	}
	pin := ""
	if supplied != "" {
		var err error
		pin, err = client.NormalizePin(supplied)
		if err != nil || pin == "" {
			return nil, usageError("--pin 需要完整 SHA-256 指纹")
		}
		if p.Pin != "" {
			current, err := client.NormalizePin(p.Pin)
			if err != nil {
				return nil, err
			}
			if pin != current {
				return nil, commandError{code: "pin_reset_required", message: "替换已有 TLS 指纹前必须先运行 profile reset-pin"}
			}
		}
	}
	// With no supplied pin, the client reports the observed certificate and
	// rejects the handshake before any HTTP/Bearer request, even if a pin is saved.
	c, err := client.New(p.URL, p.Token, pin)
	if err != nil {
		return nil, err
	}
	defer c.Close()
	if _, err := agentInfo(ctx, c); err != nil {
		return nil, err
	}
	if pin == "" {
		return nil, errors.New("无法确认 TLS 指纹；必须显式提供 --pin")
	}
	// Do not attach proof from the old endpoint to a same-name replacement.
	if err := store.SetPinFor(p, pin); err != nil {
		return nil, err
	}
	return map[string]any{"name": p.Name, "tlsFingerprint": pin, "trusted": true}, nil
}

func (s *session) readToken(stdin bool, env string) (string, error) {
	if stdin == (env != "") {
		return "", usageError("请选择 --token-stdin 或 --token-env 变量名，不要把 Token 放入命令行")
	}
	token := ""
	if env != "" {
		token = os.Getenv(env)
	} else {
		if s.in == nil {
			return "", usageError("标准输入不可用")
		}
		if file, ok := s.in.(*os.File); ok {
			info, err := file.Stat()
			if err != nil {
				return "", errors.New("无法确定标准输入类型")
			}
			if info.Mode()&os.ModeCharDevice != 0 {
				return "", usageError("请将受保护文件重定向至标准输入，使用管道，或使用 --token-env；不要直接在终端输入 Token")
			}
		}
		// Use one newline-delimited input so a pipe need not close before use.
		const maxToken = 16 << 10
		line, err := bufio.NewReader(io.LimitReader(s.in, maxToken+3)).ReadString('\n')
		if err != nil && !errors.Is(err, io.EOF) {
			return "", errors.New("无法从标准输入读取 Token")
		}
		token = strings.TrimSuffix(strings.TrimSuffix(line, "\n"), "\r")
		if len(token) > maxToken {
			return "", usageError("Token 超过长度限制")
		}
	}
	if token == "" || strings.ContainsFunc(token, func(r rune) bool { return r < '!' || r > '~' }) {
		return "", usageError("Agent Token 必须是单行非空的可见 ASCII 字符")
	}
	return token, nil
}
