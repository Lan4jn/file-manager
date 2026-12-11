package cli

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
	"sort"
	"strings"
	"text/tabwriter"
	"unicode"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
)

type commandError struct{ code, message string }

func (e commandError) Error() string { return e.message }

func decode(raw json.RawMessage) (any, error) {
	var result any
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if err := decoder.Decode(&result); err != nil {
		return nil, errors.New("Agent 未返回有效的 JSON")
	}
	return result, nil
}

func (s *session) finish(w io.Writer, err error) int {
	if err != nil {
		return s.fail(w, err)
	}
	return 0
}

func (s *session) fail(w io.Writer, err error) int {
	var pin *client.PinError
	var api *client.APIError
	var usage usageError
	var command commandError
	exit, code, message := 1, "error", err.Error()
	details := map[string]any{}
	switch {
	case errors.As(err, &pin):
		code = pin.Code
		details["expected"], details["actual"] = pin.Expected, pin.Actual
		if code == "pin_required" {
			message = "请通过可信渠道核对实际指纹，再用 profile trust-pin --pin 明确信任"
		} else {
			message = "Agent TLS 指纹与预期不一致；如确认服务器换证，再使用 profile reset-pin"
		}
	case errors.As(err, &api):
		code, message = "api_error", api.Message
		details["status"] = api.Status
	case errors.As(err, &usage):
		exit, code = 2, "usage_error"
	case errors.As(err, &command):
		code, message = command.code, command.message
	case errors.Is(err, profile.ErrPinAlreadySet):
		code, message = "pin_reset_required", "替换已有 TLS 指纹前必须先运行 profile reset-pin"
	case errors.Is(err, profile.ErrProfileChanged):
		code, message = "profile_changed", "档案已变更；请重新核对当前档案的指纹"
	case errors.Is(err, profile.ErrNoProfiles):
		code, message = "profile_not_found", "暂无主机档案；请先运行 profile add"
	case errors.Is(err, profile.ErrNotFound):
		code, message = "profile_not_found", "未找到指定档案；请运行 profile list"
	}
	message = s.cleanText(message)
	if s.options.JSON {
		details["code"], details["message"] = code, message
		_ = json.NewEncoder(w).Encode(details)
	} else {
		if api != nil {
			fmt.Fprintf(w, "错误（HTTP %d）：%s\n", api.Status, message)
		} else {
			fmt.Fprintf(w, "错误（%s）：%s\n", code, message)
		}
		if pin != nil {
			if pin.Expected != "" {
				fmt.Fprintf(w, "预期 SHA-256: %s\n", pin.Expected)
			}
			if pin.Actual != "" {
				fmt.Fprintf(w, "实际 SHA-256: %s\n", pin.Actual)
			}
		}
	}
	return exit
}

func (s *session) writeResult(w io.Writer, result any) error {
	value := s.clean(result)
	if s.options.JSON {
		return json.NewEncoder(w).Encode(value)
	}
	return writeText(w, value)
}

func (s *session) clean(value any) any {
	switch value := value.(type) {
	case string:
		return s.cleanText(value)
	case map[string]any:
		clean := make(map[string]any, len(value))
		for key, item := range value {
			if !credentialField(key) {
				clean[s.cleanKey(key)] = s.clean(item)
			}
		}
		return clean
	case []any:
		clean := make([]any, len(value))
		for i, item := range value {
			clean[i] = s.clean(item)
		}
		return clean
	default:
		return value
	}
}

func (s *session) cleanKey(key string) string {
	key = stripControls(key)
	for _, secret := range s.secrets {
		if key == secret || len(secret) >= 8 && strings.Contains(key, secret) {
			return "[已隐藏]"
		}
	}
	return key
}

var (
	bearerPattern   = regexp.MustCompile(`(?i)\bbearer[ \t]+[^ \t\r\n,;"<>]+`)
	userinfoPattern = regexp.MustCompile(`(\b[a-zA-Z][a-zA-Z0-9+.-]*://)[^ /@\t\r\n]+@`)
)

func (s *session) cleanText(text string) string {
	for _, secret := range s.secrets {
		if secret != "" {
			text = strings.ReplaceAll(text, secret, "[已隐藏]")
		}
	}
	text = stripControls(text)
	// Control sequences may split a credential; check the sanitized text too.
	for _, secret := range s.secrets {
		if secret != "" {
			text = strings.ReplaceAll(text, secret, "[已隐藏]")
		}
	}
	text = bearerPattern.ReplaceAllString(text, "Bearer [已隐藏]")
	return userinfoPattern.ReplaceAllString(text, "${1}[已隐藏]@")
}

func credentialField(key string) bool {
	key = strings.Map(func(r rune) rune {
		if !unicode.IsLetter(r) && !unicode.IsDigit(r) {
			return -1
		}
		return unicode.ToLower(r)
	}, stripControls(key))
	for _, part := range []string{"token", "authorization", "password", "passwd", "secret", "credential", "accesskey", "apikey", "privatekey", "sessionkey", "sessionid", "cookie", "username"} {
		if strings.Contains(key, part) {
			return true
		}
	}
	return false
}

func (s *session) collectBodySecrets(value any) {
	switch value := value.(type) {
	case map[string]any:
		for key, item := range value {
			if credentialField(key) {
				s.collectStrings(item)
			} else {
				s.collectBodySecrets(item)
			}
		}
	case []any:
		for _, item := range value {
			s.collectBodySecrets(item)
		}
	}
}

func (s *session) collectStrings(value any) {
	switch value := value.(type) {
	case string:
		if value != "" {
			s.secrets = append(s.secrets, value)
		}
	case map[string]any:
		for _, item := range value {
			s.collectStrings(item)
		}
	case []any:
		for _, item := range value {
			s.collectStrings(item)
		}
	}
}

// stripControls removes OSC/CSI and other ANSI control sequences, C0/C1,
// and bidi/format controls. Line breaks and tabs become plain spaces.
func stripControls(text string) string {
	rs := []rune(text)
	var out strings.Builder
	for i := 0; i < len(rs); i++ {
		r := rs[i]
		if r == '\x1b' {
			if i+1 >= len(rs) {
				break
			}
			switch rs[i+1] {
			case '[':
				r = '\u009b'
			case ']', 'P', 'X', '^', '_':
				r = '\u009d'
			default:
				// ESC functions can contain intermediates (e.g. ESC [space] F).
				for i+1 < len(rs) && rs[i+1] >= 0x20 && rs[i+1] <= 0x2f {
					i++
				}
				if i+1 < len(rs) && rs[i+1] >= 0x30 && rs[i+1] <= 0x7e {
					i++
				}
				continue
			}
			i++
		}
		switch r {
		case '\u009b':
			for i+1 < len(rs) {
				i++
				if rs[i] >= 0x40 && rs[i] <= 0x7e {
					break
				}
			}
		case '\u0090', '\u0098', '\u009d', '\u009e', '\u009f':
			for i+1 < len(rs) {
				i++
				if rs[i] == '\a' || rs[i] == '\u009c' {
					break
				}
				if rs[i] == '\x1b' && i+1 < len(rs) && rs[i+1] == '\\' {
					i++
					break
				}
			}
		case '\r', '\n', '\t', '\u2028', '\u2029':
			out.WriteByte(' ')
		default:
			if !unicode.IsControl(r) && !unicode.Is(unicode.Cf, r) {
				out.WriteRune(r)
			}
		}
	}
	return out.String()
}

func writeText(w io.Writer, value any) error {
	switch value := value.(type) {
	case map[string]any:
		var fields []string
		var sections []string
		for key, item := range value {
			switch item.(type) {
			case []any, map[string]any:
				sections = append(sections, key)
			default:
				fields = append(fields, key)
			}
		}
		sort.Strings(fields)
		sort.Strings(sections)
		if len(fields) != 0 {
			table := tabwriter.NewWriter(w, 0, 0, 2, ' ', 0)
			fmt.Fprintln(table, "字段\t值")
			for _, key := range fields {
				fmt.Fprintf(table, "%s\t%s\n", key, cell(value[key]))
			}
			if err := table.Flush(); err != nil {
				return err
			}
		}
		for _, key := range sections {
			if _, err := fmt.Fprintf(w, "\n%s:\n", key); err != nil {
				return err
			}
			if err := writeText(w, value[key]); err != nil {
				return err
			}
		}
		if len(value) == 0 {
			_, err := fmt.Fprintln(w, "（无字段）")
			return err
		}
		return nil
	case []any:
		return writeRows(w, value)
	default:
		_, err := fmt.Fprintln(w, cell(value))
		return err
	}
}

func writeRows(w io.Writer, rows []any) error {
	if len(rows) == 0 {
		_, err := fmt.Fprintln(w, "（无记录）")
		return err
	}
	keys := map[string]bool{}
	for _, row := range rows {
		if fields, ok := row.(map[string]any); ok {
			for key := range fields {
				keys[key] = true
			}
		} else {
			keys["值"] = true
		}
	}
	columns := make([]string, 0, len(keys))
	for _, preferred := range []string{"id", "zoneId", "name", "displayName", "type", "status", "path", "url"} {
		if keys[preferred] {
			columns = append(columns, preferred)
			delete(keys, preferred)
		}
	}
	other := make([]string, 0, len(keys))
	for key := range keys {
		other = append(other, key)
	}
	sort.Strings(other)
	columns = append(columns, other...)
	if len(columns) == 0 {
		_, err := fmt.Fprintf(w, "（%d 条记录，无可显示字段）\n", len(rows))
		return err
	}
	table := tabwriter.NewWriter(w, 0, 0, 2, ' ', 0)
	fmt.Fprintln(table, strings.Join(columns, "\t"))
	for _, row := range rows {
		fields, ok := row.(map[string]any)
		if !ok {
			fields = map[string]any{"值": row}
		}
		values := make([]string, len(columns))
		for i, key := range columns {
			values[i] = cell(fields[key])
		}
		fmt.Fprintln(table, strings.Join(values, "\t"))
	}
	return table.Flush()
}

func cell(value any) string {
	switch value := value.(type) {
	case nil:
		return "—"
	case string:
		return value
	default:
		raw, _ := json.Marshal(value)
		return string(raw)
	}
}
