package client

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"
)

// ErrInvalidRequest identifies local errors before the request reaches Agent.
var ErrInvalidRequest = errors.New("无效的 Agent 请求")

// Params carries the resource IDs, query arguments and unmodified JSON body
// accepted by Call. DeleteData defaults to false (keep the physical data).
type Params struct {
	ID                   string          `json:"id,omitempty"`
	ZoneID               string          `json:"zoneId,omitempty"`
	ReplicaID            string          `json:"replicaId,omitempty"`
	DatasourceID         string          `json:"datasourceId,omitempty"`
	Path                 string          `json:"path,omitempty"`
	Status               string          `json:"status,omitempty"`
	ExpectedDatasourceID string          `json:"expectedDatasourceId,omitempty"`
	ExpectedPhysicalName string          `json:"expectedPhysicalName,omitempty"`
	Page                 int             `json:"page,omitempty"`
	Size                 int             `json:"size,omitempty"`
	DeleteData           bool            `json:"deleteData,omitempty"`
	Body                 json.RawMessage `json:"body,omitempty"`
}

type operation struct {
	method       string
	path         string
	hasBody      bool
	confirmation string
	maintenance  bool
}

var operations = map[string]operation{
	"ping":               {method: http.MethodGet, path: "/ping"},
	"info":               {method: http.MethodGet, path: "/info"},
	"health":             {method: http.MethodGet, path: "/health"},
	"datasource.list":    {method: http.MethodGet, path: "/datasources"},
	"datasource.get":     {method: http.MethodGet, path: "/datasources/{datasource}"},
	"datasource.create":  {method: http.MethodPost, path: "/datasources", hasBody: true},
	"datasource.update":  {method: http.MethodPut, path: "/datasources/{datasource}", hasBody: true},
	"datasource.delete":  {method: http.MethodDelete, path: "/datasources/{datasource}", confirmation: "ok"},
	"datasource.test":    {method: http.MethodPost, path: "/datasources/test", hasBody: true},
	"datasource.scan":    {method: http.MethodGet, path: "/datasources/{datasource}/scan-zones"},
	"datasource.toggle":  {method: http.MethodPost, path: "/datasources/{datasource}/toggle", hasBody: true},
	"datasource.default": {method: http.MethodPost, path: "/datasources/{datasource}/default"},
	"zone.list":          {method: http.MethodGet, path: "/zones"},
	"zone.create":        {method: http.MethodPost, path: "/zones", hasBody: true},
	"zone.update":        {method: http.MethodPut, path: "/zones/{zone}", hasBody: true},
	"zone.delete":        {method: http.MethodDelete, path: "/zones/{zone}", confirmation: "ok"},
	"zone.import":        {method: http.MethodPost, path: "/datasources/{datasource}/import-zones", hasBody: true},
	"fs.browse":          {method: http.MethodGet, path: "/fs/browse"},
	"replica.list":       {method: http.MethodGet, path: "/zones/{zone}/replicas"},
	"replica.bind":       {method: http.MethodPost, path: "/zones/{zone}/replicas", hasBody: true},
	"replica.update":     {method: http.MethodPut, path: "/zones/{zone}/replicas/{replica}", hasBody: true},
	"replica.unbind":     {method: http.MethodDelete, path: "/zones/{zone}/replicas/{replica}", confirmation: "deleted"},
	"replica.tasks":      {method: http.MethodGet, path: "/zones/{zone}/replication-tasks"},
	"replica.retry-dead": {method: http.MethodPost, path: "/zones/{zone}/replication-tasks/retry-dead"},
	"replica.reconcile":  {method: http.MethodPost, path: "/zones/{zone}/reconcile", maintenance: true},
	"replica.recover":    {method: http.MethodPost, path: "/zones/{zone}/recover", hasBody: true, maintenance: true},
	"replica.overview":   {method: http.MethodGet, path: "/replication/overview"},
}

// Call dispatches one fixed management operation, never an arbitrary URL,
// HTTP method, header or path. Agent success data remains in its wire format.
func (c *Client) Call(ctx context.Context, name string, p Params) (json.RawMessage, error) {
	op, ok := operations[name]
	if !ok {
		return nil, invalidRequest("不支持该操作")
	}
	route, err := routePath(op.path, p)
	if err != nil {
		return nil, err
	}
	body := p.Body
	query := url.Values{}
	switch name {
	case "zone.delete":
		query.Set("keepPhysicalData", strconv.FormatBool(!p.DeleteData))
	case "fs.browse":
		if p.Path != "" {
			query.Set("path", p.Path)
		}
	case "replica.tasks":
		size := p.Size
		if size == 0 {
			size = 20
		}
		if p.Page < 0 || size < 1 || size > 100 || p.Page > (1<<31-1)/size {
			return nil, invalidRequest("复制任务页码或每页条数无效")
		}
		query.Set("page", strconv.Itoa(p.Page))
		query.Set("size", strconv.Itoa(size))
		if p.Status != "" {
			query.Set("status", p.Status)
		}
	case "replica.recover":
		if (p.ExpectedDatasourceID == "") != (p.ExpectedPhysicalName == "") {
			return nil, invalidRequest("回迁预期数据源 ID 和物理区名称必须同时提供")
		}
		if p.ExpectedDatasourceID != "" {
			query.Set("expectedDatasourceId", p.ExpectedDatasourceID)
			query.Set("expectedPhysicalName", p.ExpectedPhysicalName)
		}
		body, err = recoveryBody(p)
		if err != nil {
			return nil, err
		}
	}
	if op.hasBody && !validObject(body) {
		return nil, invalidRequest("请求体必须是一个 JSON 对象")
	}
	if !op.hasBody && len(body) != 0 {
		return nil, invalidRequest("该操作不接受请求体")
	}
	if q := query.Encode(); q != "" {
		route += "?" + q
	}
	return c.send(ctx, op, route, body)
}

func invalidRequest(message string) error { return fmt.Errorf("%w：%s", ErrInvalidRequest, message) }

func routePath(pattern string, p Params) (string, error) {
	segments := strings.Split(pattern, "/")
	for i, segment := range segments {
		var id string
		switch segment {
		case "{datasource}":
			id = p.DatasourceID
			if id == "" {
				id = p.ID
			}
			if id == "test" && i == len(segments)-1 {
				return "", invalidRequest("test 是保留的数据源路由")
			}
		case "{zone}":
			id = p.ZoneID
			if id == "" {
				id = p.ID
			}
		case "{replica}":
			id = p.ReplicaID
		default:
			continue
		}
		if !validID(id) {
			return "", invalidRequest("资源 ID 不是有效的路径段")
		}
		segments[i] = url.PathEscape(id)
	}
	return strings.Join(segments, "/"), nil
}

func validID(id string) bool {
	return utf8.ValidString(id) && id != "." && id != ".." && !strings.ContainsAny(id, "/\\") &&
		strings.IndexFunc(id, unicode.IsControl) < 0 && strings.TrimFunc(id, func(r rune) bool {
		// Java String.isBlank does not classify these non-breaking spaces as blank.
		return unicode.IsSpace(r) && r != '\u00a0' && r != '\u2007' && r != '\u202f' && r != '\u0085'
	}) != ""
}

func validObject(body json.RawMessage) bool {
	compact := bytes.TrimSpace(body)
	return len(compact) != 0 && compact[0] == '{' && json.Valid(body)
}

// recoveryBody preserves the wire object supplied by callers, while allowing
// ReplicaID alone to request the default SHA-256 verification safely.
func recoveryBody(p Params) (json.RawMessage, error) {
	if len(p.Body) == 0 {
		if !validID(p.ReplicaID) {
			return nil, invalidRequest("请提供有效的回迁副本 ID")
		}
		body, _ := json.Marshal(recoveryRequest{ReplicaID: p.ReplicaID, VerifySHA256: true})
		return body, nil
	}
	var fields map[string]json.RawMessage
	if !validObject(p.Body) || json.Unmarshal(p.Body, &fields) != nil {
		return nil, invalidRequest("回迁请求体必须是一个 JSON 对象")
	}
	if id, ok := fields["replicaId"]; ok {
		var value string
		if json.Unmarshal(id, &value) != nil || !validID(value) || (p.ReplicaID != "" && p.ReplicaID != value) {
			return nil, invalidRequest("回迁副本 ID 无效或不一致")
		}
		return p.Body, nil
	}
	if !validID(p.ReplicaID) {
		return nil, invalidRequest("请提供有效的回迁副本 ID")
	}
	fields["replicaId"], _ = json.Marshal(p.ReplicaID)
	body, _ := json.Marshal(fields)
	return body, nil
}
