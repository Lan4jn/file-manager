package cli

import (
	"encoding/json"
	"errors"
	"io"
	"os"
	"slices"
	"strconv"
	"strings"

	"file-manager/console-linux/internal/client"
)

type command struct {
	op, operands string
	body         bool
}

var commands = map[string]command{
	"status":                  {},
	"ping":                    {op: "ping"},
	"info":                    {op: "info"},
	"health":                  {op: "health"},
	"datasource list":         {op: "datasource.list"},
	"datasource get":          {"datasource.get", "datasource-id", false},
	"datasource create":       {op: "datasource.create", body: true},
	"datasource update":       {"datasource.update", "datasource-id", true},
	"datasource delete":       {"datasource.delete", "datasource-id", false},
	"datasource test":         {op: "datasource.test", body: true},
	"datasource scan":         {"datasource.scan", "datasource-id", false},
	"datasource scan-zones":   {"datasource.scan", "datasource-id", false},
	"datasource toggle":       {"datasource.toggle", "datasource-id", true},
	"datasource default":      {"datasource.default", "datasource-id", false},
	"datasource import-zones": {"zone.import", "datasource-id", true},
	"zone list":               {op: "zone.list"},
	"zone create":             {op: "zone.create", body: true},
	"zone update":             {"zone.update", "zone-id", true},
	"zone delete":             {"zone.delete", "zone-id", false},
	"zone import":             {"zone.import", "datasource-id", true},
	"fs browse":               {"fs.browse", "path", false},
	"replica overview":        {op: "replica.overview"},
	"replication overview":    {op: "replica.overview"},
	"replica list":            {"replica.list", "zone-id", false},
	"replica bind":            {"replica.bind", "zone-id", true},
	"replica create":          {"replica.bind", "zone-id", true},
	"replica update":          {"replica.update", "zone-id replica-id", true},
	"replica unbind":          {"replica.unbind", "zone-id replica-id", false},
	"replica delete":          {"replica.unbind", "zone-id replica-id", false},
	"replica tasks":           {"replica.tasks", "zone-id", false},
	"replica retry-dead":      {"replica.retry-dead", "zone-id", false},
	"replica reconcile":       {"replica.reconcile", "zone-id", false},
	"replica recover":         {"replica.recover", "zone-id replica-id", true},
}

type usageError string

func (e usageError) Error() string { return string(e) }

type parsedArgs struct {
	flags map[string]string
	words []string
}

// parseArgs accepts options on either side of positionals and never echoes an
// unrecognized argument (it might be an accidentally pasted credential).
func parseArgs(args []string, valueFlags, boolFlags string) (parsedArgs, error) {
	result := parsedArgs{flags: make(map[string]string)}
	values, booleans := strings.Fields(valueFlags), strings.Fields(boolFlags)
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "--" {
			result.words = append(result.words, args[i+1:]...)
			break
		}
		if !strings.HasPrefix(arg, "-") || arg == "-" {
			result.words = append(result.words, arg)
			continue
		}
		name, value, inline := strings.Cut(strings.TrimPrefix(arg, "--"), "=")
		if !strings.HasPrefix(arg, "--") || name == "" {
			return result, usageError("不支持此命令参数；请查看 --help")
		}
		if _, exists := result.flags[name]; exists {
			return result, usageError("命令参数不能重复")
		}
		switch {
		case slices.Contains(booleans, name):
			if !inline {
				value = "true"
				if i+1 < len(args) && (args[i+1] == "false" || args[i+1] == "true") {
					i++
					value = args[i]
				}
			}
			b, err := strconv.ParseBool(value)
			if err != nil {
				return result, usageError("--" + name + " 需要布尔值")
			}
			value = strconv.FormatBool(b)
		case slices.Contains(values, name):
			if !inline {
				if i+1 == len(args) || strings.HasPrefix(args[i+1], "--") {
					return result, usageError("--" + name + " 缺少参数值")
				}
				i++
				value = args[i]
			}
			if value == "" {
				return result, usageError("--" + name + " 缺少参数值")
			}
		default:
			return result, usageError("不支持此命令参数；请查看 --help")
		}
		result.flags[name] = value
	}
	return result, nil
}

func (a *parsedArgs) operand(name, alias string, required bool) (string, error) {
	value := a.flags[name]
	if alias != "" && a.flags[alias] != "" {
		if value != "" {
			return "", usageError("请只提供一次 --" + name)
		}
		value = a.flags[alias]
	}
	if value == "" && len(a.words) != 0 {
		value, a.words = a.words[0], a.words[1:]
	}
	if required && strings.TrimSpace(value) == "" {
		return "", usageError("缺少 --" + name)
	}
	return value, nil
}

func (s *session) params(spec command, args []string) (client.Params, error) {
	values, booleans := spec.operands, ""
	operands := strings.Fields(spec.operands)
	if len(operands) > 0 && operands[0] != "path" {
		values += " id"
	}
	if spec.body {
		values += " data file"
	}
	switch spec.op {
	case "zone.delete":
		booleans = "delete-data"
	case "datasource.toggle":
		booleans = "enabled"
	case "replica.tasks":
		values += " status page size"
	case "replica.recover":
		values += " expected-datasource-id expected-physical-name"
		booleans = "verify-sha256"
	}
	var p client.Params
	a, err := parseArgs(args, values, booleans)
	if err != nil {
		return p, err
	}
	hasBody := a.flags["data"] != "" || a.flags["file"] != ""
	for i, name := range operands {
		alias := ""
		if i == 0 && name != "path" {
			alias = "id"
		}
		required := name != "path" && !(spec.op == "replica.recover" && name == "replica-id" && hasBody)
		value, err := a.operand(name, alias, required)
		if err != nil {
			return p, err
		}
		switch name {
		case "datasource-id":
			p.DatasourceID = value
		case "zone-id":
			p.ZoneID = value
		case "replica-id":
			p.ReplicaID = value
		case "path":
			p.Path = value
		}
	}
	if len(a.words) != 0 {
		return p, usageError("命令参数过多；请查看 --help")
	}
	p.DeleteData = a.flags["delete-data"] == "true"
	p.Status = a.flags["status"]
	p.ExpectedDatasourceID, p.ExpectedPhysicalName = a.flags["expected-datasource-id"], a.flags["expected-physical-name"]
	if a.flags["page"] != "" {
		p.Page, err = strconv.Atoi(a.flags["page"])
		if err != nil || p.Page < 0 {
			return p, usageError("--page 需要非负整数")
		}
	}
	if a.flags["size"] != "" {
		p.Size, err = strconv.Atoi(a.flags["size"])
		if err != nil || p.Size < 1 || p.Size > 100 {
			return p, usageError("--size 需要 1 到 100 的整数")
		}
	}
	if !spec.body {
		return p, nil
	}
	if hasBody {
		if a.flags["enabled"] != "" || a.flags["verify-sha256"] != "" {
			return p, usageError("请在请求体与专用布尔选项中选择一种")
		}
		p.Body, err = s.readBody(a.flags["data"], a.flags["file"])
		return p, err
	}
	switch spec.op {
	case "datasource.toggle":
		if enabled := a.flags["enabled"]; enabled != "" {
			p.Body = json.RawMessage(`{"enabled":` + enabled + `}`)
			return p, nil
		}
	case "replica.recover":
		p.Body, err = json.Marshal(map[string]any{"replicaId": p.ReplicaID, "verifySha256": a.flags["verify-sha256"] != "false"})
		return p, err
	}
	return p, usageError("缺少 JSON 请求体，请使用 --data 或 --file")
}

const bodyLimit = 1 << 20 // Agent's maximum JSON request size.

func (s *session) readBody(data, file string) (json.RawMessage, error) {
	if data != "" && file != "" {
		return nil, usageError("--data 与 --file 不能同时使用")
	}
	var source io.Reader = strings.NewReader(data)
	if data == "-" || file == "-" {
		source = s.in
	} else if file != "" {
		f, err := os.Open(file)
		if err != nil {
			return nil, errors.New("无法打开请求体文件")
		}
		defer f.Close()
		source = f
	}
	if source == nil {
		return nil, usageError("标准输入不可用")
	}
	raw, err := io.ReadAll(io.LimitReader(source, bodyLimit+1))
	if err != nil {
		return nil, errors.New("无法读取 JSON 请求体")
	}
	if len(raw) > bodyLimit {
		return nil, usageError("JSON 请求体不能超过 1 MiB")
	}
	var object map[string]any
	decoder := json.NewDecoder(strings.NewReader(string(raw)))
	decoder.UseNumber()
	if !json.Valid(raw) || decoder.Decode(&object) != nil || object == nil {
		return nil, usageError("请求体必须是一个 JSON 对象")
	}
	s.collectBodySecrets(object)
	return raw, nil
}
