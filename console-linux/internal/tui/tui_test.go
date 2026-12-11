package tui

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"
	"testing"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
)

const onlineInfo = `{"hostName":"agent-a","version":"2.0","controlMode":"online","mainServerOnline":true,"mainServerPid":12,"tlsEnabled":true,"certSha256":"0123"}`

type request struct {
	op string
	p  client.Params
}

type fixture struct {
	calls  []request
	closed int
	info   string
}

func (f *fixture) Call(_ context.Context, op string, p client.Params) (json.RawMessage, error) {
	f.calls = append(f.calls, request{op, p})
	switch op {
	case "info":
		return json.RawMessage(f.info), nil
	case "datasource.list":
		return json.RawMessage(`[{"id":"s1","name":"源一","type":"FS","enabled":true},{"id":"s2","name":"源二","type":"MINIO","enabled":true}]`), nil
	case "datasource.test":
		return json.RawMessage(`{"healthy":false,"providerType":"MINIO","message":"桶不存在"}`), nil
	case "zone.list":
		return json.RawMessage(`[{"zoneId":"z1","displayName":"一区","physicalName":"physical-1","datasourceId":"s1","readOnly":true},{"zoneId":"z2","displayName":"二区","name":"physical-2","physicalName":"physical-2","description":"保留此说明","datasourceId":"s2","readOnly":false}]`), nil
	case "zone.update":
		return json.RawMessage(`{"zoneId":"z2","displayName":"二区","readOnly":true}`), nil
	case "replica.overview":
		return json.RawMessage(`{"replicaCount":2,"pendingTaskCount":7,"deadTaskCount":9}`), nil
	case "replica.list":
		return json.RawMessage(`[{"id":"r1","replicaDatasourceName":"备用源","replicaPhysicalName":"bucket","syncMode":"ASYNC","enabled":true}]`), nil
	case "replica.reconcile":
		return json.RawMessage(`{"repairTasksQueued":3,"deleteTasksQueued":2,"failures":[]}`), nil
	case "replica.tasks":
		return json.RawMessage(`{"items":[{"id":"t1","operation":"COPY","objectKey":"file.txt","status":"DEAD"}],"total":1,"page":0,"size":20,"totalPages":1}`), nil
	case "replica.retry-dead":
		return json.RawMessage(`{"retriedCount":5}`), nil
	case "health":
		return json.RawMessage(`{"healthy":true,"providerType":"FS","message":"一切正常"}`), nil
	default:
		return nil, fmt.Errorf("意外操作 %q", op)
	}
}

func (f *fixture) Close() { f.closed++ }

func (f *fixture) only(op string) []client.Params {
	var result []client.Params
	for _, call := range f.calls {
		if call.op == op {
			result = append(result, call.p)
		}
	}
	return result
}

type profiles []profile.Profile

func (p profiles) List() ([]profile.Profile, error) { return p, nil }

func (p profiles) Get(name string) (profile.Profile, error) {
	for _, item := range p {
		if item.Name == name {
			return item, nil
		}
	}
	return profile.Profile{}, fmt.Errorf("未知配置 %s", name)
}

func injected(keys string, restored *int) func(io.Reader, io.Writer) (terminal, error) {
	return func(io.Reader, io.Writer) (terminal, error) {
		reader := bufio.NewReader(strings.NewReader(keys))
		return terminal{
			read:    func(context.Context) (byte, error) { return reader.ReadByte() },
			size:    func() (int, int) { return 100, 28 },
			restore: func() error { *restored++; return nil },
		}, nil
	}
}

func drive(t *testing.T, keys string, f *fixture) string {
	t.Helper()
	var restored int
	var out bytes.Buffer
	d := dependencies{
		store: profiles{{Name: "主机 A", Pin: "pin"}},
		connect: func(profile.Profile) (endpoint, error) {
			return f, nil
		},
		openTerminal: injected(keys, &restored),
	}
	if err := runWith(context.Background(), "", nil, nil, &out, io.Discard, d); err != nil {
		t.Fatal(err)
	}
	if restored != 1 || f.closed != 1 || !strings.HasSuffix(out.String(), "\x1b[?1049l") {
		t.Fatalf("退出没有完整恢复：restore=%d close=%d", restored, f.closed)
	}
	return out.String()
}

func TestDatasourceProbeUsesSelectedIDAndReportsUnhealthy(t *testing.T) {
	f := &fixture{info: onlineInfo}
	out := drive(t, "jtq", f)
	calls := f.only("datasource.test")
	if len(calls) != 1 || string(calls[0].Body) != `{"id":"s2"}` {
		t.Fatalf("探测请求 = %+v", calls)
	}
	for _, text := range []string{"agent-a", "online", "TLS", "源二", "桶不存在", "不健康"} {
		if !strings.Contains(out, text) {
			t.Errorf("屏幕没有 %q", text)
		}
	}
}

func TestZoneReadonlyRequiresConfirmationAndPreservesMetadata(t *testing.T) {
	for _, tc := range []struct{ keys, id, body string }{
		{"2\x1b[Bwnwyq", "z2", `{"name":"二区","description":"保留此说明","readOnly":true}`},
		{"2wyq", "z1", `{"name":"一区","description":null,"readOnly":false}`},
	} {
		f := &fixture{info: onlineInfo}
		out := drive(t, tc.keys, f)
		calls := f.only("zone.update")
		if len(calls) != 1 || calls[0].ZoneID != tc.id || string(calls[0].Body) != tc.body {
			t.Fatalf("更新请求 %q = %+v", tc.keys, calls)
		}
		if !strings.Contains(out, "[y/N]") || !strings.Contains(out, tc.id) {
			t.Fatal("确认未展示选区及确认按键")
		}
	}
}

func TestReplicationUsesSelectedZoneAndDistinguishesDeadListAndRetry(t *testing.T) {
	f := &fixture{info: onlineInfo}
	out := drive(t, "3j\rbcncydDnDyq", f)
	for _, op := range []string{"replica.list", "replica.reconcile", "replica.retry-dead"} {
		calls := f.only(op)
		if len(calls) != 1 || calls[0].ZoneID != "z2" {
			t.Errorf("%s = %+v", op, calls)
		}
	}
	calls := f.only("replica.tasks")
	if len(calls) == 0 || calls[0].ZoneID != "z2" || calls[0].Status != "DEAD" || calls[0].Size != 20 {
		t.Fatalf("死信列表请求 = %+v", calls)
	}
	for _, text := range []string{"备用源", "file.txt", "已重试 5"} {
		if !strings.Contains(out, text) {
			t.Errorf("屏幕没有 %q", text)
		}
	}
}

func TestOfflineSkipsControlAPIsAndStillShowsAgentIdentity(t *testing.T) {
	f := &fixture{info: `{"hostName":"agent-off","controlMode":"offline","mainServerOnline":false,"tlsEnabled":false}`}
	out := drive(t, "tw3cdD4rq", f)
	for _, call := range f.calls {
		if call.op != "info" {
			t.Errorf("offline 时不应调用 %s", call.op)
		}
	}
	if !strings.Contains(out, "agent-off") || !strings.Contains(out, "主服务未在线") {
		t.Fatal("未显示离线节点和原因")
	}
}

func TestHostPickerSwitchesClientAndRestoresOnEOF(t *testing.T) {
	var restores int
	first := &fixture{info: onlineInfo}
	second := &fixture{info: `{"hostName":"agent-b","controlMode":"offline"}`}
	var out bytes.Buffer
	d := dependencies{
		store: profiles{{Name: "主机 A"}, {Name: "主机 B"}},
		connect: func(p profile.Profile) (endpoint, error) {
			if p.Name == "主机 A" {
				return first, nil
			}
			return second, nil
		},
		openTerminal: injected("hj\r4", &restores),
	}
	if err := runWith(context.Background(), "主机 A", nil, nil, &out, io.Discard, d); err != nil {
		t.Fatal(err)
	}
	if first.closed != 1 || second.closed != 1 || restores != 1 || !strings.Contains(out.String(), "agent-b") {
		t.Fatalf("切换后未显示新节点或未关闭旧会话：close=%d/%d restore=%d", first.closed, second.closed, restores)
	}
}

func TestScriptedPasteDoesNotConfirmMutation(t *testing.T) {
	f := &fixture{info: onlineInfo}
	drive(t, "2w\x1b[200~yyy\n\x1b[201~nq", f)
	if calls := f.only("zone.update"); len(calls) != 0 {
		t.Fatalf("粘贴不应确认变更：%v", calls)
	}
}

type failFirstWrite struct {
	bytes.Buffer
	err error
}

func (w *failFirstWrite) WriteString(s string) (int, error) {
	if err := w.err; err != nil {
		w.err = nil
		return 0, err
	}
	return w.Buffer.WriteString(s)
}

func TestTerminalRestoreRunsOnDisplayFailure(t *testing.T) {
	var restores int
	f := &fixture{info: onlineInfo}
	writeErr := errors.New("display failed")
	out := &failFirstWrite{err: writeErr}
	d := dependencies{
		store:        profiles{{Name: "主机 A"}},
		connect:      func(profile.Profile) (endpoint, error) { return f, nil },
		openTerminal: injected("", &restores),
	}
	err := runWith(context.Background(), "", nil, nil, out, io.Discard, d)
	if !errors.Is(err, writeErr) || restores != 1 || !strings.HasSuffix(out.String(), "\x1b[?1049l") {
		t.Fatalf("恢复失败：err=%v restores=%d out=%q", err, restores, out.String())
	}
}

func TestTLSStatusUsesPinnedTransportNotAgentClaim(t *testing.T) {
	f := &fixture{info: `{"hostName":"agent-a","controlMode":"online","tlsEnabled":false}`}
	out := drive(t, "q", f)
	if !strings.Contains(out, "TLS: 已启用 / 固定指纹") {
		t.Fatal("TLS 摘要错误采用了 Agent 未经核验的声明")
	}
}

func TestRunRejectsPipesAndRecommendsCLI(t *testing.T) {
	var out, errOut bytes.Buffer
	err := Run(context.Background(), "不存在，应先检查 TTY", "", nil, strings.NewReader("q"), &out, &errOut)
	if err == nil || !strings.Contains(errOut.String()+err.Error(), "CLI") || out.Len() != 0 {
		t.Fatalf("非 TTY 结果：err=%v out=%q stderr=%q", err, &out, &errOut)
	}
}
