package tui

import (
	"strings"
	"testing"
)

func TestRenderShowsLocalConsoleVersionSeparatelyFromAgent(t *testing.T) {
	const local = "fmctl 2.0-beta-build162"
	if out := render(model{}, 80, 24); !strings.Contains(out, local) {
		t.Errorf("未连接时未展示本地版本：%q", out)
	}
	m := model{view: healthView, identity: &identity{Version: "agent-fixture", ControlMode: "online"}}
	if out := render(m, 80, 24); !strings.Contains(out, local) || !strings.Contains(out, "Agent agent-fixture") {
		t.Errorf("主机与健康未分别展示本地和 Agent 版本：%q", out)
	}
}

func TestRenderLabelsCleartextHTTP(t *testing.T) {
	m := model{identity: &identity{ControlMode: "online"}}
	if out := render(m, 80, 24); !strings.Contains(out, "明文 HTTP（无 TLS）") || strings.Contains(out, "固定指纹") {
		t.Fatalf("未明确标注明文连接：%q", out)
	}
}

func TestRenderIsPureAndFiltersUntrustedControls(t *testing.T) {
	m := model{
		profileName: "主机\x1b]52;secret\a\x1b[2J\u009b1A\u202e A",
		identity:    &identity{HostName: "agent\n假行", ControlMode: "online"},
		status:      "结果\r\x00\t\u2028 OK",
	}
	out := render(m, 100, 24)
	for _, token := range []string{"\x1b", "\x07", "\r", "\t", "\x00", "\u009b", "\u2028", "\u202e", "secret", "[2J"} {
		if strings.Contains(out, token) {
			t.Errorf("渲染未移除 %q：%q", token, out)
		}
	}
	if again := render(m, 100, 24); again != out || !strings.Contains(out, "主机 A") || !strings.Contains(out, "假行") {
		t.Fatalf("渲染不确定或误删正常文本：%q", out)
	}
}

func TestRenderKeepsSelectionVisibleInSmallTerminal(t *testing.T) {
	m := model{
		view:     zonesView,
		identity: &identity{ControlMode: "online"},
		cursor:   19,
		zones:    make([]zone, 20),
	}
	m.zones[19] = zone{ZoneID: "last", DisplayName: "最后文件区"}
	out := render(m, 40, 8)
	if strings.Count(out, "\n") >= 8 || !strings.Contains(out, "> 最后文件区") {
		t.Fatalf("选中行没有显示在屏幕范围内：%q", out)
	}
}
