package tui

import (
	"fmt"
	"strings"
	"unicode"

	"file-manager/console-linux/internal/version"
)

const offlineHint = "主服务未在线；Agent 可连接，但存储管理和健康检查不可用。启动主服务后按 r 刷新。"

// render 只生成纯文本；用于屏幕切换、清屏等的 ANSI 由终端层写出。
func render(m model, width, height int) string {
	var lines, body []string
	if width <= 0 {
		width = 80
	}
	if height <= 0 {
		height = 24
	}
	name, mode, tls := "未连接", "未知", "未知"
	if m.identity != nil {
		name = first(m.identity.HostName, name)
		mode = m.identity.ControlMode
		tls = "明文 HTTP（无 TLS）"
		// HTTPS 调用能成功即表示共享客户端验证了档案固定的证书指纹。
		if m.pinned {
			tls = "已启用 / 固定指纹"
		}
	} else if m.pinned {
		tls = "待验证 / 已配置固定指纹"
	}
	lines = append(lines,
		"fmctl "+version.Release,
		fmt.Sprintf("节点: %s  [%s]", plain(name), plain(m.profileName)),
		fmt.Sprintf("控制: %s  │  TLS: %s", plain(mode), tls),
		"1 数据源  2 文件区  3 副本与容灾  4 主机与健康",
	)

	var heading, actions string
	switch m.view {
	case datasourcesView:
		heading, actions = "数据源", "t 测试连接"
	case zonesView:
		heading, actions = "文件区", "w 切换只读"
	case replicationView:
		heading, actions = "副本与容灾", "Enter 副本  c 对账  d 死信  D 重试死信"
		if o := m.overview; o != nil {
			body = append(body, fmt.Sprintf("副本 %d  待处理 %d  死信 %d", o.ReplicaCount, o.PendingTaskCount, o.DeadTaskCount))
		}
	case replicasView:
		z, _ := m.selectedZone()
		heading, actions = "副本 · "+plain(z.label()), "b 返回  d 死信  c 对账  D 重试死信"
	case deadView:
		z, _ := m.selectedZone()
		heading, actions = "死信任务 · "+plain(z.label()), "b 返回  p/n 上/下页  D 重试死信"
		if p := m.tasks; p != nil {
			body = append(body, fmt.Sprintf("第 %d/%d 页 · 共 %d 条", m.page+1, max(p.TotalPages, 1), p.Total))
		}
	case hostsView:
		heading, actions = "选择主机", "Enter 连接  b 返回"
	case healthView:
		heading = "主机与健康"
		if i := m.identity; i != nil {
			pid := "—"
			if i.MainServerPID != nil {
				pid = fmt.Sprint(*i.MainServerPID)
			}
			body = append(body, fmt.Sprintf("Agent %s  │  %s/%s  │  主服务 PID %s", plain(i.Version), plain(i.OSName), plain(i.OSArch), pid))
			if i.Warning != "" {
				body = append(body, plain(i.Warning))
			}
		}
		if h := m.health; h != nil {
			body = append(body, fmt.Sprintf("存储 %s  %s  %s", plain(h.ProviderType), healthText(h.Healthy), plain(h.Message)))
			if h.UsableSpaceBytes != nil && h.TotalSpaceBytes != nil {
				body = append(body, fmt.Sprintf("可用空间 %d / %d 字节", *h.UsableSpaceBytes, *h.TotalSpaceBytes))
			}
		}
	}
	lines = append(lines, "── "+heading+" ──")
	var notices []string
	if m.confirm != "" {
		notices = append(notices, "确认 [y/N] "+plain(m.confirm))
	}
	if m.problem != "" {
		notices = append(notices, "错误: "+plain(m.problem))
	}
	if m.status != "" {
		notices = append(notices, plain(m.status))
	}
	if m.offline() && m.view != hostsView {
		notices = append(notices, offlineHint)
	}
	// 先留出状态和快捷键空间，小终端上也尽量保留当前选中行。
	room := max(0, height-len(lines)-len(notices)-2)
	if n := m.rows(); n != 0 {
		body = body[:min(len(body), max(0, room-1))]
		limit := room - len(body)
		i := min(max(m.cursor, 0), n-1)
		start := max(0, i-limit+1)
		for row := start; row < min(n, start+limit); row++ {
			mark := "  "
			if row == i {
				mark = "> "
			}
			body = append(body, mark+renderRow(m, row))
		}
	} else if m.online() && m.problem == "" && m.view != healthView && len(body) < room {
		body = append(body, "暂无记录")
	}
	lines = append(lines, body[:min(len(body), room)]...)
	lines = append(lines, notices...)
	if actions != "" {
		lines = append(lines, actions)
	}
	lines = append(lines, "↑/↓ 或 j/k 选择  r 刷新  h 选主机  q 退出")
	for i := range lines {
		lines[i] = fit(lines[i], max(1, width-1))
	}
	return strings.Join(lines[:min(height, len(lines))], "\n")
}

func renderRow(m model, i int) string {
	switch m.view {
	case datasourcesView:
		s := m.sources[i]
		return fmt.Sprintf("%s [%s] %s · %s · %s · 文件区 %d", plain(first(s.Name, s.ID)), plain(s.Type), enabledText(s.Enabled), readonlyText(&s.ReadOnly), healthText(s.Healthy), s.ZoneCount)
	case zonesView, replicationView:
		z := m.zones[i]
		return fmt.Sprintf("%s [%s] %s  数据源: %s  物理: %s", plain(z.label()), plain(z.ZoneID), readonlyText(z.ReadOnly), plain(first(z.DatasourceName, z.DatasourceID)), plain(z.PhysicalName))
	case replicasView:
		r := m.replicas[i]
		return fmt.Sprintf("%s / %s [%s] %s  %s", plain(first(r.ReplicaDatasourceName, r.ReplicaDatasourceID)), plain(r.ReplicaPhysicalName), plain(r.SyncMode), enabledText(r.Enabled), plain(r.LastError))
	case deadView:
		t := m.tasks.Items[i]
		return fmt.Sprintf("%s %s [%s]  %s", plain(t.Operation), plain(first(t.ObjectKey, t.ID)), plain(t.Status), plain(t.LastError))
	case hostsView:
		return plain(m.hosts[i])
	case healthView:
		s := m.health.Datasources[i]
		return fmt.Sprintf("%s [%s] %s  %s", plain(first(s.Name, s.ID)), plain(s.Type), healthText(s.Healthy), plain(first(s.HealthMessage, s.Message)))
	}
	return ""
}

func enabledText(enabled bool) string {
	if enabled {
		return "启用"
	}
	return "停用"
}

func readonlyText(readonly *bool) string {
	if readonly == nil {
		return "权限未知"
	}
	if *readonly {
		return "只读"
	}
	return "可写"
}

func healthText(healthy *bool) string {
	if healthy == nil {
		return "健康未知"
	}
	if *healthy {
		return "健康"
	}
	return "不健康"
}

// plain 移除 ESC/CSI、OSC/DCS 等终端序列及其它控制/格式字符。
func plain(s string) string {
	const (
		text = iota
		escape
		csi
		controlString
		stringEscape
	)
	state := text
	var b strings.Builder
	for _, r := range s {
		switch state {
		case escape:
			switch r {
			case '[':
				state = csi
			case ']', 'P', 'X', '^', '_':
				state = controlString
			default:
				if r < 0x20 || r > 0x2f {
					state = text
				}
			}
		case csi:
			if r >= 0x40 && r <= 0x7e {
				state = text
			}
		case controlString:
			switch r {
			case '\a', '\u009c':
				state = text
			case '\x1b':
				state = stringEscape
			}
		case stringEscape:
			if r == '\\' {
				state = text
			} else if r != '\x1b' {
				state = controlString
			}
		default:
			switch r {
			case '\x1b':
				state = escape
			case '\u009b':
				state = csi
			case '\u0090', '\u0098', '\u009d', '\u009e', '\u009f':
				state = controlString
			case '\r', '\n', '\t', '\u2028', '\u2029':
				b.WriteByte(' ')
			default:
				if !unicode.IsControl(r) && !unicode.Is(unicode.Cf, r) {
					b.WriteRune(r)
				}
			}
		}
	}
	return b.String()
}

// fit 以常见 CJK/emoji 两列宽、组合标记零列宽保守截断，避免长名字挤掉快捷键。
func fit(s string, width int) string {
	for i, r := range s {
		w := 1
		switch {
		case unicode.Is(unicode.Mn, r), unicode.Is(unicode.Me, r):
			w = 0
		case r >= 0x1100 && (r <= 0x115f || r >= 0x2300 && r <= 0x27ff || r >= 0x2e80 && r <= 0xa4cf || r >= 0xac00 && r <= 0xd7af || r >= 0xf900 && r <= 0xfaff || r >= 0xfe10 && r <= 0xfe6f || r >= 0xff01 && r <= 0xff60 || r >= 0xffe0 && r <= 0xffe6 || r >= 0x1f1e6 && r <= 0x1faff || r >= 0x20000 && r <= 0x3fffd):
			w = 2
		}
		if w > width {
			return s[:i]
		}
		width -= w
	}
	return s
}
