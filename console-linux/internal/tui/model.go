package tui

type view uint8

const (
	datasourcesView view = iota
	zonesView
	replicationView
	healthView
	hostsView
	replicasView
	deadView
)

type identity struct {
	HostName         string
	Version          string
	OSName           string
	OSArch           string
	ControlMode      string
	MainServerOnline bool
	MainServerPID    *int64
	Warning          string
}

type datasource struct {
	ID, Name, Type, HealthMessage, Message string
	Enabled, ReadOnly, DefaultSource       bool
	Healthy                                *bool
	ZoneCount                              int64
}

type zone struct {
	ZoneID, Name, DisplayName, PhysicalName, DatasourceName, DatasourceID string
	Description                                                           *string
	ReadOnly                                                              *bool
}

func (z zone) label() string { return first(z.DisplayName, z.Name, z.ZoneID) }

type replication struct {
	ReplicaCount, PendingTaskCount, DeadTaskCount int64
}

type replica struct {
	ID, ReplicaDatasourceName, ReplicaDatasourceID, ReplicaPhysicalName, SyncMode, LastError string
	Enabled                                                                                  bool
}

type task struct {
	ID, Operation, ObjectKey, Status, LastError string
}

type taskPage struct {
	Items      []task
	Total      int64
	TotalPages int
}

type health struct {
	Healthy          *bool
	ProviderType     string
	Message          string
	UsableSpaceBytes *int64
	TotalSpaceBytes  *int64
	Datasources      []datasource
}

type model struct {
	profileName string
	pinned      bool
	view        view
	cursor      int
	zoneCursor  int
	page        int
	identity    *identity
	health      *health
	sources     []datasource
	zones       []zone
	overview    *replication
	replicas    []replica
	tasks       *taskPage
	hosts       []string
	status      string
	problem     string
	confirm     string
}

func (m model) offline() bool { return m.identity != nil && m.identity.ControlMode == "offline" }
func (m model) online() bool  { return m.identity != nil && m.identity.ControlMode == "online" }

func first(values ...string) string {
	for _, v := range values {
		if v != "" {
			return v
		}
	}
	return ""
}

func (m model) selectedZone() (zone, bool) {
	i := m.cursor
	if m.view == replicasView || m.view == deadView {
		i = m.zoneCursor
	}
	if i < 0 || i >= len(m.zones) || m.zones[i].ZoneID == "" {
		return zone{}, false
	}
	return m.zones[i], true
}

func (m model) rows() int {
	switch m.view {
	case datasourcesView:
		return len(m.sources)
	case zonesView, replicationView:
		return len(m.zones)
	case replicasView:
		return len(m.replicas)
	case deadView:
		if m.tasks != nil {
			return len(m.tasks.Items)
		}
	case hostsView:
		return len(m.hosts)
	case healthView:
		if m.health != nil {
			return len(m.health.Datasources)
		}
	}
	return 0
}
