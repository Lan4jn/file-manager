package client

import (
	"context"
	"encoding/json"
	"strconv"
)

// The named methods use the same route validation and transport as Call.
// Request objects use Agent's wire fields; results are returned as JSON.

func (c *Client) Ping(ctx context.Context) (json.RawMessage, error) {
	return c.Call(ctx, "ping", Params{})
}

func (c *Client) Info(ctx context.Context) (json.RawMessage, error) {
	return c.Call(ctx, "info", Params{})
}

func (c *Client) Health(ctx context.Context) (json.RawMessage, error) {
	return c.Call(ctx, "health", Params{})
}

func (c *Client) ListDatasources(ctx context.Context) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.list", Params{})
}

func (c *Client) GetDatasource(ctx context.Context, id string) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.get", Params{DatasourceID: id})
}

func (c *Client) CreateDatasource(ctx context.Context, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.create", Params{Body: body})
}

func (c *Client) UpdateDatasource(ctx context.Context, id string, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.update", Params{DatasourceID: id, Body: body})
}

func (c *Client) DeleteDatasource(ctx context.Context, id string) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.delete", Params{DatasourceID: id})
}

func (c *Client) TestDatasource(ctx context.Context, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.test", Params{Body: body})
}

func (c *Client) ScanDatasource(ctx context.Context, datasourceID string) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.scan", Params{DatasourceID: datasourceID})
}

func (c *Client) ToggleDatasource(ctx context.Context, id string, enabled bool) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.toggle", Params{DatasourceID: id, Body: json.RawMessage(`{"enabled":` + strconv.FormatBool(enabled) + `}`)})
}

func (c *Client) SetDefaultDatasource(ctx context.Context, id string) (json.RawMessage, error) {
	return c.Call(ctx, "datasource.default", Params{DatasourceID: id})
}

func (c *Client) ListZones(ctx context.Context) (json.RawMessage, error) {
	return c.Call(ctx, "zone.list", Params{})
}

func (c *Client) CreateZone(ctx context.Context, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "zone.create", Params{Body: body})
}

func (c *Client) UpdateZone(ctx context.Context, zoneID string, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "zone.update", Params{ZoneID: zoneID, Body: body})
}

func (c *Client) DeleteZone(ctx context.Context, zoneID string, deleteData bool) (json.RawMessage, error) {
	return c.Call(ctx, "zone.delete", Params{ZoneID: zoneID, DeleteData: deleteData})
}

func (c *Client) ImportZones(ctx context.Context, datasourceID string, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "zone.import", Params{DatasourceID: datasourceID, Body: body})
}

func (c *Client) BrowseFs(ctx context.Context, path string) (json.RawMessage, error) {
	return c.Call(ctx, "fs.browse", Params{Path: path})
}

func (c *Client) ListReplicas(ctx context.Context, zoneID string) (json.RawMessage, error) {
	return c.Call(ctx, "replica.list", Params{ZoneID: zoneID})
}

func (c *Client) BindReplica(ctx context.Context, zoneID string, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "replica.bind", Params{ZoneID: zoneID, Body: body})
}

func (c *Client) UpdateReplica(ctx context.Context, zoneID, replicaID string, body json.RawMessage) (json.RawMessage, error) {
	return c.Call(ctx, "replica.update", Params{ZoneID: zoneID, ReplicaID: replicaID, Body: body})
}

func (c *Client) UnbindReplica(ctx context.Context, zoneID, replicaID string) (json.RawMessage, error) {
	return c.Call(ctx, "replica.unbind", Params{ZoneID: zoneID, ReplicaID: replicaID})
}

func (c *Client) ListReplicationTasks(ctx context.Context, zoneID, status string, page, size int) (json.RawMessage, error) {
	return c.Call(ctx, "replica.tasks", Params{ZoneID: zoneID, Status: status, Page: page, Size: size})
}

func (c *Client) RetryDeadReplicationTasks(ctx context.Context, zoneID string) (json.RawMessage, error) {
	return c.Call(ctx, "replica.retry-dead", Params{ZoneID: zoneID})
}

func (c *Client) ReconcileZone(ctx context.Context, zoneID string) (json.RawMessage, error) {
	return c.Call(ctx, "replica.reconcile", Params{ZoneID: zoneID})
}

type recoveryRequest struct {
	ReplicaID    string `json:"replicaId"`
	VerifySHA256 bool   `json:"verifySha256"`
}

// RecoverZone accepts the optional expected target identity as a pair.
func (c *Client) RecoverZone(ctx context.Context, zoneID, replicaID string, verifySHA256 bool, expectedDatasourceID, expectedPhysicalName string) (json.RawMessage, error) {
	body, _ := json.Marshal(recoveryRequest{ReplicaID: replicaID, VerifySHA256: verifySHA256})
	return c.Call(ctx, "replica.recover", Params{ZoneID: zoneID, ReplicaID: replicaID, Body: body,
		ExpectedDatasourceID: expectedDatasourceID, ExpectedPhysicalName: expectedPhysicalName})
}

func (c *Client) GetReplicationOverview(ctx context.Context) (json.RawMessage, error) {
	return c.Call(ctx, "replica.overview", Params{})
}
