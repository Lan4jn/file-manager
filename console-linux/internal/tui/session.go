package tui

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
)

type session struct {
	ctx         context.Context
	connect     func(profile.Profile) (endpoint, error)
	profiles    []profile.Profile
	active      profile.Profile
	client      endpoint
	m           model
	previous    view
	priorCursor int
	pending     func()
}

func (s *session) open(p profile.Profile) {
	c, err := s.connect(p)
	if err != nil {
		if s.client == nil {
			s.active, s.m.profileName = p, p.Name
		}
		s.m.problem = "无法连接所选主机: " + err.Error()
		return
	}
	if s.client != nil {
		s.client.Close()
	}
	s.client, s.active = c, p
	s.m = model{profileName: p.Name, pinned: p.Pin != ""}
	s.refresh()
}

func loadJSON[T any](s *session, op string, p client.Params) (T, bool) {
	var data T
	raw, err := s.client.Call(s.ctx, op, p)
	if err != nil {
		var pin *client.PinError
		var api *client.APIError
		switch {
		case errors.As(err, &pin):
			s.m.problem = "TLS 指纹未通过校验；请通过可信渠道核验并在 CLI 中维护配置。"
		case errors.As(err, &api) && api.Status == 503:
			s.m.problem = err.Error() + "；控制面不可用，请按 r 重新检查主服务状态。"
		default:
			s.m.problem = err.Error()
		}
		return data, false
	}
	if err = json.Unmarshal(raw, &data); err != nil {
		s.m.problem = "Agent 返回的响应格式无效。"
		return data, false
	}
	return data, true
}

func (s *session) refresh() {
	s.m.status, s.m.problem = "", ""
	if s.client == nil {
		s.open(s.active)
		return
	}
	i, ok := loadJSON[identity](s, "info", client.Params{})
	if ok && (i.ControlMode == "online" || i.ControlMode == "offline") {
		s.m.identity = &i
	} else {
		s.m.identity = nil
		if ok {
			s.m.problem = "Agent 返回未知控制模式。"
		}
	}
	if !s.m.online() {
		s.m.sources, s.m.zones, s.m.overview, s.m.health = nil, nil, nil, nil
		s.m.replicas, s.m.tasks = nil, nil
		if s.m.view == replicasView || s.m.view == deadView {
			s.m.view, s.m.cursor, s.m.zoneCursor = replicationView, 0, 0
		}
		return
	}
	if s.m.view == replicasView || s.m.view == deadView {
		z, _ := s.m.selectedZone()
		s.loadZones()
		if j := zoneIndex(s.m.zones, z.ZoneID); j >= 0 {
			s.m.zoneCursor = j
		} else {
			s.m.view, s.m.cursor, s.m.zoneCursor = replicationView, 0, 0
		}
	}
	s.load()
}

func zoneIndex(zones []zone, id string) int {
	if id != "" {
		for i, z := range zones {
			if z.ZoneID == id {
				return i
			}
		}
	}
	return -1
}

func (s *session) loadZones() {
	zones, ok := loadJSON[[]zone](s, "zone.list", client.Params{})
	if !ok {
		zones = nil
	}
	s.m.zones = zones
}

func (s *session) load() {
	if !s.m.online() || s.m.view == hostsView {
		return
	}
	m := &s.m
	switch m.view {
	case datasourcesView:
		var id string
		if m.cursor < len(m.sources) {
			id = m.sources[m.cursor].ID
		}
		rows, ok := loadJSON[[]datasource](s, "datasource.list", client.Params{})
		m.sources = nil
		if ok {
			m.sources = rows
			for i, row := range m.sources {
				if id != "" && row.ID == id {
					m.cursor = i
					break
				}
			}
		}
	case zonesView, replicationView:
		previous, _ := m.selectedZone()
		s.loadZones()
		if i := zoneIndex(m.zones, previous.ZoneID); i >= 0 {
			m.cursor = i
		}
		if m.view == replicationView {
			m.overview = nil
			if data, ok := loadJSON[replication](s, "replica.overview", client.Params{}); ok {
				m.overview = &data
			}
		}
	case replicasView:
		m.replicas = nil
		if z, ok := m.selectedZone(); ok {
			if data, ok := loadJSON[[]replica](s, "replica.list", client.Params{ZoneID: z.ZoneID}); ok {
				m.replicas = data
			}
		}
	case deadView:
		m.tasks = nil
		if z, ok := m.selectedZone(); ok {
			p := client.Params{ZoneID: z.ZoneID, Status: "DEAD", Page: m.page, Size: 20}
			if data, ok := loadJSON[taskPage](s, "replica.tasks", p); ok {
				if last := max(0, data.TotalPages-1); m.page > last {
					m.page, p.Page = last, last
					data, ok = loadJSON[taskPage](s, "replica.tasks", p)
				}
				if ok {
					m.tasks = &data
				}
			}
		}
	case healthView:
		m.health = nil
		if data, ok := loadJSON[health](s, "health", client.Params{}); ok {
			m.health = &data
		}
	}
	m.cursor = min(m.cursor, max(0, m.rows()-1))
}

func (s *session) gotoView(page view) {
	if s.m.view != page {
		s.m.view, s.m.cursor = page, 0
	}
	s.m.status = ""
	if s.m.online() {
		s.m.problem = ""
	}
	s.load()
}

func (s *session) chooseHost() {
	m := &s.m
	if m.view == hostsView {
		return
	}
	s.previous, s.priorCursor = m.view, m.cursor
	m.view, m.cursor = hostsView, 0
	m.status, m.problem = "", ""
	m.hosts = make([]string, 0, len(s.profiles))
	for i, p := range s.profiles {
		m.hosts = append(m.hosts, p.Name)
		if p.Name == s.active.Name {
			m.cursor = i
		}
	}
}

func (s *session) key(key byte) {
	m := &s.m
	if s.pending != nil {
		switch key {
		case 'y', 'Y', 'n', 'N', '\r', '\n':
			action := s.pending
			s.pending, m.confirm = nil, ""
			if (key == 'y' || key == 'Y') && m.online() {
				action()
			} else {
				m.status = "已取消。"
			}
		}
		return
	}
	switch key {
	case '1', '2', '3', '4':
		s.gotoView(view(key - '1'))
	case 'j':
		m.cursor = min(m.cursor+1, max(0, m.rows()-1))
	case 'k':
		m.cursor = max(0, m.cursor-1)
	case 'r':
		s.refresh()
	case 'h':
		s.chooseHost()
	case 'b':
		switch m.view {
		case hostsView:
			m.view, m.cursor, m.problem = s.previous, s.priorCursor, ""
		case replicasView, deadView:
			m.view, m.cursor, m.status, m.problem = replicationView, m.zoneCursor, "", ""
			s.load()
		}
	case '\r', '\n':
		if m.view == hostsView && m.cursor < len(s.profiles) {
			s.open(s.profiles[m.cursor])
		} else if m.view == replicationView {
			s.zoneDetail(replicasView)
		}
	case 't':
		if m.view == datasourcesView && s.ready() {
			s.probe()
		}
	case 'w':
		if m.view == zonesView && s.ready() {
			s.toggleReadOnly()
		}
	case 'c', 'd', 'D':
		if (m.view == replicationView || m.view == replicasView || m.view == deadView) && s.ready() {
			if key == 'd' {
				s.zoneDetail(deadView)
			} else {
				s.maintain(key)
			}
		}
	case 'n', 'p':
		if m.view == deadView && m.tasks != nil {
			page := m.page
			if key == 'n' && page+1 < m.tasks.TotalPages {
				page++
			} else if key == 'p' && page > 0 {
				page--
			}
			if page != m.page {
				m.page, m.cursor, m.problem = page, 0, ""
				s.load()
			}
		}
	}
}

func (s *session) ready() bool {
	s.m.status = ""
	if !s.m.online() {
		if !s.m.offline() && s.m.problem == "" {
			s.m.problem = "尚未连接 Agent，请按 r 刷新或 h 切换主机。"
		}
		return false
	}
	s.m.problem = ""
	return true
}

func (s *session) zoneDetail(page view) {
	if !s.ready() {
		return
	}
	if _, ok := s.m.selectedZone(); !ok {
		s.m.problem = "请先选择文件区。"
		return
	}
	if s.m.view == replicationView {
		s.m.zoneCursor = s.m.cursor
	}
	s.m.page = 0
	s.gotoView(page)
}

func (s *session) probe() {
	m := &s.m
	if m.cursor >= len(m.sources) || m.sources[m.cursor].ID == "" {
		m.problem = "请先选择数据源。"
		return
	}
	source := m.sources[m.cursor]
	// 保存的数据源只需 ID；服务端从配置中读取连接信息及凭据。
	body, _ := json.Marshal(struct {
		ID string `json:"id"`
	}{source.ID})
	if data, ok := loadJSON[health](s, "datasource.test", client.Params{Body: body}); ok {
		m.status = fmt.Sprintf("连接测试: %s %s", healthText(data.Healthy), data.Message)
	}
}

func (s *session) ask(message string, action func()) {
	s.m.confirm, s.pending = message, action
}

func (s *session) toggleReadOnly() {
	z, ok := s.m.selectedZone()
	name := first(z.DisplayName, z.Name)
	if !ok || z.ReadOnly == nil || strings.TrimSpace(name) == "" {
		s.m.problem = "请选择具有完整元数据和读写状态的文件区。"
		return
	}
	readonly := !*z.ReadOnly
	// Control 的 PUT 必须提供名称和 readOnly；保留 description，不传物理绑定等不可编辑字段。
	body, _ := json.Marshal(struct {
		Name        string  `json:"name"`
		Description *string `json:"description"`
		ReadOnly    bool    `json:"readOnly"`
	}{name, z.Description, readonly})
	s.ask(fmt.Sprintf("将文件区 %s [%s] 设为%s？", z.label(), z.ZoneID, readonlyText(&readonly)), func() {
		if _, ok := loadJSON[zone](s, "zone.update", client.Params{ZoneID: z.ZoneID, Body: body}); ok {
			s.m.status = "文件区已设为" + readonlyText(&readonly) + "。"
			s.load()
		}
	})
}

func (s *session) maintain(key byte) {
	z, ok := s.m.selectedZone()
	if !ok {
		s.m.problem = "请先选择文件区。"
		return
	}
	p := client.Params{ZoneID: z.ZoneID}
	target := fmt.Sprintf("文件区 %s [%s]", z.label(), z.ZoneID)
	if key == 'c' {
		s.ask("对账 "+target+"？可能加入修复或删除任务。", func() {
			type reconcileReport struct {
				RepairTasksQueued, DeleteTasksQueued int64
				Failures                             []json.RawMessage
			}
			if report, ok := loadJSON[reconcileReport](s, "replica.reconcile", p); ok {
				s.m.status = fmt.Sprintf("对账结果: 修复 %d，删除 %d，失败 %d。", report.RepairTasksQueued, report.DeleteTasksQueued, len(report.Failures))
				s.load()
			}
		})
	} else {
		s.ask("重试 "+target+" 的所有死信？", func() {
			if report, ok := loadJSON[struct{ RetriedCount int64 }](s, "replica.retry-dead", p); ok {
				s.m.status = fmt.Sprintf("已重试 %d 个死信任务。", report.RetriedCount)
				s.load()
			}
		})
	}
}
