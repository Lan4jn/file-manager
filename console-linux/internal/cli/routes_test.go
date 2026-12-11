package cli

import (
	"fmt"
	"io"
	"net/http"
	"testing"
)

func TestReplicaCommandsUseZoneReplicaIDsAndRecoveryGuards(t *testing.T) {
	type request struct{ method, path, query, body string }
	requests := make(chan request, 8)
	path, pin, _ := agent(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/agent/api/info" {
			fmt.Fprint(w, `{"controlMode":"online"}`)
			return
		}
		body, _ := io.ReadAll(r.Body)
		requests <- request{r.Method, r.URL.Path, r.URL.RawQuery, string(body)}
		fmt.Fprint(w, `{"deleted":true}`)
	})
	mustRun(t, []string{"profile", "trust-pin", "--pin", pin, "--config", path}, "")
	for _, tc := range []struct {
		args []string
		want request
	}{
		{[]string{"tasks", "--zone-id", "docs", "--status", "DEAD", "--page=2", "--size", "3"}, request{"GET", "/agent/api/zones/docs/replication-tasks", "page=2&size=3&status=DEAD", ""}},
		{[]string{"retry-dead", "docs"}, request{"POST", "/agent/api/zones/docs/replication-tasks/retry-dead", "", ""}},
		{[]string{"reconcile", "docs"}, request{"POST", "/agent/api/zones/docs/reconcile", "", ""}},
		{[]string{"bind", "docs", "--data", `{"replicaDatasourceId":"ds"}`}, request{"POST", "/agent/api/zones/docs/replicas", "", `{"replicaDatasourceId":"ds"}`}},
		{[]string{"update", "--replica-id", "backup", "docs", "--data", `{"enabled":false}`}, request{"PUT", "/agent/api/zones/docs/replicas/backup", "", `{"enabled":false}`}},
		{[]string{"unbind", "--zone-id=docs", "backup"}, request{"DELETE", "/agent/api/zones/docs/replicas/backup", "", ""}},
		{[]string{"overview"}, request{"GET", "/agent/api/replication/overview", "", ""}},
		{[]string{"recover", "docs", "backup", "--expected-datasource-id", "disk 1", "--expected-physical-name", "docs/bucket", "--verify-sha256=false"}, request{"POST", "/agent/api/zones/docs/recover", "expectedDatasourceId=disk+1&expectedPhysicalName=docs%2Fbucket", `{"replicaId":"backup","verifySha256":false}`}},
	} {
		t.Run(tc.args[0], func(t *testing.T) {
			args := append([]string{"replica", "--profile=local"}, tc.args...)
			args = append(args, "--config", path)
			mustRun(t, args, "")
			select {
			case got := <-requests:
				if got != tc.want {
					t.Fatalf("request=%+v want=%+v", got, tc.want)
				}
			default:
				t.Fatal("no Agent request received")
			}
		})
	}
}
